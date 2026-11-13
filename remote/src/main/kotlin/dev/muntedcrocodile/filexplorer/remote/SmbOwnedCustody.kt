package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.negativeRetirementContext
import kotlinx.coroutines.*
import java.io.IOException
import java.util.IdentityHashMap

internal data class SmbOwnedCloseDisposition(val rawClose: OwnedSmbSocket.RawClose,
    val calls: Int, val nativeOutputCalls: Int, val heldResults: Int, val cleanupComplete: Boolean,
    val retired: Boolean, val failed: Boolean)
/** Actual objects, not public-fact authority. Reservations precede socket/client allocation. */
internal class SmbOwnedCustody(private val limit: Int = 64,
    private val sockets: (SmbProfile) -> OwnedSmbSocket = { OwnedSmbSocket(it.endpoint.host, it.endpoint.port, it.timeoutMillis) }) {
    init { require(limit in 1..64) }
    private val lock = Any()
    private val members = IdentityHashMap<Reservation, Unit>()
    inner class Reservation internal constructor() {
        var actual: SmbConnection? = null
            private set
        fun attach(c: SmbConnection) = synchronized(lock) { check(members.containsKey(this) && actual == null); actual = c }
        fun retire() = synchronized(lock) { check(members.remove(this) != null) }
    }
    fun reserve(): Reservation = synchronized(lock) {
        if (members.size >= limit) throw IOException("Owned SMB capacity retained")
        Reservation().also { members[it] = Unit }
    }
    sealed interface OpeningAdmission {
        class Admitted(val reservation: SmbOwnedCustody.Reservation) : OpeningAdmission
        data object Full : OpeningAdmission
    }
    /** Only this explicit full result certifies no allocator/constructor was entered. */
    fun reserveForOpening(): OpeningAdmission = synchronized(lock) {
        if(members.size >= limit) OpeningAdmission.Full
        else OpeningAdmission.Admitted(Reservation().also { members[it] = Unit })
    }
    fun socket(profile: SmbProfile) = sockets(profile)
    fun connections() = synchronized(lock) { members.keys.mapNotNull { it.actual } }
    fun size() = synchronized(lock) { members.size }
}

/** Calls remain owned through cancelled delivery; cleanup is forbidden on raw-close UNKNOWN. */
internal class SmbOwnedState(val socket: OwnedSmbSocket) {
    private val lock = Any()
    private val settled = CompletableDeferred<SmbOwnedCloseDisposition>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var closing = false
    private var constructing = true
    private var rawSettled = false
    private var finalizing = false
    private var active = 0
    private var failed = false
    private var cleanupComplete = false
    private var retired = false
    private val lost = IdentityHashMap<AutoCloseable, Unit>()
    private var cleanup: () -> Unit = { throw IOException("Owned SMB construction cleanup not configured") }
    private var release: () -> Unit = {}
    private val running = ThreadLocal<Boolean>()
    private val callbackNegative=ThreadLocal<kotlin.coroutines.CoroutineContext>()
    fun requireCall() { check(running.get() == true) { "Owned SMB requires registered IO" } }
    fun ownedCallbackContext():kotlin.coroutines.CoroutineContext{requireCall();return callbackNegative.get()?:kotlin.coroutines.EmptyCoroutineContext}
    fun configured(cleanup: () -> Unit, release: () -> Unit) {
        synchronized(lock) { this.cleanup = cleanup; this.release = release; constructing = false }
        finalizeIfReady()
    }
    fun constructionFailed(release: () -> Unit) {
        synchronized(lock) { this.release = release; failed = true; constructing = false }
        close()
    }
    fun disposition() = synchronized(lock) { SmbOwnedCloseDisposition(socket.rawCloseState(), active,
        socket.nativeOutputCalls(), lost.size, cleanupComplete, retired, failed) }
    fun close() {
        socket.revokeOutput()
        val start = synchronized(lock) { if (closing) false else { closing = true; true } }
        if (start) scope.launch {
            try { socket.close() } catch (_: Throwable) { synchronized(lock) { failed = true } }
            synchronized(lock) { rawSettled = true; if (socket.rawCloseState() != OwnedSmbSocket.RawClose.CONFIRMED) failed = true }
            finalizeIfReady()
        }
    }
    suspend fun awaitRetirement(): SmbOwnedCloseDisposition { close(); return settled.await() }
    private fun finalizeIfReady() {
        val start = synchronized(lock) {
            if (!closing || !rawSettled || constructing || active != 0 || finalizing) false else { finalizing = true; true }
        }
        if (!start) return
        scope.launch {
            socket.awaitNativeOutputSettlement()
            if (socket.rawCloseState() == OwnedSmbSocket.RawClose.CONFIRMED) {
                val resources = synchronized(lock) { lost.keys.toList() }
                for (actual in resources) try { actual.close(); synchronized(lock) { lost.remove(actual) } }
                    catch (_: Throwable) { synchronized(lock) { failed = true } }
                try { cleanup(); synchronized(lock) { cleanupComplete = true } }
                catch (_: Throwable) { synchronized(lock) { failed = true } }
                if (synchronized(lock) { !failed && lost.isEmpty() && cleanupComplete }) {
                    try { release(); synchronized(lock) { retired = true } }
                    catch (_: Throwable) { synchronized(lock) { failed = true } }
                }
            }
            settled.complete(disposition())
        }
    }
    suspend fun <T> call(action: () -> T): T {
        synchronized(lock) {
            if (closing || constructing || socket.outputRevoked() || active >= 32) throw IOException("Owned SMB call unavailable")
            active++
        }
        val caller=currentCoroutineContext()
        val negative=caller.negativeRetirementContext() + (caller[CanonicalProducer] ?: CanonicalProducer.onThread() ?: kotlin.coroutines.EmptyCoroutineContext)
        val actual = scope.async(context=negative) {
            synchronized(lock) { if (closing || socket.outputRevoked()) throw IOException("Owned SMB call stopped before execution") }
            running.set(true)
            val before=callbackNegative.get();callbackNegative.set(negative)
            try { action() } finally { running.remove();if(before==null)callbackNegative.remove()else callbackNegative.set(before) }
        }
        var delivered = false
        try { return actual.await().also { delivered = true } }
        catch (cancel: CancellationException) { close(); throw cancel }
        catch (error: Throwable) { close(); throw error }
        finally {
            withContext(NonCancellable) {
                actual.join()
                synchronized(lock) {
                    if (!delivered && !actual.isCancelled && actual.isCompleted) {
                        // Actual result is kept BEFORE its call count drains. Never dispose UNKNOWN raw transport.
                        @OptIn(ExperimentalCoroutinesApi::class)
                        val result = runCatching { actual.getCompleted() }.getOrNull()
                        if (result is AutoCloseable) lost[result] = Unit
                    }
                    active--
                }
                finalizeIfReady()
            }
        }
    }
}
