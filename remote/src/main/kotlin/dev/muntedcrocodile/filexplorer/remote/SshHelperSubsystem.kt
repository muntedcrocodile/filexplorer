// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionChannel
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Experimental H1 subsystem port. It issues NO mapped token, owner, SAFE or AvailableSsh.
 * Standard SSH PTY+shell remains a separate required mode. No automatic fallback/upgrade.
 */
enum class SshHelperPhase { CONNECT, AUTHENTICATE, CHANNEL, SUBSYSTEM, STREAM }
sealed interface SshHelperOpen {
    data object Accepted : SshHelperOpen // subsystem request only; not native READY/shell creation
    data class Refused(val reason: SshRefusal) : SshHelperOpen
    data class Unknown(val phase: SshHelperPhase, val helperMayExist: Boolean) : SshHelperOpen
}
class SshHelperSubsystem internal constructor(profile:SftpProfile, private val socket:OwnedSshSocket) {
    private val endpoint=profile.endpoint
    private val timeout=profile.timeoutMillis
    private val policy=SshPtySecurity(profile,socket)
    private val client=policy.client
    private var session:SessionChannel?=null
    private var subsystem:Session.Subsystem?=null
    private var phase=SshHelperPhase.CONNECT
    private var submitted=false
    private val started=AtomicBoolean()
    private val stopped=AtomicBoolean()
    private val unknownWrite=AtomicBoolean()
    private val writer=AtomicReference<Thread?>()
    private val input=Mutex()
    private val cleanupStarted=AtomicBoolean()
    private val cleanupDone=AtomicBoolean()
    private class LocalCancel:Exception()
    companion object {
        const val NAME="filexplorer-helper-v1"
        const val MAX_FRAME_BYTES=32768+20
        private val deadlines by lazy { ScheduledThreadPoolExecutor(1){r->Thread(r,"fx-h1-io-deadline").apply{isDaemon=true}}.apply{removeOnCancelPolicy=true} }
        fun create(profile:SftpProfile):Outcome<SshHelperSubsystem> = try {
            require(profile.endpoint.protocol==RemoteProtocol.SFTP && profile.endpoint.host.length in 1..253 && profile.endpoint.host.none{it.isISOControl() || it in "\\%@?#/"})
            require(profile.hostKeys.size in 1..16 && profile.username.length in 1..1024)
            Outcome.Success(SshHelperSubsystem(profile,OwnedSshSocket()))
        }catch(_:Exception){Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid bounded H1 profile"))}
    }
    /** Caller owns this record before starting. Cancellation of an awaiter must not discard it. */
    suspend fun open(permit:(SshHelperPhase)->Boolean):SshHelperOpen = withContext(Dispatchers.IO) {
        if(!started.compareAndSet(false,true))return@withContext SshHelperOpen.Refused(SshRefusal.INVALID)
        fun phase(next:SshHelperPhase){phase=next;if(stopped.get()||!permit(next))throw LocalCancel()}
        try {
            phase(SshHelperPhase.CONNECT);client.connect(endpoint.host,endpoint.port)
            phase(SshHelperPhase.AUTHENTICATE);policy.authenticate()
            phase(SshHelperPhase.CHANNEL)
            // Exact pinned SSHJ implementation; no reflection or replacement channel/crypto.
            session=(client.startSession() as? SessionChannel ?: error("Unsupported SSHJ channel")).also{it.autoExpand=false}
            phase(SshHelperPhase.SUBSYSTEM);submitted=true
            subsystem=session!!.startSubsystem(NAME)
            phase=SshHelperPhase.STREAM;SshHelperOpen.Accepted
        }catch(cancel:CancellationException){abortSocketFirst();throw cancel}
        catch(_:LocalCancel){abortSocketFirst();if(submitted)SshHelperOpen.Unknown(phase,true)else SshHelperOpen.Refused(SshRefusal.CANCELLED_BEFORE_SHELL)}
        catch(_:Exception){
            val result=when {
                policy.rejectedHost.get()->SshHelperOpen.Refused(SshRefusal.HOST_KEY)
                else->SshHelperOpen.Unknown(phase,submitted)
            }
            abortSocketFirst();result
        }
    }
    suspend fun read(extended:Boolean=false):SshReadResult=runInterruptible(Dispatchers.IO){
        val live=session ?: return@runInterruptible SshReadResult.Lost
        try {
            val bytes=ByteArray(16384);val n=(if(extended)live.errorStream else live.inputStream).read(bytes)
            if(n<0)SshReadResult.Eof else SshReadResult.Bytes(bytes.copyOf(n))
        }catch(cancel:CancellationException){throw cancel}catch(_:Exception){SshReadResult.Lost}
    }
    /** Transport submission only. A full PTY write requires the authenticated INPUT_RESULT.
     * No partial/error replay. The SAME upstream monitor spans failure->irrevocable revocation.
     */
    suspend fun write(frame:ByteArray):InputWriteOutcome {
        if(frame.size !in 1..MAX_FRAME_BYTES)return InputWriteOutcome.Refused(Failure(FailureCode.INVALID_INPUT,"H1 frame bound"))
        input.lock()
        try {
            if(subsystem==null||stopped.get()||socket.outputRevoked()||unknownWrite.get())return InputWriteOutcome.Refused(Failure(FailureCode.DISCONNECTED,"H1 output unavailable; no replay"))
            return withContext(Dispatchers.IO){
                val complete=AtomicBoolean();writer.set(Thread.currentThread())
                val deadline=deadlines.schedule({if(complete.compareAndSet(false,true)){unknownWrite.set(true);abortSocketFirst()}},timeout.toLong(),TimeUnit.MILLISECONDS)
                try {
                    val output=subsystem!!.outputStream
                    synchronized(output){
                        try {
                            output.write(frame);output.flush()
                            if(!socket.outputRevoked()&&complete.compareAndSet(false,true))InputWriteOutcome.Written
                            else {unknownWrite.set(true);InputWriteOutcome.Unknown("H1 frame delivery unknown")}
                        }catch(_:Exception){complete.set(true);unknownWrite.set(true);abortSocketFirst();InputWriteOutcome.Unknown("H1 frame delivery unknown; output revoked")}
                    }
                }finally{deadline.cancel(false);writer.set(null);Thread.interrupted()}
            }
        }finally{input.unlock()}
    }
    suspend fun awaitPeerClose():SshPeerClose=runInterruptible(Dispatchers.IO){
        val live=subsystem ?: return@runInterruptible SshPeerClose.Lost
        try{live.join();if(live.isOpen)SshPeerClose.Lost else SshPeerClose.Closed(live.exitStatus,null)}catch(_:Exception){SshPeerClose.Lost}
    }
    /** Local IO retirement only; no remote-shell/descendant death or server-custodian claim. */
    fun abortSocketFirst():SshLocalClose {
        socket.revokeOutput();stopped.set(true);policy.forgetPendingCredentials();writer.get()?.interrupt()
        try{socket.close()}catch(_:Exception){return SshLocalClose(false,false)}
        if(!socket.rawCloseConfirmed())return SshLocalClose(false,false)
        if(cleanupStarted.compareAndSet(false,true))Thread({try{client.close();cleanupDone.set(true)}catch(_:Exception){}},"fx-h1-closed-socket-cleanup").apply{isDaemon=true;start()}
        return localCloseStatus()
    }
    fun localCloseStatus()=SshLocalClose(socket.rawCloseConfirmed(),cleanupDone.get())
}
