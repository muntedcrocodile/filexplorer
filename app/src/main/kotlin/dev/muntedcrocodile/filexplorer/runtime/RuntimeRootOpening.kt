package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.IdentityHashMap
import java.util.UUID

enum class RuntimeRootOpeningState { OPENING, OPEN, CLOSING, CLOSED, CLOSE_FAILED }
enum class RuntimeRootExclusion { NOT_ACQUIRED, HELD, UNKNOWN, RELEASED }
/** Pure facts; no path, raw channel/lock, close/retry or private-state recovery capability. */
data class RuntimeRootOpeningSnapshot(val id: String, val state: RuntimeRootOpeningState,
    val retainedQueries: Int, val uncertainQueries: Int, val ownerChannelRetained: Boolean,
    val exclusion: RuntimeRootExclusion, val failure: Failure?)

internal interface RuntimeRootIo {
    fun channel(path: Path, options: Set<OpenOption>): FileChannel = FileChannel.open(path, options,
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    fun close(actual: FileChannel) = actual.close()
}
private object NioRuntimeRootIo : RuntimeRootIo

/** Trusted private-root spelling, canonicalized through its existing parent. No IO under
 * this monitor. Process membership prevents duplicate descriptors; the actual lock still
 * excludes OTHER processes. This is neither user-path authority nor a same-UID sandbox. */
internal class RuntimeRootClaims {
    private val lock = Any()
    private val claims = mutableMapOf<Path, RuntimeRootOpening>()
    private var privateOwner:RuntimeRootOpening?=null
    fun reservePrivate(actual:RuntimeRootOpening)=synchronized(lock){
        check(privateOwner==null&&claims.isEmpty()){ "Original private runtime root remains owned" };privateOwner=actual
    }
    fun releasePrivate(actual:RuntimeRootOpening)=synchronized(lock){check(privateOwner===actual);privateOwner=null}
    fun reserve(path: Path, actual: RuntimeRootOpening) = synchronized(lock) {
        check(privateOwner==null&&path !in claims && claims.size < 64) { "Original private runtime root remains owned" }
        claims[path] = actual
    }
    fun release(path: Path, actual: RuntimeRootOpening) = synchronized(lock) {
        check(claims[path] === actual); claims.remove(path); Unit
    }
    companion object { val process = RuntimeRootClaims() }
}

/** Actual partial root/channel/query resources, retained before constructor operations.
 * Failed closes never retry or become confirmed through isOpen/isValid/no-op. Final channel
 * uncertainty means logical retention; kernel exclusion might already have been released. */
internal class RuntimeRootOpening(private val io: RuntimeRootIo = NioRuntimeRootIo,
    private val claims: RuntimeRootClaims = RuntimeRootClaims.process) {
    private class Query(val actual: FileChannel) { var attempted = false; var uncertain = false }
    private val monitor = Any(); private val closing = Any()
    private val queries = IdentityHashMap<FileChannel, Query>()
    private var owner: FileChannel? = null; private var lease: FileLock? = null
    private var actual: PrivateRuntimeRoot? = null; private var claim: Path? = null
    private var ownerCloseAttempted = false; private var reservations = 0
    private var state = RuntimeRootOpeningState.OPENING
    private var exclusion = RuntimeRootExclusion.NOT_ACQUIRED
    private var failure: Failure? = null; private var uncertain = false
    private val id = UUID.randomUUID().toString()
    @Volatile private var privateResources:GateRuntimeRootResources?=null
    private var privateClaimReleased=false
    fun attachPrivate(actual:GateRuntimeRootResources){
        claims.reservePrivate(this)
        synchronized(monitor){check(privateResources==null);privateResources=actual}
    }
    fun snapshot():RuntimeRootOpeningSnapshot = privateResources?.snapshot(id)?:synchronized(monitor) { RuntimeRootOpeningSnapshot(id, state, queries.size,
        queries.values.count { it.uncertain }, owner != null, exclusion, failure) }
    fun attach(value: PrivateRuntimeRoot) = synchronized(monitor) {
        check(actual == null && state == RuntimeRootOpeningState.OPENING); actual = value
    }
    fun claim(path: Path) {
        claims.reserve(path, this)
        synchronized(monitor) { check(claim == null); claim = path }
    }
    fun acquireOwner(path: Path) {
        val file = io.channel(path, setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))
        synchronized(monitor) { check(owner == null); owner = file; exclusion = RuntimeRootExclusion.UNKNOWN }
        val locked = try { file.tryLock() } catch (overlap: OverlappingFileLockException) {
            // A noncanonical in-process owner may exist. Closing this refused descriptor
            // could release THEIR POSIX record lock; keep the actual descriptor instead.
            synchronized(monitor) { uncertain = true; state = RuntimeRootOpeningState.CLOSE_FAILED
                failure = Failure(FailureCode.IO, "Unexpected process lock overlap; actual descriptor retained") }
            throw overlap
        } ?: run {
            synchronized(monitor) { exclusion = RuntimeRootExclusion.NOT_ACQUIRED }
            error("Runtime already owned")
        }
        synchronized(monitor) { lease = locked; exclusion = RuntimeRootExclusion.HELD }
    }
    fun completed() = synchronized(monitor) {
        check(!uncertain && state == RuntimeRootOpeningState.OPENING); state = RuntimeRootOpeningState.OPEN
    }
    fun <T> query(path: Path, options: Set<OpenOption>, action: (FileChannel) -> T): T {
        synchronized(monitor) {
            check(!uncertain && state in setOf(RuntimeRootOpeningState.OPENING, RuntimeRootOpeningState.OPEN) && reservations < 16)
            reservations++
        }
        val file = try { io.channel(path, options) } catch (primary: Throwable) {
            synchronized(monitor) { reservations-- }; throw primary
        }
        val resource = Query(file); synchronized(monitor) { queries[file] = resource }
        var primary: Throwable? = null
        try { return action(file) } catch (error: Throwable) { primary = error; throw error }
        finally {
            synchronized(monitor) { check(!resource.attempted); resource.attempted = true }
            try { io.close(file); synchronized(monitor) { queries.remove(file); reservations-- } }
            catch (error: Throwable) {
                synchronized(monitor) { resource.uncertain = true; uncertain = true; state = RuntimeRootOpeningState.CLOSE_FAILED
                    failure = Failure(FailureCode.IO, "Runtime metadata resource closure is uncertain; original owner retained") }
                if (primary == null) throw error else primary.addSuppressed(IOException("Runtime metadata resource close unconfirmed"))
            }
        }
    }
    fun force(path: Path) = query(path, setOf(StandardOpenOption.READ)) { it.force(true) }
    fun failed(primary: Throwable) {
        synchronized(monitor) { if (failure == null) failure = Failure(FailureCode.IO, "Private runtime root opening failed") }
        try { close() } catch (_: Throwable) {
            if (primary.suppressed.none { it is RetainedRuntimeRootOpening && it.opening === this })
                primary.addSuppressed(RetainedRuntimeRootOpening(this))
        }
    }
    fun close() {
        privateResources?.let{actual->synchronized(closing){
            if(!privateClaimReleased){actual.close();claims.releasePrivate(this);privateClaimReleased=true}
        };return}
        closeLegacy()
    }
    private fun closeLegacy() = synchronized(closing) outer@{
        val captured = synchronized(monitor) capture@{
            if (state == RuntimeRootOpeningState.CLOSED) return@capture null
            if (uncertain || queries.isNotEmpty() || reservations != 0 || ownerCloseAttempted) {
                state = RuntimeRootOpeningState.CLOSE_FAILED
                throw IOException("Runtime root closure remains unconfirmed")
            }
            state = RuntimeRootOpeningState.CLOSING
            owner?.also { ownerCloseAttempted = true; exclusion = RuntimeRootExclusion.UNKNOWN }
        }
        if (snapshot().state == RuntimeRootOpeningState.CLOSED) return@outer
        try {
            captured?.let { io.close(it) } // Channel close releases its lock, without an earlier explicit unlock.
            val key = synchronized(monitor) { owner = null; lease = null; claim }
            key?.let { claims.release(it, this) }
            synchronized(monitor) { claim = null; exclusion = if (captured == null) RuntimeRootExclusion.NOT_ACQUIRED else RuntimeRootExclusion.RELEASED
                state = RuntimeRootOpeningState.CLOSED }
        } catch (primary: Throwable) {
            synchronized(monitor) { uncertain = true; state = RuntimeRootOpeningState.CLOSE_FAILED
                failure = Failure(FailureCode.IO, "Runtime owner closure is uncertain; actual opening retained") }
            throw primary
        }
    }
}
internal class RetainedRuntimeRootOpening(val opening: RuntimeRootOpening) :
    IllegalStateException("Actual private runtime root opening remains retained")
