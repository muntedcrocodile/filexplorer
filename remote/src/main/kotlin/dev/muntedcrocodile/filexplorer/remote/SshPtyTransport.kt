// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.transport.TransportException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.schmizz.sshj.connection.channel.direct.Session
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Protocol acceptance only; none of these facts establish cwd, shell binary or SAFE. */
data class SshPtyRequest(val size: TerminalSize, val terminalType: String)
enum class SshStage { CONNECT, VERIFY_HOST, AUTHENTICATE, CHANNEL, PTY, SHELL, STREAM }
enum class SshRefusal { INVALID, CAPACITY, HOST_KEY, AUTHENTICATION, CHANNEL_REJECTED, PTY_REJECTED, SHELL_REJECTED, CANCELLED_BEFORE_SHELL, IO }
data class SshAdmission(val endpoint: RemoteEndpoint, val ptyAccepted: Boolean, val shellRequestAccepted: Boolean)
sealed interface SshOpenResult {
    data class Accepted(val admission: SshAdmission) : SshOpenResult
    data class Refused(val reason: SshRefusal) : SshOpenResult
    data class Unknown(val stage: SshStage, val shellMayExist: Boolean) : SshOpenResult
}
sealed interface SshReadResult {
    data class Bytes(val bytes: ByteArray) : SshReadResult
    data object Eof : SshReadResult
    data object Lost : SshReadResult
}
sealed interface SshResizeResult {
    data object Submitted : SshResizeResult // SSH window-change has NO reply
    data object Unknown : SshResizeResult
    data object Refused : SshResizeResult
}
enum class SshRemoteSignal { ABRT, ALRM, FPE, HUP, ILL, INT, KILL, PIPE, QUIT, SEGV, TERM, USR1, USR2, UNKNOWN }
sealed interface SshPeerClose {
    data class Closed(val exitStatus: Int?, val signal: SshRemoteSignal?) : SshPeerClose
    data object Lost : SshPeerClose
}
data class SshLocalClose(val socketClosed: Boolean, val libraryCleanupComplete: Boolean)

/** One owned SSH connection and actual PTY+shell. No SFTP, exec/env/init command or reconnect.
 * Trusted low-level port for the terminal registry; public facts confer no navigation authority.
 * All blocking calls run off Main. Caller must retain this object before open starts. */
