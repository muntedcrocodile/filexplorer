// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.IdentityHashMap

/** Local construction custody only. No witness, namespace, mapping or file authority.
 * Not wired to an allocator yet. The registry must outlive its construction producers. */
internal class SftpClientOpenings(private val capacity: Int = 64) {
    init { require(capacity in 1..64) }
    private val lock = Any()
    private val members = IdentityHashMap<SftpClientOpening, SftpClientOpening>()
    fun reserve(): SftpClientOpening = synchronized(lock) {
        if (members.size >= capacity) throw IOException("SFTP client opening capacity")
        SftpClientOpening().also { members[it] = it }
    }
    internal fun requireMember(actual:SftpClientOpening) = synchronized(lock) {
        check(members[actual]===actual) { "Foreign SFTP opening" }
    }
    fun inspect(): List<SftpClientOpening.Facts> {
        val actual = synchronized(lock) { members.keys.toList() }
        return actual.map { it.snapshot() }
    }
    /** Never evicts pending/unknown. Only this actual member's settled local result counts. */
    fun retire(actual: SftpClientOpening) = synchronized(lock) {
        check(members[actual] === actual)
        check(actual.snapshot().phase == SftpClientOpening.Phase.RETIRED)
        members.remove(actual)
        Unit
    }
}

internal class SftpClientOpening internal constructor() {
    enum class Phase { RESERVED, CONSTRUCTING, RETURNED, CLOSE_REQUESTED, HELD, RETIRED }
    data class Facts(val phase: Phase, val socketCaptured: Boolean, val stateCaptured: Boolean,
        val clientCaptured: Boolean, val constructorReturned: Boolean, val primaryFailure: Boolean,
        val local: SftpLocalDisposition?, val rawClose: OwnedSshSocket.RawClose?)
    private val lock = Any()
    private val sealed = CompletableDeferred<Unit>()
    private val rawDone = CompletableDeferred<Unit>()
    private var begun = false
    private var finished = false
    private var returned = false
    private var closing = false
    private var retired = false
    private var jointHeld = false
    private var primary: Throwable? = null
    private var socket: OwnedSshSocket? = null
    private var state: SftpOwnedState? = null
    private var client: SftpConnection? = null
    private var rawStarted = false

    /** Before the first allocating call, not after its return. A throwing allocator may
     * have unknown effects; begin + failure without capture remains HELD, not no-effect. */
    fun beginAcquisition() = synchronized(lock) {
        check(!begun && !finished && !closing); begun = true
    }
    fun captureSocket(actual: OwnedSshSocket) {
        val close = synchronized(lock) {
            check(begun && !finished && socket == null); socket = actual; closing
        }
        if (close) actual.revokeOutput()
    }
    fun captureState(actual: SftpOwnedState) {
        val close = synchronized(lock) {
            check(begun && !finished && state == null && socket === actual.socket)
            state = actual; closing
        }
        if (close) actual.requestClose()
    }
    /** Pure actual-reference capture BEFORE any consumer/Required callback. */
    fun captureConnection(actual: SftpConnection) = synchronized(lock) {
        check(begun && !finished && client == null)
        actual.requireOpeningState(checkNotNull(state), checkNotNull(socket))
        client = actual
    }
    fun constructorReturned(actual: SftpConnection) {
        synchronized(lock) {
            check(!finished && client === actual && state != null)
            returned = true; finished = true
        }
        sealed.complete(Unit)
        driveClose()
    }
    /** Keeps the exact original throwable, including CancellationException. Cleanup
     * cannot replace it. Caller must rethrow the SAME object; this method never throws it. */
    fun constructionFailed(failure: Throwable) {
        synchronized(lock) {
            check(!returned)
            if (primary == null) primary = failure
            finished = true; closing = true
        }
        sealed.complete(Unit)
        driveClose()
    }
    fun primaryFailure(): Throwable? = synchronized(lock) { primary }
    fun requestClose() {
        val noAllocation = synchronized(lock) {
            closing = true
            if (!begun && !finished) { finished = true; retired = true; true } else false
        }
        if (noAllocation) sealed.complete(Unit)
        driveClose()
    }
    private fun driveClose() {
        val captured = synchronized(lock) { if (!closing) return; Triple(socket, state, finished) }
        captured.first?.revokeOutput() // no network lock, no callbacks under holder lock
        captured.second?.let { it.requestClose(); return }
        if (captured.first == null || !captured.third) return
        val start = synchronized(lock) { if (rawStarted) false else { rawStarted = true; true } }
        if (start) CoroutineScope(Dispatchers.IO).launch {
            try { captured.first!!.close() } catch (_: Throwable) { /* sticky socket outcome */ }
            finally { rawDone.complete(Unit) }
        }
    }
    suspend fun awaitRetirement(): Facts {
        requestClose()
        sealed.await() // waiter cancellation never cancels the construction producer
        val captured = synchronized(lock) { Triple(socket, state, returned) }
        val local = captured.second?.awaitRetirement()
        if (captured.second == null && captured.first != null) {
            rawDone.await(); captured.first!!.awaitNativeOutputSettlement()
        }
        val actual=synchronized(lock){client}
        var jointComplete=true
        if(captured.third&&local?.retired==true&&actual!=null) {
            try{actual.requireJointRetirement(this,checkNotNull(captured.second))}
            catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
            catch(_:Exception){jointComplete=false;synchronized(lock){jointHeld=true}}
        }
        synchronized(lock) {
            // A failed partial client can have allocated opaque library resources before
            // state.configured(). Existing state's default cleanup is NOT proof of that
            // partial client's disposal. Keep it until reviewed integration supplies custody.
            if (captured.third && local?.retired == true && jointComplete) retired = true
        }
        return snapshot()
    }
    fun snapshot(): Facts {
        val refs = synchronized(lock) {
            Facts(when {
                retired -> Phase.RETIRED
                jointHeld -> Phase.HELD
                finished && !returned -> Phase.HELD
                closing -> Phase.CLOSE_REQUESTED
                returned -> Phase.RETURNED
                begun -> Phase.CONSTRUCTING
                else -> Phase.RESERVED
            }, socket != null, state != null, client != null, returned, primary != null, null, null) to (socket to state)
        }
        val local = refs.second.second?.disposition()
        return refs.first.copy(phase = if (local?.phase == SftpLocalDisposition.Phase.HELD) Phase.HELD else refs.first.phase,
            local = local, rawClose = refs.second.first?.rawCloseState())
    }
}
