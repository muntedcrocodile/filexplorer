// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.terminal.TerminalEngine
import dev.muntedcrocodile.filexplorer.terminal.TermuxEmulatorAdapter
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import java.util.UUID

interface SshOpenToken
interface SshLease
sealed interface SshOpenState {
    data object Admitted:SshOpenState
    data class Pending(val stage:SshStage):SshOpenState
    data class Accepted(val session:SessionId,val admission:SshAdmission):SshOpenState
    data class Refused(val reason:SshRefusal):SshOpenState
    data class Unknown(val stage:SshStage,val shellMayExist:Boolean):SshOpenState
}
enum class ExplicitDisconnect { USER_CONFIRMED_DISCONNECT }
sealed interface SshRemoteWork {
    data object Unknown:SshRemoteWork
    data class PeerChannelClosed(val exitStatus:Int?,val signal:SshRemoteSignal?):SshRemoteWork
}
sealed interface SshReleaseDisposition {
    data object ReleasedReference:SshReleaseDisposition
    data class Held(val session:SessionId,val pendingInput:Int,val unknownInput:Int):SshReleaseDisposition
    data class LocalTransportResourcesClosed(val remote:SshRemoteWork):SshReleaseDisposition
}
data class SshCustody(val session:SessionId,val phase:SshOpenState,val leases:Int,val inputQueued:Int,
    val inputInFlight:Boolean,val unknownInput:Int,val localIoClosed:Boolean,val lifecycleGap:Boolean,val remoteWork:SshRemoteWork)
enum class SshLifecycleKind { PHASE, STDOUT_EOF, STDERR_EOF, TRANSPORT_LOST, PEER_CLOSED, INPUT_UNKNOWN, DISCONNECT_REQUESTED }
data class SshLifecycleObservation(val cursor:Long,val kind:SshLifecycleKind,val phase:SshOpenState,val remoteWork:SshRemoteWork,val eofStreams:Int)

sealed interface SshInputStatus {
    data object Pending:SshInputStatus
    data class Final(val outcome:InputWriteOutcome):SshInputStatus
}

/** In-process Application-lifetime custody ONLY. No constructor IO/launch, PID recovery,
 * TerminalOwner, initial attachment, mapped Available/SAFE or navigation receipt authority.
 * Raw transport is retained across views/tab/file-runtime configuration shutdown. */