class SshPtyTransport internal constructor(profile: SftpProfile, private val request: SshPtyRequest, private val socket: OwnedSshSocket) {
    private val endpoint=profile.endpoint
    private val timeoutMillis=profile.timeoutMillis
    private val security = SshPtySecurity(profile, socket)
    private val ssh = security.client
    @Volatile private var channel: Session? = null
    @Volatile private var shell: Session.Shell? = null
    @Volatile private var shellSubmitted = false
    @Volatile private var stage = SshStage.CONNECT
    private val started = AtomicBoolean()
    private val aborted = AtomicBoolean()
    private val inputUnknown = AtomicBoolean()
    private val writeThread = AtomicReference<Thread?>()
    private val writeMutex = kotlinx.coroutines.sync.Mutex()
    private val cleanupDone = AtomicBoolean()
    private val cleanupStarted = AtomicBoolean()
    private class LocalCancellation : Exception()
    companion object {
        // Lazily starts only on explicit IO; no constructor/idle timer or logging backend.
        private val deadlines by lazy { ScheduledThreadPoolExecutor(1) { task -> Thread(task,"fx-ssh-io-deadline").apply {isDaemon=true} }.apply {removeOnCancelPolicy=true} }
        fun create(profile: SftpProfile, request: SshPtyRequest): Outcome<SshPtyTransport> = try {
            validate(profile, request)
            Outcome.Success(SshPtyTransport(profile, request, OwnedSshSocket()))
        } catch (_: Exception) { Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid bounded SSH PTY configuration")) }
        internal fun requestFailure(stage:SshStage,failure:Exception):SshRefusal? {
            if(failure is OpenFailException && stage==SshStage.CHANNEL)return SshRefusal.CHANNEL_REJECTED
            // Exact SSHJ gotResponse(false) local literal; never classify arbitrary remote text.
            if(failure !is ConnectionException || failure.message!="Request failed" || failure.cause!=null)return null
            return when(stage){SshStage.PTY->SshRefusal.PTY_REJECTED;SshStage.SHELL->SshRefusal.SHELL_REJECTED;else->null}
        }
        internal fun validate(profile: SftpProfile, request: SshPtyRequest) {
            require(profile.endpoint.protocol == RemoteProtocol.SFTP && profile.endpoint.host.length in 1..253 && profile.endpoint.host.none{it.isISOControl() || it in "\\%@?#/"})
            require(profile.hostKeys.size in 1..16 && profile.username.length in 1..1024)
            require(request.terminalType == "xterm-256color")
            require(request.size.columns in 1..65535 && request.size.rows in 1..65535 && request.size.pixelWidth in 0..65535 && request.size.pixelHeight in 0..65535)
        }
    }
    init { validate(profile, request) }
    /** permit runs immediately before each stage; SHELL marks possible effect before send.
     * Cancellation of a caller's wait must NOT cancel this owner-owned operation. */
    suspend fun open(permit: (SshStage) -> Boolean): SshOpenResult = withContext(Dispatchers.IO) {
        if (!started.compareAndSet(false, true)) return@withContext SshOpenResult.Refused(SshRefusal.INVALID)
        fun phase(next: SshStage) { stage=next; if (aborted.get() || !permit(next)) throw LocalCancellation() }
        try {
            phase(SshStage.CONNECT); ssh.connect(endpoint.host, endpoint.port)
            phase(SshStage.VERIFY_HOST) // connect already performed actual pinned key verification
            phase(SshStage.AUTHENTICATE); security.authenticate()
            phase(SshStage.CHANNEL); channel=ssh.startSession().also { it.autoExpand=false }
            phase(SshStage.PTY); channel!!.allocatePTY(request.terminalType, request.size.columns, request.size.rows, request.size.pixelWidth, request.size.pixelHeight, emptyMap())
            phase(SshStage.SHELL); shellSubmitted=true; shell=channel!!.startShell()
            stage=SshStage.STREAM
            SshOpenResult.Accepted(SshAdmission(endpoint,true,true))
        } catch (cancelled: CancellationException) { abortSocketFirst(); throw cancelled
        } catch (_: LocalCancellation) {
            abortSocketFirst()
            if (shellSubmitted) SshOpenResult.Unknown(stage,true) else SshOpenResult.Refused(SshRefusal.CANCELLED_BEFORE_SHELL)
        } catch (failure: Exception) {
            val rejection=requestFailure(stage,failure)
            var cause:Throwable?=failure;var connectionLost=false
            repeat(8){if(cause is TransportException || cause is java.net.SocketException || cause is java.net.SocketTimeoutException)connectionLost=true;cause=cause?.cause}
            val result=when {
                security.rejectedHost.get() -> SshOpenResult.Refused(SshRefusal.HOST_KEY)
                stage==SshStage.AUTHENTICATE && !connectionLost -> SshOpenResult.Refused(SshRefusal.AUTHENTICATION)
                rejection!=null -> SshOpenResult.Refused(rejection)
                else -> SshOpenResult.Unknown(stage,shellSubmitted)
            }
            abortSocketFirst();result
        }
    }
    suspend fun read(errorStream: Boolean): SshReadResult = runInterruptible(Dispatchers.IO) {
        val active=shell ?: return@runInterruptible SshReadResult.Lost
        try {
            val bytes=ByteArray(16384);val n=(if(errorStream)active.errorStream else active.inputStream).read(bytes)
            if(n<0) SshReadResult.Eof else SshReadResult.Bytes(bytes.copyOf(n))
        } catch (cancelled: CancellationException) { throw cancelled
        } catch (_: Exception) { SshReadResult.Lost }
    }
    /** Single serialized write + mandatory flush. Return means submitted, not remote consumption.
     * Any library exception latches UNKNOWN; NEVER write/flush/stream-close again on this stream. */
    suspend fun write(bytes: ByteArray): InputWriteOutcome {
        if(bytes.size !in 0..16384) return InputWriteOutcome.Refused(Failure(FailureCode.INVALID_INPUT,"SSH input byte bound"))
        writeMutex.lock()
        try {
            if(shell==null || aborted.get() || socket.outputRevoked() || inputUnknown.get()) return InputWriteOutcome.Refused(Failure(FailureCode.DISCONNECTED,"SSH input unavailable; UNKNOWN bytes never replayed"))
            if(bytes.isEmpty()) return InputWriteOutcome.Written
            return withContext(Dispatchers.IO) {
                writeThread.set(Thread.currentThread())
                val completed=AtomicBoolean()
                val deadline=deadlines.schedule({ if(completed.compareAndSet(false,true)) {inputUnknown.set(true);abortSocketFirst()} },timeoutMillis.toLong(),TimeUnit.MILLISECONDS)
                val output=shell!!.outputStream
                try {
                    // Hold the SAME monitor as SSHJ write/flush/close across exception->abort.
                    // A peer CLOSE cannot acquire it and flush UNKNOWN leftovers in the gap.
                    synchronized(output) {
                        try {
                            output.write(bytes);output.flush()
                            if(!socket.outputRevoked() && completed.compareAndSet(false,true)) InputWriteOutcome.Written
                            else InputWriteOutcome.Unknown("SSH write deadline; effect unknown, never replayed")
                        } catch (_: Exception) {
                            completed.set(true);inputUnknown.set(true);abortSocketFirst()
                            InputWriteOutcome.Unknown("SSH input outcome unknown; output revoked, socket retirement separately tracked")
                        }
                    }
                } finally { deadline.cancel(false);writeThread.set(null);Thread.interrupted() }
            }
        } finally { writeMutex.unlock() }
    }
    suspend fun resize(size: TerminalSize): SshResizeResult = withContext(Dispatchers.IO) {
        if(size.columns !in 1..65535 || size.rows !in 1..65535 || size.pixelWidth !in 0..65535 || size.pixelHeight !in 0..65535 || aborted.get() || socket.outputRevoked()) return@withContext SshResizeResult.Refused
        val active=shell ?: return@withContext SshResizeResult.Refused
        val completed=AtomicBoolean()
        val deadline=deadlines.schedule({if(completed.compareAndSet(false,true))abortSocketFirst()},timeoutMillis.toLong(),TimeUnit.MILLISECONDS)
        try {
            active.changeWindowDimensions(size.columns,size.rows,size.pixelWidth,size.pixelHeight)
            if(!socket.outputRevoked() && completed.compareAndSet(false,true))SshResizeResult.Submitted else SshResizeResult.Unknown
        } catch (_: Exception) {completed.set(true);SshResizeResult.Unknown}
        finally {deadline.cancel(false)}
    }
    suspend fun awaitPeerClose(): SshPeerClose = runInterruptible(Dispatchers.IO) {
        val active=shell ?: return@runInterruptible SshPeerClose.Lost
        try {
            active.join() // actual peer close event; EOF alone does not complete this
            val facts=channel as? Session.Command
            SshPeerClose.Closed(facts?.exitStatus,facts?.exitSignal?.name?.let { name -> SshRemoteSignal.entries.find {it.name==name} ?: SshRemoteSignal.UNKNOWN })
        } catch (_: Exception) {SshPeerClose.Lost}
    }
    /** Revoke output FIRST, without waiting on a blocked network-write lock. Raw socket
     * retirement precedes explicit SSHJ cleanup and is a SINGLE recorded attempt. Unknown
     * retirement stays held even if Socket.isClosed later becomes true or cleanup is called
     * again; internal library cleanup still cannot pass the irrevocable output gate. */
    fun abortSocketFirst(): SshLocalClose {
        socket.revokeOutput()
        aborted.set(true);security.forgetPendingCredentials()
        writeThread.get()?.interrupt() // may unblock an admitted original window wait; never grants retry
        try {socket.close()} catch (_:Exception) {return SshLocalClose(false,false)}
        if(!socket.rawCloseConfirmed())return SshLocalClose(false,false)
        if(cleanupStarted.compareAndSet(false,true)) {
            Thread({try {ssh.close();cleanupDone.set(true)} catch (_:Exception) {/* incomplete cleanup stays held */}},"fx-ssh-closed-socket-cleanup").apply {isDaemon=true;start()}
        }
        return localCloseStatus()
    }
    fun localCloseStatus()=SshLocalClose(socket.rawCloseConfirmed(),cleanupDone.get())
    fun inputIsUnknown()=inputUnknown.get()
}
