// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.terminal.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.nio.ByteBuffer
import java.util.IdentityHashMap
import java.util.UUID
import dev.muntedcrocodile.filexplorer.remote.HelperStartStage as ChannelStage

/** Actual Application-cohort issuer. No constructor IO/launch, public facts admission,
 * shell replacement, mapped Available/core Live or raw-channel upgrade. HostProofOnly
 * cannot cross the custody/mapping gate. Original source input survives native-control/
 * journal loss only under its pre-START durable epoch and surviving outer framing. */
class SshHelperOwner internal constructor(private val routes:SshRouteAuthority,
    private val deployments:HelperDeploymentAuthority,private val journals:HelperJournalProvider,
    private val ui:CoroutineDispatcher,applicationScope:CoroutineScope,private val budget:HelperOwnerBudget,
    private val channelFactory:HelperOwnerChannelFactory) : HelperAdmissionAuthority {
    private val gate=Any();private val scope=CoroutineScope(applicationScope.coroutineContext+SupervisorJob(applicationScope.coroutineContext[Job]))
    private val opens=IdentityHashMap<HelperOpenToken,Open>();private val members=IdentityHashMap<HelperAdmission,Open>()
    private val sources=IdentityHashMap<HelperSourceLease,Open>();private val references=IdentityHashMap<HelperReference,Open>()
    @Volatile private var accepting=true
    @Volatile private var poisoned=false
    private inner class Open(val route:SshRoutePermit,val profile:SftpProfile,val deployment:HelperDeploymentPermit,
        val size:TerminalSize,val allocation:Any):HelperOpenToken,HelperSessionPort {
        var status:HelperAdmissionStatus=HelperAdmissionStatus.Admitted
        val complete=CompletableDeferred<Outcome<HelperAdmission>>()
        var identity:HelperIdentity?=null;var record:HelperJournalRecord.Open?=null;var journal:HelperJournalStore?=null
        @Volatile var channel:HelperOwnerChannel?=null;val custody=HelperChannelCustody();var workerFinished=false
        var prefix:HelperIngressReceipt?=null;var admission:Admission?=null
        @Volatile var outer:ByteArray?=null;var clientNonce:ByteArray?=null;@Volatile var epoch=false;@Volatile var pty=false;@Volatile var parentExited=false;@Volatile var framing=true;@Volatile var control=true;@Volatile var rawOnly=false
        @Volatile var nativeReady=false;val protocol=NativeProtocol();var position:NativePosition?=null;@Volatile var cwd:HelperCwd?=null
        var session:HelperSession?=null;var engine:TerminalEngine?=null
        val display=MutableStateFlow<ShellEvent>(ShellEvent.StateChanged(ShellSessionState.Starting))
        val output=Channel<ByteArray>(8);var subscribed=false
        val wire=Mutex();var outgoing=0L;val decoder=HelperWire.Decoder()
        val wake=Channel<Unit>(Channel.CONFLATED);val pump=Mutex();val inputRecords=Mutex();val progress=MutableStateFlow(0L)
        var nextInput=0L;var sentInput=0L;var retiredInput=0L;var firstUnknown:Long?=null;var bytes=0
        val actions=linkedMapOf<Long,Intent>();val tickets=IdentityHashMap<InputTicket,Ticket>()
        var nextNative=0L;val directory=linkedMapOf<Long,NativeDirectory>()
        val directoryPump=Mutex()
        override val sessionId:SessionId get()=SessionId("helper:${checkNotNull(identity).key}")
        override fun begin(origin:InputOrigin)=beginInput(this,origin)
        override fun abandon(intent:InputIntent)=this@SshHelperOwner.abandon(intent)
        override fun encode(intent:InputIntent,bytes:ByteArray)=this@SshHelperOwner.encode(intent,bytes)
        override suspend fun flush(ticket:InputTicket)=this@SshHelperOwner.flush(ticket)
        override suspend fun resize(size:TerminalSize)=resizeSource(this,size)
        override suspend fun output(emit:suspend(ByteArray)->Unit):Outcome<Unit>{
            synchronized(gate){if(subscribed)return refused("One retained helper screen consumer");subscribed=true}
            try{for(bytes in output)emit(bytes);return Outcome.Success(Unit)}finally{synchronized(gate){subscribed=false}}
        }
        override suspend fun events(emit:suspend(ShellEvent)->Unit):Outcome<Unit>{display.collect{emit(it)}}
        var resizePending:TerminalSize?=null;var resizeQueued:TerminalSize?=null
    }
    private class Admission:HelperAdmission
    private class Source:HelperSourceLease
    private class Reference:HelperReference
    private inner class Intent(val source:Open,val id:Long,val origin:InputOrigin,val original:ShellOwner?):InputIntent {var ticket:Ticket?=null}
    private inner class Ticket(val intent:Intent,val length:Int,var payload:ByteArray?):InputTicket {
        val issuer=this@SshHelperOwner;val done=CompletableDeferred<InputWriteOutcome>()
        @Volatile var sent=false;@Volatile var state=HelperInputState.MAY_SEND;@Volatile var ack=HelperInputAck.NONE
        @Volatile var knowledge=HelperInputKnowledge.UNCERTAIN;var timer:Job?=null;@Volatile var final:InputWriteOutcome?=null;var consumed=false
    }
    internal data class HelperCwd(val at:NativePosition,val quality:String,val logical:String?,val physical:String?,val operation:Long)
    private fun <T> refused(reason:String,code:FailureCode=FailureCode.DENIED):Outcome<T> = Outcome.Failed(Failure(code,reason))
    private fun <T> Outcome<T>.value():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw SftpIoException(failure)}
    private fun update(c:Open,status:HelperAdmissionStatus){synchronized(gate){c.status=status}}
    private fun progress(c:Open){c.progress.value=c.progress.value+1;c.wake.trySend(Unit)}
    fun admissions():List<HelperOpenToken> = synchronized(gate){opens.keys.toList()}
    fun status(open:HelperOpenToken):Outcome<HelperAdmissionStatus> = synchronized(gate){opens[open]?.let{Outcome.Success(it.status)}?:refused("Foreign helper admission")}
    fun custody():List<HelperOwnerCustody> = synchronized(gate){opens.values.map{HelperOwnerCustody(it.identity?.let{_->it.sessionId},it.status,
        sources.values.count{c->c===it}+references.values.count{c->c===it},it.actions.size,it.bytes,it.rawOnly||it.epoch&&!controlAllowed(it),it.framing,it.pty,it.parentExited)}}
    fun admit(route:SshRoutePermit,profile:SftpProfile,deployment:HelperDeploymentPermit,size:TerminalSize):Outcome<HelperOpenToken> = synchronized(gate){
        if(!accepting||poisoned||opens.size>=64||size.columns !in 1..65535||size.rows !in 1..65535||size.pixelWidth !in 0..65535||size.pixelHeight !in 0..65535)return refused("Helper admission unavailable/capacity",FailureCode.IO)
        val allocation=budget.reserveContext()?:return refused("Retained helper context capacity",FailureCode.IO)
        val c=Open(route,profile,deployment,size,allocation);opens[c]=c
        scope.launch(Dispatchers.IO){start(c)} // registered original object BEFORE launch/IO
        Outcome.Success(c)
    }
    suspend fun awaitAdmission(open:HelperOpenToken):Outcome<HelperAdmission>{
        val c=synchronized(gate){opens[open]}?:return refused("Foreign helper admission")
        return c.complete.await() // waiter cancellation never cancels producer or drops custody
    }
    private fun controlAllowed(c:Open):Boolean = !poisoned&&!c.rawOnly&&c.journal?.allowsNewControl()==true
    private suspend fun store(c:Open,r:HelperJournalRecord):Boolean {
        if(!controlAllowed(c))return false
        val j=c.journal?:return false
        return withContext(NonCancellable+Dispatchers.IO){
            repeat(8){when(val result=j.transact(j.snapshot().revision,r)){
                is HelperPersistResult.Committed->return@withContext true
                is HelperPersistResult.RefusedNoWrite->if(result.reason!="Helper local revision changed"){poisoned=true;c.rawOnly=c.epoch;return@withContext false}
                is HelperPersistResult.Uncertain->{poisoned=true;c.rawOnly=c.epoch;return@withContext false}
            }}
            poisoned=true;c.rawOnly=c.epoch;false
        }
    }
    private suspend fun openRecord(c:Open,stage:HelperStartStage,start:Boolean=c.epoch):Boolean {
        val old=checkNotNull(c.record);val next=old.copy(stage=stage,startMayHaveEffect=start,inputMayOccur=start)
        if(!store(c,next))return false;c.record=next;return true
    }
    private suspend fun beforeStage(c:Open,stage:ChannelStage):Outcome<Unit> {
        val next=when(stage){ChannelStage.CONNECT->HelperStartStage.CONNECT_MAY_HAVE_EFFECT;ChannelStage.AUTHENTICATE->HelperStartStage.AUTH_MAY_HAVE_EFFECT
            ChannelStage.CHANNEL->HelperStartStage.AUTH_MAY_HAVE_EFFECT;ChannelStage.SUBSYSTEM->HelperStartStage.SUBSYSTEM_MAY_HAVE_EFFECT;ChannelStage.NAMESPACE->HelperStartStage.NAMESPACE_MAY_HAVE_EFFECT}
        if(!openRecord(c,next))return refused("Helper write-ahead journal unavailable",FailureCode.AMBIGUOUS_OUTCOME)
        if(stage==ChannelStage.NAMESPACE){
            val plan=checkNotNull(c.channel).planned()
            if(!store(c,HelperJournalRecord.Namespace(NamespaceJournalRecord("helper:${checkNotNull(c.identity).open}",c.profile.endpoint.id.value,NamespaceJournalPhase.STARTUP,plan.requestHex))))return refused("Helper prefix plan not durable")
            c.clientNonce=decodeHex(plan.requestHex.substring(8,72)) // same journaled correlation nonce, no new unrecorded challenge
        }
        update(c,HelperAdmissionStatus.Pending(next.name));return Outcome.Success(Unit)
    }
    private suspend fun start(c:Open){
        try {
            val j=journals.requested().value();c.journal=j
            if(journals.inherited())throw IOException("Inherited helper custody requires explicit recovery")
            routes.verifyProfile(c.route,c.profile).value();deployments.resolve(c.deployment,c.route,c.profile).value()
            c.identity=HelperIdentity(UUID.randomUUID().toString(),UUID.randomUUID().toString()) // on IO, never constructor/Main
            c.record=HelperJournalRecord.Open(checkNotNull(c.identity),c.profile.endpoint.id.value,
                deployments.resolve(c.deployment,c.route,c.profile).value().policyHex,deployments.resolve(c.deployment,c.route,c.profile).value().policyGeneration,HelperStartStage.ADMITTED)
            if(!store(c,checkNotNull(c.record)))throw IOException("Helper initial record not durable")
            val port=channelFactory.create(c.profile,c.route,routes,c.deployment,deployments,c.custody).value();c.channel=port
            if(port.open{beforeStage(c,it)}!=HelperOpenResult.Accepted)throw IOException("Helper subsystem not admitted")
            val prefix=port.namespace().value();c.prefix=prefix;port.resolve(prefix).value()
            val metadata=port.metadata(prefix).value();check(metadata.requestHex.length==192&&metadata.receiptHex.length==416)
            if(!store(c,HelperJournalRecord.Namespace(NamespaceJournalRecord("helper:${checkNotNull(c.identity).open}",c.profile.endpoint.id.value,NamespaceJournalPhase.WITNESS_FINAL,metadata.requestHex,metadata.receiptHex))))throw IOException("Helper prefix final not durable")
            c.session=HelperSession(c)
            withContext(ui){c.engine=TerminalEngine(checkNotNull(c.session),c.size,CoroutineScope(scope.coroutineContext+ui))}
            scope.launch(Dispatchers.IO){val result=port.read{bytes->acceptChunk(c,bytes)};if(result is Outcome.Failed)outerLost(c,"Helper outer framing unavailable")}
            scope.launch(Dispatchers.IO){if(port.stderr() is Outcome.Failed&&port.local().raw!=HelperRawRetirement.OPEN)outerLost(c,"Helper stderr/outer identity unavailable")}
            scope.launch(Dispatchers.IO){for(wake in c.wake)pumpInput(c)}
            if(!openRecord(c,HelperStartStage.HELLO_MAY_HAVE_EFFECT))throw IOException("Helper HELLO not durable")
            if(send(c,HelperWire.HELLO,checkNotNull(c.clientNonce)+ByteArray(4))!=HelperSubmitResult.Submitted)throw IOException("Helper HELLO uncertain")
        }catch(_:Exception){
            update(c,HelperAdmissionStatus.Unknown("Original helper admission/state held; no replacement"))
            c.complete.complete(refused("Helper admission held; no mapped authority",FailureCode.AMBIGUOUS_OUTCOME))
        }finally{synchronized(gate){c.workerFinished=true}}
    }
    private suspend fun send(c:Open,type:Int,body:ByteArray):HelperSubmitResult=c.wire.withLock {
        if(!c.framing)return@withLock HelperSubmitResult.RefusedNoSend
        val frame=HelperWire.encode(type,c.outgoing+1,body);c.outgoing++
        val result=checkNotNull(c.channel).submit(frame)
        if(result!=HelperSubmitResult.Submitted)outerLost(c,"Helper frame submission unknown; no replay")
        result
    }
    private suspend fun acceptChunk(c:Open,bytes:ByteArray){
        val frames=ArrayList<HelperFrame>(minOf(bytes.size/20+1,820))
        try{c.decoder.accept(bytes){frames.add(it)};for(frame in frames)accept(c,frame)}catch(_:Exception){c.channel?.identityLost();outerLost(c,"Helper type/identity/order lost")}
    }
    private fun capability(c:Open,body:ByteArray){val cap=checkNotNull(c.outer);check(body.size>=32&&body.copyOfRange(0,32).contentEquals(cap))}
    private suspend fun accept(c:Open,f:HelperFrame){
        check(c.framing)
        when(f.type){
            HelperWire.HELLO_REPLY->{
                check(c.outer==null&&f.body.copyOfRange(0,32).contentEquals(c.clientNonce));c.outer=f.body.copyOfRange(32,64)
                c.record=checkNotNull(c.record).copy(outerIncarnation=hex(checkNotNull(c.outer)))
                // Single commit BEFORE START/earliest CPR/user input. No epoch => NO raw fallback.
                if(!openRecord(c,HelperStartStage.START_MAY_HAVE_EFFECT,true))throw IOException("No durable input epoch")
                c.epoch=true
                val s=c.size;val size=ByteBuffer.allocate(8).putShort(s.rows.toShort()).putShort(s.columns.toShort()).putShort(s.pixelWidth.toShort()).putShort(s.pixelHeight.toShort()).array()
                if(send(c,HelperWire.START,HelperWire.payload(checkNotNull(c.outer),tail=size))!=HelperSubmitResult.Submitted)throw IOException("Helper START uncertain")
            }
            HelperWire.START_RESULT->{capability(c,f.body);check(c.epoch&&!c.pty);val b=ByteBuffer.wrap(f.body,32,24);check(b.int>0&&b.int>0&&b.long>0&&b.long>0);c.pty=true;progress(c)} // no PID recovery/authority
            HelperWire.DATA->{check(c.pty);c.output.send(f.body)}
            HelperWire.NATIVE->{check(c.pty);if(c.control)acceptNative(c,f.body)}
            HelperWire.INPUT_RESULT->{capability(c,f.body);inputResult(c,ByteBuffer.wrap(f.body,32,8).long,f.body[40].toInt())}
            HelperWire.INPUT_CONSUMED->{capability(c,f.body);inputConsumed(c,ByteBuffer.wrap(f.body,32,8).long)}
            HelperWire.CONTROL_LOST->{
                c.control=false;openRecord(c,HelperStartStage.CONTROL_LOST)
                holdDirectoryOutcomes(c,"Native control lost; effect receipt unknown")
                c.rawOnly=c.epoch;progress(c)
            }
            HelperWire.EXIT->{capability(c,f.body);check(c.pty&&!c.parentExited&&f.body[32].toInt() in 1..2);c.control=false;c.parentExited=true
                openRecord(c,HelperStartStage.CONTROL_LOST);holdDirectoryOutcomes(c,"Parent exited; members/effects unknown");c.rawOnly=c.epoch
                // Parent exit is NOT PTY EOF or descendant retirement. Keep that original
                // authenticated input route usable while its actual framing/PTY survives.
                c.display.value=ShellEvent.StateChanged(ShellSessionState.Exited(c.sessionId,ByteBuffer.wrap(f.body,33,4).int));progress(c)}
            HelperWire.RESIZE_RESULT->{capability(c,f.body);check(f.body[32].toInt() in 0..1);synchronized(gate){check(c.resizePending!=null);c.resizePending=null};drainResize(c)}
            HelperWire.CONTROL_RESULT->acceptLocalControl(c,f)
            HelperWire.ERROR->throw IOException("Helper fixed protocol refusal")
            else->throw IOException("Unsupported helper frame")
        }
    }
    private suspend fun acceptNative(c:Open,bytes:ByteArray){
        val frame=c.protocol.parse(bytes)
        var observation:HelperCwd?=null
        when(frame.kind){
            "READY"->{check(!c.nativeReady&&frame.id==0L&&frame.body=="5.9.2-native7");c.nativeReady=true
                c.record=checkNotNull(c.record).copy(nativeId=frame.at.owner.session.value)
                if(openRecord(c,HelperStartStage.READY)){
                    val port=checkNotNull(c.channel);port.resolve(checkNotNull(c.prefix)).value();routes.verifyProfile(c.route,c.profile).value()
                    val member=Admission();synchronized(gate){c.admission=member;members[member]=c;c.status=HelperAdmissionStatus.RawReady(c.sessionId)}
                    c.complete.complete(Outcome.Success(member)) // not a core Live/Available/mapped lease
                }else{
                    // START/input epoch is already durable. Keep native ordering and the
                    // actual original PTY live, but publish NO new admission/current claim.
                    update(c,HelperAdmissionStatus.Unknown("READY journal held; original raw source only"))
                    c.complete.complete(refused("READY not durable; original source retained",FailureCode.AMBIGUOUS_OUTCOME))
                }
            }
            "CWD"->{check(c.nativeReady&&(frame.id==0L||synchronized(gate){c.directory[frame.id]!=null}));val b=frame.body.split(',');check(b.size==4&&b[1] in setOf("KNOWN","PHYSICAL_ONLY","UNKNOWN","TOO_LONG","UNREPRESENTABLE"))
                val logical=NativeProtocol.path(b[2],b[1]!="KNOWN");val physical=NativeProtocol.path(b[3],b[1]!="KNOWN");check(b[1]=="KNOWN"||logical==null)
                observation=HelperCwd(frame.at,b[1],logical,physical,frame.id)
                store(c,HelperJournalRecord.Observation(checkNotNull(c.identity),frame.at.sequence,frame.at.epoch,bytes.toString(Charsets.UTF_8)))
            }
            "BUSY","IDLE","READINESS_UNKNOWN"->Unit // ordered observations ONLY, never safety reservations
            else->acceptDirectory(c,frame)
        }
        c.protocol.commit(frame);synchronized(gate){c.position=frame.at;if(observation!=null)c.cwd=observation};progress(c)
    }
    override fun resolveHelper(member:HelperAdmission,route:SshRoutePermit):Outcome<HelperNamespaceObservation>{
        val c=synchronized(gate){members[member]}?:return refused("Foreign helper member")
        if(c.route!==route||!c.control||!c.framing||!c.nativeReady||!controlAllowed(c))return refused("Helper current authority unavailable")
        return checkNotNull(c.channel).resolve(checkNotNull(c.prefix))
    }
    override fun retainHelper(member:HelperAdmission):Outcome<HelperReference> = synchronized(gate){
        val c=members[member]?:return refused("Foreign helper member")
        if(references.size+sources.size>=64||!c.framing)return refused("Helper reference capacity/identity")
        val ref=Reference();references[ref]=c;Outcome.Success(ref)
    }
    override fun releaseHelper(reference:HelperReference):Outcome<HelperReleaseDisposition> = synchronized(gate){
        if(references.remove(reference)==null)return refused("Foreign helper reference")
        Outcome.Success(HelperReleaseDisposition.RELEASED_REFERENCE) // exact ref only; owner still retains work
    }
    fun retainSource(member:HelperAdmission):Outcome<HelperSourceLease> = synchronized(gate){
        val c=members[member]?:return refused("Foreign helper member")
        if(sources.size+references.size>=64)return refused("Helper source reference capacity")
        val source=Source();sources[source]=c;Outcome.Success(source)
    }
    /** Actual opening membership, not a public fact/session ID. Allows recovery of the
     * original live raw source after post-START journal failure without minting admission. */
    fun retainOriginalSource(open:HelperOpenToken):Outcome<HelperSourceLease> = synchronized(gate){
        val c=opens[open]?:return refused("Foreign original helper opening")
        if(!c.epoch||!c.pty||c.session==null||sources.size+references.size>=64)return refused("Original helper source not usable/capacity")
        val source=Source();sources[source]=c;Outcome.Success(source)
    }
    fun sourceSession(source:HelperSourceLease):Outcome<TerminalSession> = synchronized(gate){sources[source]?.session?.let{Outcome.Success(it)}?:refused("Foreign/unready source")}
    fun engine(source:HelperSourceLease):Outcome<TerminalEngine> = synchronized(gate){sources[source]?.engine?.let{Outcome.Success(it)}?:refused("Foreign/unready source engine")}
    suspend fun releaseSource(source:HelperSourceLease):Outcome<HelperSourceDisposition> = synchronized(gate){
        val c=sources.remove(source)?:return refused("Foreign helper source")
        Outcome.Success(if(c.framing&&c.pty&&!c.parentExited)HelperSourceDisposition.HeldLive(c.sessionId) else HelperSourceDisposition.HeldUnknown(c.identity?.let{_->c.sessionId}))
    }
    suspend fun shutdownDisposition():HelperShutdownDisposition {
        accepting=false
        val owned=synchronized(gate){opens.values.toList()}
        // Query channel custody outside the registry monitor; no external call/IO under it.
        return if(owned.isEmpty())HelperShutdownDisposition.ReleasedLocalReferences
            else if(owned.any{it.channel?.local()?.raw==HelperRawRetirement.UNCONFIRMED})HelperShutdownDisposition.LocalRetirementUnconfirmed
            else if(owned.any{it.parentExited})HelperShutdownDisposition.HeldUnknown
            else if(owned.any{it.framing&&it.pty})HelperShutdownDisposition.HeldLive else HelperShutdownDisposition.HeldUnknown
    }
    private fun beginInput(c:Open,origin:InputOrigin):Outcome<InputIntent> = synchronized(gate){
        if(!c.framing||!c.pty||!c.epoch||c.actions.size>=64||c.nextInput>=HelperWire.LIMIT)return refused("Original helper input unavailable/capacity")
        if(!budget.reserveIntent())return refused("Global helper input capacity")
        val intent=Intent(c,++c.nextInput,origin,c.position?.atOwner())
        c.actions[intent.id]=intent;Outcome.Success(intent)
    }
    private fun NativePosition.atOwner()=owner
    private fun abandon(token:InputIntent):Outcome<Unit> = synchronized(gate){
        val intent=token as? SshHelperOwner.Intent?:return refused("Foreign helper intent")
        val c=intent.source
        if(opens[c]!==c||c.actions[intent.id]!==intent||intent.ticket!=null)return refused("Only actual unencoded intent may abandon")
        c.actions.remove(intent.id);budget.releaseIntent();progress(c);Outcome.Success(Unit)
    }
    private fun encode(token:InputIntent,bytes:ByteArray):Outcome<InputTicket> = synchronized(gate){
        val intent=token as? SshHelperOwner.Intent?:return refused("Foreign helper intent")
        val c=intent.source
        if(opens[c]!==c||c.actions[intent.id]!==intent||intent.ticket!=null||!c.framing||bytes.size>16384||bytes.size>1024*1024-c.bytes)return refused("Original helper input encoding refused")
        if(!budget.addBytes(bytes.size))return refused("Global helper input byte capacity")
        val ticket=Ticket(intent,bytes.size,bytes.copyOf());intent.ticket=ticket;c.tickets[ticket]=ticket;c.bytes+=bytes.size;progress(c);Outcome.Success(ticket)
    }
    private suspend fun flush(token:InputTicket):InputWriteOutcome {
        val t=token as? SshHelperOwner.Ticket?:return InputWriteOutcome.Refused(Failure(FailureCode.DENIED,"Foreign helper ticket"))
        synchronized(gate){if(t.issuer!==this||opens[t.intent.source]!==t.intent.source)return InputWriteOutcome.Refused(Failure(FailureCode.DENIED,"Foreign helper ticket issuer"))
            t.final?.let{return it}}
        return t.done.await()
    }
    fun inputStatus(token:InputTicket):Outcome<HelperInputStatus> = synchronized(gate){
        val t=token as? SshHelperOwner.Ticket?:return refused("Foreign helper ticket")
        if(t.issuer!==this||opens[t.intent.source]!==t.intent.source)return refused("Foreign helper ticket issuer")
        Outcome.Success(HelperInputStatus(t.final,t.knowledge,t.ack!=HelperInputAck.CONSUMED))
    }
    private suspend fun inputWindow(c:Open):Boolean = c.inputRecords.withLock {
        val window=synchronized(gate){HelperJournalRecord.InputWindow(checkNotNull(c.identity),c.sentInput,c.retiredInput,c.firstUnknown,
            c.actions.values.mapNotNull{it.ticket}.filter{it.sent}.map{HelperInputMetadata(it.intent.id,it.intent.origin.ordinal,it.length,it.state,it.ack)})}
        store(c,window)
    }
    private suspend fun pumpInput(c:Open)=c.pump.withLock {
        while(c.framing&&c.pty&&c.epoch){
            val t=synchronized(gate){var selected:Ticket?=null
                for(action in c.actions.values){val ticket=action.ticket?:break;if(!ticket.sent){selected=ticket;ticket.sent=true;c.sentInput=maxOf(c.sentInput,ticket.intent.id);break}}
                selected}?:return@withLock
            if(t.length==0){
                // Definite no bytes; no invented helper INPUT_RESULT/invalid empty frame.
                synchronized(gate){t.state=HelperInputState.FULL;t.ack=HelperInputAck.CONSUMED;t.knowledge=HelperInputKnowledge.MEMORY_ONLY;t.final=InputWriteOutcome.Written;t.consumed=true}
                t.done.complete(InputWriteOutcome.Written);retireInput(c,t);continue
            }
            val durable=inputWindow(c)
            if(!durable&&(!c.epoch||!c.framing))return@withLock
            val result=send(c,HelperWire.INPUT,HelperWire.payload(checkNotNull(c.outer),t.intent.id,checkNotNull(t.payload)))
            if(result!=HelperSubmitResult.Submitted){unknownInput(c,t,"Outer helper write unknown; never replayed");return@withLock}
            // Install the lazy timer under the SAME monitor as FULL receipt cancellation.
            // A fast FULL/CONSUMED may already have retired this ticket before submit returns.
            val timer=synchronized(gate){
                if(t.state!=HelperInputState.MAY_SEND)null else{
                    t.state=HelperInputState.SUBMITTED
                    scope.launch(Dispatchers.IO,start=CoroutineStart.LAZY){delay(1500);unknownInput(c,t,"Helper input receipt missing; no replay")}.also{t.timer=it}
                }
            }
            timer?.start()
        }
    }
    private suspend fun unknownInput(c:Open,t:Ticket,reason:String){
        synchronized(gate){if(t.state in setOf(HelperInputState.FULL,HelperInputState.UNKNOWN,HelperInputState.MISSING_RESULT))return;t.state=HelperInputState.MISSING_RESULT;c.firstUnknown=minOf(c.firstUnknown?:t.intent.id,t.intent.id);t.final=InputWriteOutcome.Unknown(reason)}
        inputWindow(c);t.done.complete(checkNotNull(t.final));progress(c)
    }
    private suspend fun inputResult(c:Open,id:Long,status:Int){
        val t=synchronized(gate){c.actions[id]?.ticket}?:throw IOException("Unknown helper input result")
        check(t.sent&&status in 1..2)
        if(t.state==HelperInputState.UNKNOWN)check(status==2)
        if(t.state==HelperInputState.FULL){check(status==1);if(t.ack!=HelperInputAck.NONE)return} // no automatic ACK replay
        synchronized(gate){t.timer?.cancel();t.timer=null}
        if(status==2){synchronized(gate){t.state=HelperInputState.UNKNOWN;c.firstUnknown=minOf(c.firstUnknown?:id,id);t.final=InputWriteOutcome.Unknown("Actual helper PTY write uncertain; no replay")};inputWindow(c);t.done.complete(checkNotNull(t.final));progress(c);return}
        synchronized(gate){t.state=HelperInputState.FULL}
        val durable=inputWindow(c)
        synchronized(gate){t.knowledge=if(durable)HelperInputKnowledge.DURABLE else HelperInputKnowledge.MEMORY_ONLY;t.final=InputWriteOutcome.Written}
        t.done.complete(InputWriteOutcome.Written)
        // Only actual FULL, actual surviving framing/PTY and pre-durable epoch allow ACK in raw lane.
        check(c.epoch&&c.framing&&c.pty)
        synchronized(gate){t.ack=HelperInputAck.MAY_SEND}
        if(!c.rawOnly&&!poisoned)inputWindow(c)
        if(send(c,HelperWire.INPUT_ACK,HelperWire.payload(checkNotNull(c.outer),id))!=HelperSubmitResult.Submitted)return
        synchronized(gate){t.payload?.let{it.fill(0);c.bytes-=it.size;budget.releaseBytes(it.size);t.payload=null}}
        progress(c)
    }
    private suspend fun inputConsumed(c:Open,id:Long){
        val t=synchronized(gate){c.actions[id]?.ticket}?:throw IOException("Unknown helper input consume")
        check(t.state==HelperInputState.FULL&&t.ack==HelperInputAck.MAY_SEND)
        synchronized(gate){t.ack=HelperInputAck.CONSUMED;t.consumed=true}
        if(!c.rawOnly&&!poisoned)inputWindow(c)
        retireInput(c,t)
    }
    private suspend fun retireInput(c:Open,t:Ticket){
        synchronized(gate){check(t.state==HelperInputState.FULL&&t.ack==HelperInputAck.CONSUMED)
            c.actions.remove(t.intent.id);c.tickets.remove(t);c.retiredInput=maxOf(c.retiredInput,t.intent.id)
            t.payload?.let{it.fill(0);c.bytes-=it.size;budget.releaseBytes(it.size);t.payload=null};budget.releaseIntent()}
        if(!c.rawOnly&&!poisoned)inputWindow(c)
        progress(c)
    }
    private suspend fun outerLost(c:Open,reason:String){
        val first=synchronized(gate){if(!c.framing)false else{c.framing=false;c.control=false;true}}
        if(!first)return
        c.rawOnly=c.epoch;update(c,HelperAdmissionStatus.Unknown(reason));c.complete.complete(refused(reason,FailureCode.AMBIGUOUS_OUTCOME))
        if(c.identity!=null)c.display.value=ShellEvent.StateChanged(ShellSessionState.Disconnected(c.sessionId,false))
        val pending=synchronized(gate){c.actions.values.mapNotNull{it.ticket}.filter{it.state!=HelperInputState.FULL}}
        for(t in pending)if(t.sent)unknownInput(c,t,reason)else{
            val refused=InputWriteOutcome.Refused(Failure(FailureCode.DISCONNECTED,"Original ticket definitely not submitted before outer loss"))
            t.final=refused;t.done.complete(refused) // actual encoded ticket/bytes stay held; no reroute/replay
        }
        holdDirectoryOutcomes(c,"Outer identity lost; original outcome held, no replay")
        if(c.record!=null)openRecord(c,HelperStartStage.OUTER_LOST)
        progress(c)
    }
    private suspend fun holdDirectoryOutcomes(c:Open,reason:String){
        val pending=synchronized(gate){c.directory.values.filter{it.finalBody==null&&it.status !is NativeDirectoryStatus.LocalNoSend}}
        for(op in pending){
            // Possible effect remains unknown. A received final is immutable knowledge.
            op.status=NativeDirectoryStatus.Unknown(reason)
            store(c,op.record(HelperDirectoryStage.UNKNOWN))
        }
    }
    private suspend fun resizeSource(c:Open,size:TerminalSize):Outcome<Unit>{
        if(size.rows !in 1..65535||size.columns !in 1..65535||size.pixelWidth !in 0..65535||size.pixelHeight !in 0..65535)return refused("Helper resize bound")
        synchronized(gate){if(!c.framing||!c.pty)return refused("Original helper resize unavailable");c.resizeQueued=size}
        drainResize(c);return Outcome.Success(Unit) // submission only; no foreground/redraw ACK
    }
    private suspend fun drainResize(c:Open){
        val next=synchronized(gate){if(c.resizePending!=null)return;val n=c.resizeQueued?:return;c.resizeQueued=null;c.resizePending=n;n}
        val body=ByteBuffer.allocate(8).putShort(next.rows.toShort()).putShort(next.columns.toShort()).putShort(next.pixelWidth.toShort()).putShort(next.pixelHeight.toShort()).array()
        send(c,HelperWire.RESIZE,HelperWire.payload(checkNotNull(c.outer),tail=body))
    }
    suspend fun inspectRecovery():TerminalRecoveryState=when(val loaded=journals.requested()){
        is Outcome.Failed->TerminalRecoveryState.Blocked("Private helper opening/recovery held")
        is Outcome.Success->{val snapshot=loaded.value.snapshot()
            if(snapshot.poisoned)TerminalRecoveryState.Blocked("Helper journal uncertain; original knowledge retained")
            else TerminalRecoveryState.Ready(snapshot.records.map{r->TerminalRecoveryRecord(r.key,r::class.simpleName?:"HELPER","historical-only",
                when(r){is HelperJournalRecord.Open->r.stage.name;is HelperJournalRecord.Directory->r.stage.name;is HelperJournalRecord.Namespace->r.value.phase.name;else->"METADATA"},
                (r as? HelperJournalRecord.Directory)?.finalBody?.substringBefore(',')?.takeIf{it in setOf("APPLIED","FAILED","CANCELLED","REJECTED")},
                (r as? HelperJournalRecord.Directory)?.consumed?:false)})
        }
    }
    private fun hex(bytes:ByteArray)=bytes.joinToString(""){"%02x".format(it.toInt() and 255)}
    private fun decodeHex(s:String)=ByteArray(s.length/2){s.substring(it*2,it*2+2).toInt(16).toByte()}

    internal interface NativeDirectoryToken
    internal sealed interface NativeDirectoryStatus {
        data object WaitingInput:NativeDirectoryStatus
        data object Sent:NativeDirectoryStatus
        data object Queued:NativeDirectoryStatus
        data class LocalNoSend(val reason:String):NativeDirectoryStatus
        data class Final(val frame:NativeFrame,val durable:Boolean):NativeDirectoryStatus
        data class Unknown(val reason:String):NativeDirectoryStatus
    }
    private inner class NativeDirectory(val c:Open,val id:Long,val navigation:NavigationRequestId,
        val original:NativePosition,val target:AbsolutePath,val wire:String,val barrier:Long):NativeDirectoryToken {
        @Volatile var status:NativeDirectoryStatus=NativeDirectoryStatus.WaitingInput
        var sending=false;@Volatile var submitted=false;@Volatile var cancel=false;var cancelSent=false
        val sent=CompletableDeferred<Unit>();@Volatile var finalBody:String?=null;var finalFrame:NativeFrame?=null
        @Volatile var finalDurable=false;var ack=false;var consumeStarting=false;var retiring=false;@Volatile var consumed=false
        fun record(stage:HelperDirectoryStage,body:String=finalBody?:"",consumed:Boolean=this.consumed,retired:Boolean=false)=
            HelperJournalRecord.Directory(checkNotNull(c.identity),id,navigation.value,wire,barrier,stage,body,consumed,retired)
    }
    /** Internal shell-path protocol seam, not a public explorer/path mapping authority.
     * Public TerminalSession/TerminalOwner keep navigation refused until H3M/S admission. */
    internal suspend fun enqueueNativeDirectory(source:HelperSourceLease,navigation:NavigationRequestId,target:AbsolutePath):Outcome<NativeDirectoryToken>{
        val c=synchronized(gate){sources[source]}?:return refused("Foreign source lease")
        if(!controlAllowed(c)||!c.control||!c.framing)return refused("Helper directory authority unavailable")
        when(val verified=routes.verifyProfile(c.route,c.profile)){is Outcome.Failed->return verified;is Outcome.Success->Unit}
        val token=synchronized(gate){
            val current=c.cwd?:return refused("No actual native cwd")
            val logical=current.logical?:return refused("Native logical path unknown");val physical=current.physical?:return refused("Native physical path unknown")
            val position=c.position?:return refused("No native position")
            if(c.directory.size>=16||opens.values.sumOf{it.directory.size}>=64||c.nextNative>=800000000)return refused("Helper directory outcome capacity")
            val id=++c.nextNative
            val body=listOf(position.owner.session.value,position.owner.context,position.owner.generation,position.epoch,position.sequence,
                NativeProtocol.hex(logical),NativeProtocol.hex(physical),NativeProtocol.hex(target.value)).joinToString(",")
            NativeDirectory(c,id,navigation,position,target,"CD_REQUEST|$id|$body",c.nextInput).also{c.directory[id]=it}
        }
        if(!store(c,token.record(HelperDirectoryStage.WAITING_INPUT))){token.status=NativeDirectoryStatus.LocalNoSend("Journal refused before native request");token.sent.complete(Unit);return Outcome.Success(token)}
        scope.launch(Dispatchers.IO){dispatchDirectory(token)}
        return Outcome.Success(token)
    }
    internal fun nativeDirectoryStatus(token:NativeDirectoryToken):Outcome<NativeDirectoryStatus>{
        val op=token as? SshHelperOwner.NativeDirectory?:return refused("Foreign native directory token")
        return synchronized(gate){if(op.c.directory[op.id]!==op||opens[op.c]!==op.c)refused("Foreign/retired native directory")else Outcome.Success(op.status)}
    }
    private suspend fun dispatchDirectory(op:NativeDirectory)=op.c.directoryPump.withLock {
        val c=op.c
        try {
            while(true){
                val prior=synchronized(gate){
                    if(op.cancel)-2 else if(!controlAllowed(c)||!c.framing||!c.control)-3
                    else if(c.actions.values.any{it.id<=op.barrier&&it.ticket?.state in setOf(HelperInputState.MISSING_RESULT,HelperInputState.UNKNOWN)})-1
                    else if(c.actions.values.any{it.id<=op.barrier&&(it.ticket==null||it.ticket?.state!=HelperInputState.FULL)})0
                    else if(c.directory.values.any{it.id<op.id&&!it.consumed&&it.status !is NativeDirectoryStatus.LocalNoSend})0
                    else 1
                }
                if(prior<0){
                    val reason=when(prior){-2->"LOCAL_CANCELLED_BEFORE_SEND";-1->"LOCAL_PRIOR_INPUT_UNKNOWN_NO_SEND";else->"LOCAL_CONTROL_OR_JOURNAL_UNAVAILABLE_NO_SEND"}
                    store(c,op.record(HelperDirectoryStage.LOCAL_NO_SEND,consumed=true));op.status=NativeDirectoryStatus.LocalNoSend(reason);return@withLock
                }
                if(prior==1)break
                delay(2) // off Main, neither registry nor IO/output lock held; normal input remains live
            }
            val cancelled=synchronized(gate){if(op.cancel)true else{op.sending=true;false}}
            if(cancelled){
                store(c,op.record(HelperDirectoryStage.LOCAL_NO_SEND,consumed=true))
                op.status=NativeDirectoryStatus.LocalNoSend("LOCAL_CANCELLED_BEFORE_SEND");return@withLock
            }
            if(!store(c,op.record(HelperDirectoryStage.SENDING))){op.status=NativeDirectoryStatus.LocalNoSend("Journal refused before frame");return@withLock}
            val result=send(c,HelperWire.CONTROL,HelperWire.payload(checkNotNull(c.outer),op.barrier,op.wire.toByteArray(Charsets.US_ASCII)))
            if(result==HelperSubmitResult.Submitted){op.submitted=true;if(op.status==NativeDirectoryStatus.WaitingInput)op.status=NativeDirectoryStatus.Sent}
            else if(op.finalBody==null)op.status=NativeDirectoryStatus.Unknown("Native request delivery unknown")
        }catch(_:Exception){if(op.finalBody==null)op.status=NativeDirectoryStatus.Unknown("Directory dispatch held; no replay")}
        finally{op.sent.complete(Unit)}
    }
    internal suspend fun cancelNativeDirectory(token:NativeDirectoryToken):Outcome<Unit>{
        val op=token as? SshHelperOwner.NativeDirectory?:return refused("Foreign directory token")
        synchronized(gate){if(op.c.directory[op.id]!==op)return refused("Foreign directory operation");if(op.cancel)return Outcome.Success(Unit);op.cancel=true}
        progress(op.c)
        // Producer owns this continuation; user cancelling this wait cannot submit CANCEL ahead of future REQUEST.
        scope.launch(Dispatchers.IO){op.sent.await()
            if(op.submitted&&op.c.framing&&op.c.control&&!op.cancelSent&&op.finalBody==null){op.cancelSent=true
                send(op.c,HelperWire.CONTROL,HelperWire.payload(checkNotNull(op.c.outer),0,"CD_CANCEL|${op.id}|".toByteArray(Charsets.US_ASCII)))}
        }
        return Outcome.Success(Unit) // submission only; no fabricated native cancellation
    }
    internal suspend fun consumeNativeDirectory(token:NativeDirectoryToken):Outcome<Unit>{
        val op=token as? SshHelperOwner.NativeDirectory?:return refused("Foreign directory token")
        synchronized(gate){
            if(op.c.directory[op.id]!==op||op.finalBody==null||!op.finalDurable||!controlAllowed(op.c)||!op.c.framing||!op.c.control||op.consumeStarting)return refused("Native directory final not consumable")
            op.consumeStarting=true // reserve exactly once before any suspension/possible effect
        }
        // This internal entry is for an actual coordinator after its confirmed-location persistence.
        // No public mapped coordinator is composed by H3O.
        if(!store(op.c,op.record(HelperDirectoryStage.FINAL)))return refused("Native final journal held")
        op.ack=true
        val submitted=send(op.c,HelperWire.CONTROL,HelperWire.payload(checkNotNull(op.c.outer),0,"CD_ACK|${op.id}|${op.finalBody}".toByteArray(Charsets.US_ASCII)))
        return if(submitted==HelperSubmitResult.Submitted)Outcome.Success(Unit)else refused("CD consume submission unknown; never replayed",FailureCode.AMBIGUOUS_OUTCOME)
        // Submission only, never CONSUMED or retirement.
    }
    internal suspend fun retireNativeDirectory(token:NativeDirectoryToken):Outcome<NativeDirectoryStatus>{
        val op=token as? SshHelperOwner.NativeDirectory?:return refused("Foreign native directory token")
        val local=synchronized(gate){
            if(op.c.directory[op.id]!==op||!controlAllowed(op.c)||op.retiring)return refused("Directory retirement unavailable")
            val noSend=op.status is NativeDirectoryStatus.LocalNoSend
            if(!noSend&&!op.consumed)return refused("Actual native consume not delivered")
            op.retiring=true;noSend
        }
        val stage=if(local)HelperDirectoryStage.LOCAL_NO_SEND else HelperDirectoryStage.FINAL
        if(!store(op.c,op.record(stage,consumed=true,retired=true)))return refused("Directory retirement not durable")
        synchronized(gate){op.c.directory.remove(op.id)}
        return Outcome.Success(op.status) // journal retains historical outcome; never an implicit native retry
    }
    private suspend fun acceptLocalControl(c:Open,f:HelperFrame){
        capability(c,f.body);val id=ByteBuffer.wrap(f.body,32,8).long;val op=synchronized(gate){c.directory[id]}?:throw IOException("Unknown local control ID")
        val reason=f.body.copyOfRange(40,f.body.size).toString(Charsets.US_ASCII)
        check(reason in setOf("LOCAL_PRIOR_INPUT_UNKNOWN_NO_SEND","LOCAL_CANCELLED_BEFORE_SEND","LOCAL_CONTROL_UNAVAILABLE_NO_SEND","LOCAL_WRONG_NATIVE_CONTEXT_NO_SEND","LOCAL_CONTROL_CAPACITY_NO_SEND"))
        if(op.finalBody==null){store(c,op.record(HelperDirectoryStage.LOCAL_NO_SEND,consumed=true));op.status=NativeDirectoryStatus.LocalNoSend(reason)}
    }
    private suspend fun acceptDirectory(c:Open,frame:NativeFrame){
        val op=synchronized(gate){c.directory[frame.id]}?:throw IOException("Unknown native operation")
        check(op.sending&&frame.at.owner==op.original.owner&&op.status !is NativeDirectoryStatus.LocalNoSend)
        if(frame.kind in setOf("CD_INVALID","CD_STALE","CD_SLOT_BUSY","CD_BUSY","CD_STALE_ADMISSION","CD_MAPPING_CHANGED","CD_CONFLICT")){
            check(frame.body.isEmpty()&&op.finalBody==null);store(c,op.record(HelperDirectoryStage.LOCAL_NO_SEND,consumed=true));op.status=NativeDirectoryStatus.LocalNoSend(frame.kind);return
        }
        check(frame.kind in setOf("CD_QUEUED","CD_RESULT","CD_TOO_LATE","CD_CONSUMED"))
        if(frame.kind=="CD_TOO_LATE")check(frame.body.startsWith("APPLIED,")||frame.body.startsWith("FAILED,"))
        val b=frame.body.split(',');check(b.size==16)
        val n=(2..11).map{NativeProtocol.number(b[it],true)}
        check(frame.at.owner==op.original.owner&&n[0]==op.original.owner.context&&n[1]==op.original.owner.generation&&n[2]==op.original.epoch&&n[3]==op.original.sequence&&b[15]==NativeProtocol.hex(op.target.value))
        check(n[4]>=n[2]&&n[5]>=n[3]&&n[5]<frame.at.sequence)
        val effected=b[0] in setOf("APPLIED","FAILED")
        if(effected){
            check(n[6]>=n[4]&&n[7]>n[6]&&n[8]>=n[5]&&n[8]<frame.at.sequence)
            check(b[0]=="APPLIED"&&b[1]=="CD_APPLIED"&&n[9]==0L||b[0]=="FAILED"&&b[1]=="CD_FAILED"&&n[9]>0)
            if(op.finalBody==null)check(frame.at.epoch==n[7]&&frame.at.sequence==n[8]+1)
        }else check(n.drop(6).all{it==0L}&&b[12]=="UNKNOWN"&&b[13].isEmpty()&&b[14].isEmpty()&&
            (b[0]=="QUEUED"&&b[1]=="NO_EFFECT"||b[0]=="CANCELLED"&&b[1]=="CANCELLED_BEFORE_EFFECT"||b[0]=="REJECTED"&&b[1] in setOf("STALE_OWNER","SOURCE_CWD_CHANGED")))
        check(b[12] in setOf("KNOWN","PHYSICAL_ONLY","UNKNOWN","TOO_LONG","UNREPRESENTABLE"))
        val logical=NativeProtocol.path(b[13],b[12]!="KNOWN");val physical=NativeProtocol.path(b[14],b[12]!="KNOWN");check(b[12]=="KNOWN"||logical==null)
        if(effected&&op.finalBody==null){
            val observed=checkNotNull(c.cwd)
            check(observed.at.owner==op.original.owner&&observed.at.sequence==n[8]&&observed.at.epoch==n[7]&&observed.operation==op.id&&
                observed.quality==b[12]&&observed.logical==logical&&observed.physical==physical)
        }
        if(op.finalBody!=null)check(op.finalBody==frame.body)
        when(frame.kind){
            "CD_QUEUED"->{check(b[0]=="QUEUED"&&op.finalBody==null);op.status=NativeDirectoryStatus.Queued}
            "CD_CONSUMED"->{check(op.ack&&op.finalBody==frame.body);if(!store(c,op.record(HelperDirectoryStage.FINAL,consumed=true)))return;op.consumed=true}
            else->{check(b[0]!="QUEUED")
                if(op.finalBody==null){op.finalBody=frame.body;op.finalFrame=frame;op.finalDurable=store(c,op.record(HelperDirectoryStage.FINAL))}
                op.status=NativeDirectoryStatus.Final(checkNotNull(op.finalFrame),op.finalDurable)
            }
        }
        progress(c)
    }
}