class SshTerminalRegistry(private val ui:CoroutineDispatcher,applicationScope:CoroutineScope) {
    private val scope=CoroutineScope(applicationScope.coroutineContext+SupervisorJob(applicationScope.coroutineContext[Job]))
    private val gate=Any()
    private inner class Open: SshOpenToken {
        val id=SessionId("ssh-${UUID.randomUUID()}")
        val completed=CompletableDeferred<Outcome<SshLease>>()
        var state:SshOpenState=SshOpenState.Admitted
        var startupFinished=false
        var cancelled=false;var shellSubmitted=false;var transport:SshPtyTransport?=null
        var bootstrap:Lease?=null;var session:Session?=null;var engine:TerminalEngine?=null
        val stdout=Channel<ByteArray>(8);val stderr=Channel<ByteArray>(8)
        val output=Channel<ByteArray>(8)
        val wake=Channel<Unit>(Channel.CONFLATED)
        val display=MutableStateFlow<ShellEvent>(ShellEvent.StateChanged(ShellSessionState.Starting))
        var outputSubscribed=false;var remoteWork:SshRemoteWork=SshRemoteWork.Unknown
        val lifecycle=ArrayDeque<SshLifecycleObservation>()
        var eofCount=0;var lifecycleEvents=0L;var lifecycleGap=false
        val actions=linkedMapOf<Intent,Ticket?>();val tickets=mutableSetOf<Ticket>();val writers=mutableSetOf<Writer>()
        var bytes=0;var serial=0L;var intentGeneration=0L;var inFlight:Ticket?=null
        val origins=mutableMapOf<InputOrigin,Writer>()
        val pumpJobs=mutableListOf<Job>()
    }
    private inner class Lease(val source:Open):SshLease
    private inner class Writer(val source:Open,val origin:InputOrigin):InputWriter
    private inner class Intent(val writer:Writer,val serial:Long):InputIntent
    private inner class Ticket(val intent:Intent,val bytes:ByteArray):InputTicket {
        val issuer=this@SshTerminalRegistry
        val completed=CompletableDeferred<InputWriteOutcome>()
        var final:InputWriteOutcome?=null;var delivered=false
    }
    private val records=linkedMapOf<SshOpenToken,Open>()
    private val leases=mutableMapOf<SshLease,Open>()
    private fun <T> refused(message:String,code:FailureCode=FailureCode.DENIED):Outcome<T> = Outcome.Failed(Failure(code,message))
    private fun source(lease:SshLease)=synchronized(gate){leases[lease]}
    private fun displayLost(o:Open) {if(o.remoteWork !is SshRemoteWork.PeerChannelClosed)o.display.value=ShellEvent.StateChanged(ShellSessionState.Disconnected(o.id,false))}
    private fun event(o:Open,kind:SshLifecycleKind=SshLifecycleKind.PHASE) {
        if(o.lifecycleEvents==Long.MAX_VALUE){o.lifecycleGap=true;return}
        val cursor=++o.lifecycleEvents
        if(o.lifecycle.size>=128)o.lifecycleGap=true else o.lifecycle.addLast(SshLifecycleObservation(cursor,kind,o.state,o.remoteWork,o.eofCount))
    }
    fun lifecycle(token:SshOpenToken,afterCursor:Long):Outcome<List<SshLifecycleObservation>> = synchronized(gate){
        val o=records[token] ?: return refused("Foreign/retired SSH admission")
        if(afterCursor<0 || afterCursor>o.lifecycleEvents)return refused("Invalid SSH lifecycle cursor")
        if(o.lifecycleGap)return refused("SSH lifecycle ledger gap; current raw display is not ordered authority",FailureCode.AMBIGUOUS_OUTCOME)
        Outcome.Success(o.lifecycle.filter{it.cursor>afterCursor})
    }
    fun admitOpen(profile:SftpProfile,size:TerminalSize):Outcome<SshOpenToken> = synchronized(gate) {
        if(records.size>=128 || records.values.count {!it.startupFinished || it.state !is SshOpenState.Refused || it.transport?.localCloseStatus()?.let{close->!close.socketClosed || !close.libraryCleanupComplete}==true}>=8 || leases.size>=64)
            return refused("SSH custody/admission capacity",FailureCode.IO)
        if(size.columns !in 1..65535 || size.rows !in 1..65535 || size.pixelWidth !in 0..65535 || size.pixelHeight !in 0..65535)
            return refused("Bounded SSH terminal size required",FailureCode.INVALID_INPUT)
        val o=Open();val reserved=Lease(o);o.bootstrap=reserved;leases[reserved]=o;records[o]=o // discoverable BEFORE launch; returned capability never comes from a worker result
        scope.launch(Dispatchers.IO) {start(o,profile,size)}
        Outcome.Success(o)
    }
    fun openState(token:SshOpenToken):Outcome<SshOpenState> = synchronized(gate) {records[token]?.let{Outcome.Success(it.state)} ?: refused("Foreign/retired SSH admission")}
    suspend fun awaitOpen(token:SshOpenToken):Outcome<SshLease> {
        val o=synchronized(gate){records[token]} ?: return refused("Foreign/retired SSH admission")
        val result=o.completed.await() // wait cancellation never cancels deferred/owner or closes the channel
        return synchronized(gate){
            if(result is Outcome.Success && leases[result.value]!==o)refused("Bootstrap SSH reference released; explicit existing admission retain required") else result
        }
    }
    fun retireOpen(token:SshOpenToken):Outcome<SshOpenState> = synchronized(gate) {
        val o=records[token] ?: return refused("Foreign/retired SSH admission")
        if(!o.startupFinished)return refused("SSH admission worker still held")
        val knownRefusal=o.state is SshOpenState.Refused
        val knownClosed=o.state is SshOpenState.Accepted && o.remoteWork is SshRemoteWork.PeerChannelClosed && disposition(o) is SshReleaseDisposition.LocalTransportResourcesClosed
        if(!knownRefusal && !knownClosed)return refused("Live/pending/UNKNOWN SSH admission retained")
        if(o.transport?.localCloseStatus()?.let{!it.socketClosed || !it.libraryCleanupComplete}==true) return refused("Startup resource cleanup uncertain")
        o.engine?.dispose();o.pumpJobs.forEach{it.cancel()};o.wake.close();o.stdout.close();o.stderr.close();o.output.close();o.writers.clear();o.origins.clear();records.remove(token);Outcome.Success(o.state)
    }
    suspend fun cancelOpen(token:SshOpenToken):Outcome<Unit> {
        val o=synchronized(gate){
            val record=records[token] ?: return refused("Foreign/retired SSH admission")
            if(record.state is SshOpenState.Accepted || record.state is SshOpenState.Refused) return refused("Admission already final; explicit disconnect is separate")
            record.cancelled=true
            if(!record.shellSubmitted) {
                record.state=SshOpenState.Refused(SshRefusal.CANCELLED_BEFORE_SHELL)
                record.completed.complete(refused("SSH admission cancelled before shell submission"))
            } else record.state=SshOpenState.Unknown(SshStage.SHELL,true)
            event(record);record
        }
        withContext(Dispatchers.IO){o.transport?.abortSocketFirst()}
        return Outcome.Success(Unit) // submission; actual no-send versus UNKNOWN remains queryable
    }
    private suspend fun start(o:Open,profile:SftpProfile,size:TerminalSize) {
        try {startOwned(o,profile,size)}
        catch(failure:Exception) {
            o.transport?.abortSocketFirst()
            synchronized(gate){
                o.state=if(o.shellSubmitted)SshOpenState.Unknown(SshStage.SHELL,true) else SshOpenState.Refused(SshRefusal.IO)
                o.completed.complete(refused("SSH startup custody retained",FailureCode.AMBIGUOUS_OUTCOME));event(o)
            }
        } finally {synchronized(gate){
            o.startupFinished=true
            if(o.state is SshOpenState.Refused)o.bootstrap?.let{leases.remove(it)}
        }}
    }
    private suspend fun startOwned(o:Open,profile:SftpProfile,size:TerminalSize) {
        if(synchronized(gate){o.cancelled})return
        val created=SshPtyTransport.create(profile,SshPtyRequest(size,TermuxEmulatorAdapter.TERM))
        if(created is Outcome.Failed) {
            synchronized(gate){o.state=SshOpenState.Refused(SshRefusal.INVALID);o.completed.complete(created);event(o)};return
        }
        val transport=(created as Outcome.Success).value
        val allowed=synchronized(gate){o.transport=transport;!o.cancelled}
        if(!allowed){transport.abortSocketFirst();return}
        val result=transport.open {stage -> synchronized(gate){
            if(o.cancelled)false else {o.state=SshOpenState.Pending(stage);if(stage==SshStage.SHELL)o.shellSubmitted=true;event(o);true}
        }}
        when(result) {
            is SshOpenResult.Accepted -> {
                val accepted=synchronized(gate){
                    if(o.cancelled) {o.state=SshOpenState.Unknown(SshStage.SHELL,true);false}
                    else {o.session=Session(o);o.state=SshOpenState.Accepted(o.id,result.admission);event(o);true}
                }
                if(!accepted) {transport.abortSocketFirst();o.completed.complete(refused("SSH shell creation outcome retained after cancellation",FailureCode.AMBIGUOUS_OUTCOME));return}
                pumps(o,transport)
                withContext(ui) {o.engine=TerminalEngine(o.session!!,size,scope)}
                o.completed.complete(Outcome.Success(o.bootstrap!!))
            }
            is SshOpenResult.Refused -> synchronized(gate){
                o.state=SshOpenState.Refused(if(o.cancelled && !o.shellSubmitted)SshRefusal.CANCELLED_BEFORE_SHELL else result.reason);event(o);o.completed.complete(refused("SSH admission refused: ${result.reason}",if(result.reason==SshRefusal.PTY_REJECTED || result.reason==SshRefusal.SHELL_REJECTED)FailureCode.UNSUPPORTED else FailureCode.DENIED))
            }
            is SshOpenResult.Unknown -> synchronized(gate){
                o.state=if(o.cancelled && !o.shellSubmitted)SshOpenState.Refused(SshRefusal.CANCELLED_BEFORE_SHELL) else SshOpenState.Unknown(result.stage,result.shellMayExist);event(o);o.completed.complete(refused("SSH admission outcome retained",FailureCode.AMBIGUOUS_OUTCOME))
            }
        }
    }
    private fun pumps(o:Open,transport:SshPtyTransport) {
        o.display.value=ShellEvent.StateChanged(ShellSessionState.Live(o.id,ShellBoundary.UNKNOWN,null))
        fun pump(context:kotlin.coroutines.CoroutineContext=kotlin.coroutines.EmptyCoroutineContext,block:suspend CoroutineScope.()->Unit) {
            val job=scope.launch(context,start=CoroutineStart.LAZY,block=block)
            synchronized(gate){o.pumpJobs.add(job)};job.start()
        }
        // Each stream has independent bounded ingress. select alternates when both are ready;
        // no invented cross-stream remote total order or unbounded terminal transcript queue.
        for(error in listOf(false,true)) pump(Dispatchers.IO) {
            val queue=if(error)o.stderr else o.stdout
            try {
                while(isActive) when(val read=transport.read(error)) {
                    is SshReadResult.Bytes -> queue.send(read.bytes)
                    SshReadResult.Eof -> {synchronized(gate){o.eofCount++;event(o,if(error)SshLifecycleKind.STDERR_EOF else SshLifecycleKind.STDOUT_EOF)};break}
                    SshReadResult.Lost -> {synchronized(gate){event(o,SshLifecycleKind.TRANSPORT_LOST);displayLost(o)};break}
                }
            } finally {queue.close()}
        }
        pump {
            var outOpen=true;var errOpen=true;var stderrFirst=false
            while(outOpen || errOpen) {
                kotlinx.coroutines.selects.select<Unit> {
                    fun register(error:Boolean) {
                        val queue=if(error)o.stderr else o.stdout
                        queue.onReceiveCatching { result ->
                            if(result.isClosed) {if(error)errOpen=false else outOpen=false}
                            else o.output.send(result.getOrThrow())
                        }
                    }
                    if(stderrFirst){if(errOpen)register(true);if(outOpen)register(false)}
                    else {if(outOpen)register(false);if(errOpen)register(true)}
                }
                stderrFirst=!stderrFirst
            }
            o.output.close()
        }
        pump(Dispatchers.IO) {
            val close=transport.awaitPeerClose()
            synchronized(gate){
                if(close is SshPeerClose.Closed) {o.remoteWork=SshRemoteWork.PeerChannelClosed(close.exitStatus,close.signal);o.display.value=ShellEvent.StateChanged(ShellSessionState.Exited(o.id,close.exitStatus))}
                else displayLost(o)
                event(o,if(close is SshPeerClose.Closed)SshLifecycleKind.PEER_CLOSED else SshLifecycleKind.TRANSPORT_LOST)
            }
            transport.abortSocketFirst() // peer channel already ended/lost; local resources only, no remote tree-death claim
        }
        pump(Dispatchers.IO) {
            for(signal in o.wake) while(true) {
                val ticket=synchronized(gate){
                    val first=o.actions.entries.firstOrNull() ?: return@synchronized null
                    first.value?.also{o.inFlight=it}
                } ?: break
                val result=transport.write(ticket.bytes)
                synchronized(gate){
                    o.inFlight=null;o.actions.remove(ticket.intent);o.bytes-=ticket.bytes.size
                    ticket.bytes.fill(0);ticket.final=result;ticket.completed.complete(result)
                    if(result is InputWriteOutcome.Unknown) {event(o,SshLifecycleKind.INPUT_UNKNOWN);displayLost(o)}
                }
            }
        }
    }
    fun session(lease:SshLease):Outcome<TerminalSession> = source(lease)?.session?.let{Outcome.Success(it)} ?: refused("Foreign/released/not accepted SSH lease")
    fun engine(lease:SshLease):Outcome<TerminalEngine> = source(lease)?.engine?.let{Outcome.Success(it)} ?: refused("SSH engine not available")
    fun retain(lease:SshLease):Outcome<SshLease> = synchronized(gate){
        val o=leases[lease] ?: return refused("Foreign/released SSH lease")
        if(leases.size>=64)return refused("SSH reference capacity",FailureCode.IO)
        val next=Lease(o);leases[next]=o;Outcome.Success(next)
    }
    /** Explicit reference to this surviving in-process admission, not channel/PID recovery.
     * A closed transport stays closed; the same retained engine/status are returned. */
    fun retainAdmitted(token:SshOpenToken):Outcome<SshLease> = synchronized(gate){
        val o=records[token] ?: return refused("Foreign/retired SSH admission")
        if(o.state !is SshOpenState.Accepted || o.session==null || o.engine==null)return refused("No surviving accepted SSH session capability")
        if(leases.size>=64)return refused("SSH reference capacity",FailureCode.IO)
        val lease=Lease(o);leases[lease]=o;Outcome.Success(lease)
    }
    fun registerWriter(lease:SshLease,origin:InputOrigin):Outcome<InputWriter> = synchronized(gate){
        val o=leases[lease] ?: return refused("Foreign/released SSH lease")
        if(o.writers.size>=128)return refused("SSH writer capacity",FailureCode.IO)
        val writer=Writer(o,origin);o.writers.add(writer);Outcome.Success(writer)
    }
    fun beginInput(writer:InputWriter):Outcome<InputIntent> = synchronized(gate){
        val w=writer as? SshTerminalRegistry.Writer ?: return refused("Foreign SSH writer")
        val o=w.source
        if(records[o]!==o || w !in o.writers)return refused("Foreign/released SSH writer")
        if(o.actions.size+o.tickets.count {it.final!=null}>=128 || o.serial==Long.MAX_VALUE || o.intentGeneration==Long.MAX_VALUE)return refused("SSH intent custody capacity",FailureCode.IO)
        val intent=Intent(w,++o.serial);o.intentGeneration++;o.actions[intent]=null;Outcome.Success(intent)
    }
    fun abandonInput(intent:InputIntent):Outcome<Unit> = synchronized(gate){
        val i=intent as? SshTerminalRegistry.Intent ?: return refused("Foreign SSH intent")
        val o=i.writer.source
        if(records[o]!==o || !o.actions.containsKey(i) || o.actions[i]!=null)return refused("Only definitive unencoded SSH intent may be abandoned")
        o.actions.remove(i);o.wake.trySend(Unit);Outcome.Success(Unit)
    }
    fun enqueueInput(intent:InputIntent,bytes:ByteArray):Outcome<InputTicket> = synchronized(gate){
        val i=intent as? SshTerminalRegistry.Intent ?: return refused("Foreign SSH intent")
        val o=i.writer.source
        if(records[o]!==o || !o.actions.containsKey(i) || o.actions[i]!=null)return refused("Foreign/already encoded SSH intent")
        if(bytes.size>16384 || o.bytes+bytes.size>1024*1024 || o.tickets.size>=128)return refused("SSH input byte/ticket capacity",FailureCode.IO)
        val ticket=Ticket(i,bytes.copyOf());o.actions[i]=ticket;o.tickets.add(ticket);o.bytes+=bytes.size
        o.wake.trySend(Unit);Outcome.Success(ticket)
    }
    suspend fun flush(ticket:InputTicket):InputWriteOutcome {
        val t=synchronized(gate){
            val value=ticket as? SshTerminalRegistry.Ticket
            if(value==null || value.issuer!==this || value !in value.intent.writer.source.tickets || value.delivered)
                return InputWriteOutcome.Refused(Failure(FailureCode.DENIED,"Foreign/already delivered SSH ticket"))
            value
        }
        val result=t.completed.await() // cancellation does not cancel the write or discard its canonical ledger entry
        synchronized(gate){
            t.delivered=true
            if(result !is InputWriteOutcome.Unknown)t.intent.writer.source.tickets.remove(t)
        }
        return result
    }
    fun inputStatus(ticket:InputTicket):Outcome<SshInputStatus> = synchronized(gate){
        val t=ticket as? SshTerminalRegistry.Ticket ?: return refused("Foreign SSH ticket")
        if(t.issuer!==this || records[t.intent.writer.source]!==t.intent.writer.source)return refused("Foreign SSH ticket")
        Outcome.Success(t.final?.let{SshInputStatus.Final(it)} ?: SshInputStatus.Pending)
    }
    fun releaseWriter(writer:InputWriter):Outcome<Unit> = synchronized(gate){
        val w=writer as? SshTerminalRegistry.Writer ?: return refused("Foreign SSH writer")
        val o=w.source
        if(records[o]!==o || w !in o.writers)return refused("Foreign/released SSH writer")
        if(o.actions.keys.any{it.writer===w} || o.tickets.any{it.intent.writer===w})return refused("SSH writer still owns pending/UNKNOWN tickets")
        o.writers.remove(w);Outcome.Success(Unit)
    }
    suspend fun release(lease:SshLease):Outcome<SshReleaseDisposition> = synchronized(gate){
        val o=leases.remove(lease) ?: return refused("Foreign/released SSH lease")
        Outcome.Success(disposition(o))
    }
    private fun disposition(o:Open):SshReleaseDisposition {
        val close=o.transport?.localCloseStatus()
        if(close?.socketClosed==true && close.libraryCleanupComplete && o.actions.isEmpty() && o.tickets.isEmpty() && o.writers.none{it !in o.origins.values} && leases.values.none{it===o})
            return SshReleaseDisposition.LocalTransportResourcesClosed(o.remoteWork)
        return SshReleaseDisposition.Held(o.id,o.actions.size,o.tickets.count{it.final is InputWriteOutcome.Unknown})
    }
    suspend fun disconnect(lease:SshLease,consent:ExplicitDisconnect):Outcome<SshReleaseDisposition> {
        require(consent==ExplicitDisconnect.USER_CONFIRMED_DISCONNECT)
        val o=source(lease) ?: return refused("Foreign/released SSH lease")
        withContext(Dispatchers.IO){o.transport?.abortSocketFirst()}
        synchronized(gate){event(o,SshLifecycleKind.DISCONNECT_REQUESTED);displayLost(o)}
        return Outcome.Success(synchronized(gate){disposition(o)})
    }
    fun custody():List<SshCustody> = synchronized(gate){records.values.map{o->SshCustody(o.id,o.state,leases.values.count{it===o},o.actions.size,o.inFlight!=null,o.tickets.count{it.final is InputWriteOutcome.Unknown},o.transport?.localCloseStatus()?.socketClosed==true,o.lifecycleGap,o.remoteWork)}}
    fun shutdownDisposition():List<SshReleaseDisposition> = synchronized(gate){records.values.map(::disposition)} // no implicit close/cancel
    private inner class Session(private val source:Open):TerminalSession,RegisteredTerminalInput {
        init {for(origin in InputOrigin.entries)Writer(source,origin).also{source.origins[origin]=it;source.writers.add(it)}}
        override val id=source.id
        override fun beginInput(origin:InputOrigin):Outcome<InputIntent> = synchronized(gate){
            val writer=source.origins.getValue(origin)
            this@SshTerminalRegistry.beginInput(writer)
        }
        override fun abandonInput(intent:InputIntent)=this@SshTerminalRegistry.abandonInput(intent)
        override fun encodeInput(intent:InputIntent,encodedBytes:ByteArray)=this@SshTerminalRegistry.enqueueInput(intent,encodedBytes)
        override suspend fun flushInput(ticket:InputTicket)=this@SshTerminalRegistry.flush(ticket)
        override suspend fun writeInput(encodedBytes:ByteArray):Outcome<Unit> {
            val intent=beginInput(InputOrigin.KEY);if(intent is Outcome.Failed)return intent
            val i=(intent as Outcome.Success).value;val encoded=encodeInput(i,encodedBytes)
            if(encoded is Outcome.Failed){abandonInput(i);return encoded}
            return when(val result=flushInput((encoded as Outcome.Success).value)) {
                InputWriteOutcome.Written -> Outcome.Success(Unit)
                is InputWriteOutcome.Refused -> Outcome.Failed(result.failure)
                is InputWriteOutcome.Unknown -> refused(result.reason,FailureCode.AMBIGUOUS_OUTCOME)
            }
        }
        override suspend fun resize(size:TerminalSize):Outcome<Unit> = when(source.transport?.resize(size)) {
            SshResizeResult.Submitted -> Outcome.Success(Unit)
            else -> refused("SSH resize not confirmed",FailureCode.AMBIGUOUS_OUTCOME)
        }
        override suspend fun observeOutput(emit:suspend(ByteArray)->Unit):Outcome<Unit> {
            synchronized(gate){if(source.outputSubscribed)return refused("One retained SSH screen consumer only");source.outputSubscribed=true}
            try {for(bytes in source.output)emit(bytes);return Outcome.Success(Unit)}
            finally {synchronized(gate){source.outputSubscribed=false}} // subscriber cancellation NEVER closes a stream/transport
        }
        override suspend fun observeEvents(emit:suspend(ShellEvent)->Unit):Outcome<Unit> {source.display.collect{emit(it)}}
        override suspend fun requestDirectory(requestId:NavigationRequestId,location:Location)=refused<Unit>("SSH native helper/mapping not admitted",FailureCode.UNSUPPORTED)
        override suspend fun requestSafeBoundary(requestId:NavigationRequestId)=refused<Unit>("Raw SSH provides no authenticated safe phase",FailureCode.UNSUPPORTED)
        @Deprecated("Explicit registry lease release; never terminate remote work")
        override suspend fun close():Outcome<Unit> = refused("Use explicit SSH lease release; no implicit disconnect",FailureCode.UNSUPPORTED)
    }
}
