// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.terminal.NativeProtocol
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Actual production owner, engine and private filesystem, SCRIPTED internal authenticated
 * channel boundary. No network, remote PTY execution, namespace attestation, app composition,
 * mapped authority or server custody proof. Public production factory has no such injection. */
class HelperOwnerTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}: ${failure}")}
    private suspend fun eventually(predicate:()->Boolean)=withTimeout(5000){while(!predicate())delay(2)}
    private fun profile():SftpProfile {
        val b=ByteArrayOutputStream();DataOutputStream(b).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}
        return SftpProfile(RemoteEndpoint(EndpointId("scripted-helper-account-r1"),RemoteProtocol.SFTP,"example.invalid",22),"fixture",
            listOf(SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(b.toByteArray()))),SftpCredentials{error("No network credentials")},1000)
    }
    private inner class Fixture:AutoCloseable {
        val root=Files.createTempDirectory("fx-helper-owner-")
        val ui=Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val job=SupervisorJob();val scope=CoroutineScope(job+Dispatchers.IO)
        val native=CopyOnWriteArrayList<FileChannel>();val failStore=AtomicBoolean()
        val openings=HelperJournalOpeningOwner.fixture(channels={p,o,a->
            (if(a==null)FileChannel.open(p,o)else FileChannel.open(p,o,a)).also{native.add(it)}
        },fault={if(failStore.get())throw IOException("Explicit owned store fault")})
        val storeMutex=Mutex();var journal:FileHelperJournal?=null
        val journals=object:HelperJournalProvider {
            override suspend fun requested():Outcome<FileHelperJournal> = storeMutex.withLock {
                journal?.let{return@withLock Outcome.Success(it)}
                when(val r=openings.open(root)){
                    is HelperJournalOpenResult.Ready->Outcome.Success(r.journal.also{journal=it})
                    else->Outcome.Failed(Failure(FailureCode.IO,"Owned opening refused"))
                }
            }
            override fun inherited()=false
            override suspend fun closeDisposition()=HelperShutdownDisposition.HeldUnknown
            override fun custody()=HelperStoreCustody(false,openings.inspection().map{HelperStoreOpening(it.identity,it.actualResources,it.unconfirmed,it.hasPrimaryFailure,it.published,it.logicalHeld)})
        }
        val p=profile();val route=object:SshRoutePermit{};val permit=object:HelperDeploymentPermit{}
        @Volatile var current=true
        val routes=object:SshRouteAuthority {
            override fun resolveRoute(permit:SshRoutePermit):Outcome<SshRouteFacts> = if(current&&permit===route)Outcome.Success(SshRouteFacts(p.endpoint,SshRouteAdmissionPhase.ACTIVE))else fail()
            override fun verifyProfile(permit:SshRoutePermit,profile:SftpProfile):Outcome<Unit> = if(current&&permit===route&&profile===p)Outcome.Success(Unit)else fail()
            override fun reserveNewUse(route:SshRoutePermit):Outcome<SshUsePermit> = error("Internal channel port only")
            override fun bindRetirement(use:SshUsePermit,capability:SshLocalRetirement):Outcome<Unit> = error("Internal channel port only")
            override fun checkStartup(use:SshUsePermit):Outcome<Unit> = error("Internal channel port only")
            override fun completeUse(use:SshUsePermit,disposition:SshUseDisposition,retirement:SshLocalRetirement?):Outcome<Unit> = error("Internal channel port only")
        }
        val deployments=object:HelperDeploymentAuthority {
            override fun resolve(permit:HelperDeploymentPermit,route:SshRoutePermit,profile:SftpProfile):Outcome<HelperDeploymentFacts> =
                if(permit===this@Fixture.permit&&route===this@Fixture.route&&profile===p&&current)
                    Outcome.Success(HelperDeploymentFacts(p.endpoint,HelperProtocolSelection.H2_NATIVE7_V1,HelperCustodyKind.HOST_PROOF_ONLY,"02".repeat(16),1,"SCRIPTED-NOT-NETWORK"))else fail()
        }
        val channels=CopyOnWriteArrayList<Script>()
        var next:(Script)->Unit={}
        val factory=HelperOwnerChannelFactory{profile,route,_,permit,_,_->
            check(profile===p&&route===this.route&&permit===this.permit)
            Outcome.Success(Script(this).also{next(it);channels.add(it)})
        }
        val owner=SshHelperOwner(routes,deployments,journals,ui,scope,HelperOwnerBudget(),factory)
        fun open()=owner.admit(route,p,permit,TerminalSize(80,24,0,0)).ok()
        suspend fun ready():Triple<HelperOpenToken,HelperAdmission,HelperSourceLease>{val open=open();val member=withTimeout(5000){owner.awaitAdmission(open)}.ok();withTimeout(5000){channels.forEach{it.initialCwdPublished.await()}};check(owner.custody().all{it.framingUsable}){"Scripted native protocol lost"};return Triple(open,member,owner.retainSource(member).ok())}
        fun record()=journal!!.snapshot().records.filterIsInstance<HelperJournalRecord.Open>().last()
        override fun close(){
            // ONLY exact scripted channels and this fixture's captured native descriptors.
            // Not production shutdown/disposal, remote termination or a custody upgrade.
            channels.forEach{it.incoming.close()};runBlocking{job.cancelAndJoin()};ui.close()
            native.forEach{it.close()}
            root.toFile().deleteRecursively()
        }
    }
    private fun <T> fail():Outcome<T> = Outcome.Failed(Failure(FailureCode.DENIED,"Foreign/stale scripted member"))
    private data class Cd(val id:Long,val fields:List<String>,val admittedEpoch:Long,val admittedSequence:Long,var final:String?=null)
    private inner class Script(val fixture:Fixture):HelperOwnerChannel {
        val initialCwdPublished=CompletableDeferred<Unit>()
        val consumedPublished=java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
        val incoming=Channel<ByteArray>(64);val writes=CopyOnWriteArrayList<HelperFrame>();val sentOrigins=CopyOnWriteArrayList<InputOrigin>()
        val journalIdentity=fixture.record().identity
        val incarnation=ByteArray(32){7};var server=0L;var nativeSeq=0L;var epoch=1L
        @Volatile var lost=false;@Volatile var result=1;@Volatile var autoInput=true;@Volatile var autoAck=true
        var beforeReady:()->Unit={};var beforeHello:()->Unit={};var startDurable=false
        val receipt=object:HelperIngressReceipt{}
        val request=ByteBuffer.allocate(96).putInt(1).put(ByteArray(64){1}).put(ByteArray(16){2}).putLong(1).putInt(1).array()
        val report=ByteBuffer.allocate(208).putInt(1).putInt(0).putLong(255).putInt(1).putInt(0)
            .put(request,4,64).put(ByteArray(32){3}).put(request,68,24).put(ByteArray(56){4}).putLong(1).array()
        val facts=HelperNamespaceFacts.decode(fixture.p.endpoint,request,report).ok()
        override suspend fun open(permit:suspend(dev.muntedcrocodile.filexplorer.remote.HelperStartStage)->Outcome<Unit>):HelperOpenResult {
            for(stage in dev.muntedcrocodile.filexplorer.remote.HelperStartStage.entries)if(permit(stage) is Outcome.Failed)return HelperOpenResult.Refused(FailureCode.IO)
            return HelperOpenResult.Accepted
        }
        private fun hex(b:ByteArray)=b.joinToString(""){"%02x".format(it.toInt() and 255)}
        override fun planned()=HelperPrefixMetadata(hex(request),"")
        override suspend fun namespace():Outcome<HelperIngressReceipt> = Outcome.Success(receipt)
        override fun resolve(receipt:HelperIngressReceipt):Outcome<HelperNamespaceObservation> = if(receipt===this.receipt&&!lost&&fixture.current)Outcome.Success(facts)else fail()
        override fun metadata(receipt:HelperIngressReceipt):Outcome<HelperPrefixMetadata> = if(receipt===this.receipt)Outcome.Success(HelperPrefixMetadata(hex(request),hex(report)))else fail()
        override suspend fun read(emit:suspend(ByteArray)->Unit):Outcome<Unit>{
            for(bytes in incoming){
                emit(bytes) // Actual owner parsing, journal and CWD publication finish first.
                val type=ByteBuffer.wrap(bytes).getShort(6).toInt()
                if(type==HelperWire.NATIVE){
                    val native=bytes.copyOfRange(20,bytes.size).toString(Charsets.UTF_8)
                    if(native.startsWith("CWD|0|"))initialCwdPublished.complete(Unit)
                    if(native.startsWith("CD_CONSUMED|"))native.split('|').getOrNull(1)?.toLongOrNull()?.let{consumedPublished.add(it)}
                }
            }
            return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"Owned stream end"))
        }
        override suspend fun stderr():Outcome<Unit>{awaitCancellation()}
        override fun identityLost(){lost=true;incoming.close()}
        override fun local()=HelperLocalDisposition(if(lost)HelperRawRetirement.UNCONFIRMED else HelperRawRetirement.OPEN,0,0,false,true)
        @Synchronized fun emit(type:Int,body:ByteArray){
            check(HelperWire.valid(type,body.size,true))
            val bytes=ByteBuffer.allocate(20+body.size).putInt(0x46584831).putShort(1).putShort(type.toShort()).putInt(body.size).putLong(++server).put(body).array()
            check(incoming.trySend(bytes).isSuccess)
        }
        @Synchronized fun native(kind:String,id:Long=0,body:String=""){
            emit(HelperWire.NATIVE,"$kind|$id|0123456789abcdef,$epoch,${++nativeSeq},1,1,ACTIVE|$body".toByteArray())
        }
        fun cwd(path:String,id:Long=0)=native("CWD",id,"OBSERVED,KNOWN,${NativeProtocol.hex(path)},${NativeProtocol.hex(path)}")
        fun full(id:Long,status:Int=1)=emit(HelperWire.INPUT_RESULT,HelperWire.payload(incarnation,id,byteArrayOf(status.toByte())))
        override suspend fun submit(bytes:ByteArray):HelperSubmitResult {
            val b=ByteBuffer.wrap(bytes);check(b.int==0x46584831&&b.short.toInt()==1);val type=b.short.toInt();val n=b.int;val seq=b.long;val body=ByteArray(n);b.get(body)
            check(seq==writes.size+1L);writes.add(HelperFrame(type,seq,body))
            when(type){
                HelperWire.HELLO->{beforeHello();emit(HelperWire.HELLO_REPLY,body.copyOfRange(0,32)+incarnation)}
                HelperWire.START->{
                    startDurable=fixture.record().let{it.startMayHaveEffect&&it.inputMayOccur&&it.stage==HelperStartStage.START_MAY_HAVE_EFFECT};check(startDurable)
                    emit(HelperWire.START_RESULT,ByteBuffer.allocate(56).put(incarnation).putInt(101).putInt(102).putLong(103).putLong(104).array())
                    beforeReady();native("READY",body="5.9.2-native7");cwd("/old");native("IDLE")
                }
                HelperWire.INPUT->{
                    val id=ByteBuffer.wrap(body,32,8).long
                    if(!fixture.failStore.get()){
                        val metadata=fixture.journal!!.snapshot().records.filterIsInstance<HelperJournalRecord.InputWindow>().filter{it.identity==journalIdentity}.flatMap{it.pending}.singleOrNull{it.id==id}
                        if(metadata!=null)sentOrigins.add(InputOrigin.entries[metadata.origin])
                    }
                    if(autoInput)full(id,result)
                }
                HelperWire.INPUT_ACK->if(autoAck)emit(HelperWire.INPUT_CONSUMED,body)
                HelperWire.RESIZE->emit(HelperWire.RESIZE_RESULT,incarnation+byteArrayOf(1))
            }
            return HelperSubmitResult.Submitted
        }
        private val cds=mutableMapOf<Long,Cd>()
        @Synchronized fun queued(wire:String){
            val parts=wire.split('|');check(parts[0]=="CD_REQUEST")
            val cd=Cd(parts[1].toLong(),parts[2].split(','),epoch,nativeSeq);cds[cd.id]=cd
            val b=cd.fields
            native("CD_QUEUED",cd.id,listOf("QUEUED","NO_EFFECT",b[1],b[2],b[3],b[4],cd.admittedEpoch,cd.admittedSequence,0,0,0,0,"UNKNOWN","","",b[7]).joinToString(","))
        }
        @Synchronized fun applied(id:Long,forgedTarget:Boolean=false){
            val cd=cds.getValue(id);val b=cd.fields
            val before=epoch+1;epoch+=2
            val path=NativeProtocol.path(b[7])!!;cwd(path,id)
            val final=listOf("APPLIED","CD_APPLIED",b[1],b[2],b[3],b[4],cd.admittedEpoch,cd.admittedSequence,before,epoch,nativeSeq,0,"KNOWN",b[7],b[7],if(forgedTarget)NativeProtocol.hex("/forged")else b[7]).joinToString(",")
            cd.final=final;native("CD_RESULT",id,final)
        }
        @Synchronized fun historical(id:Long)=native("CD_RESULT",id,checkNotNull(cds.getValue(id).final))
        @Synchronized fun consumed(id:Long)=native("CD_CONSUMED",id,checkNotNull(cds.getValue(id).final))
        fun inputIds()=writes.filter{it.type==HelperWire.INPUT}.map{ByteBuffer.wrap(it.body,32,8).long}
        fun control()=writes.filter{it.type==HelperWire.CONTROL}.map{it.body.copyOfRange(40,it.body.size).toString(Charsets.US_ASCII)}
    }
    private fun registered(f:Fixture,source:HelperSourceLease)=f.owner.sourceSession(source).ok() as RegisteredTerminalInput
    private fun ticket(input:RegisteredTerminalInput,origin:InputOrigin=InputOrigin.KEY,text:String="x")=input.encodeInput(input.beginInput(origin).ok(),text.toByteArray()).ok()

    @Test fun durableStartActualIssuerAndAllOriginsWrittenOnlyAfterFull()=runBlocking {
        Fixture().use{f->
            val (_,member,source)=f.ready();val s=f.channels.single();s.autoInput=false
            assertTrue(s.startDurable);assertTrue(f.record().inputMayOccur)
            assertTrue(f.owner.resolveHelper(object:HelperAdmission{},f.route) is Outcome.Failed)
            assertTrue(f.owner.resolveHelper(member,object:SshRoutePermit{}) is Outcome.Failed)
            assertTrue(f.owner.retainSource(object:HelperAdmission{}) is Outcome.Failed)
            val input=registered(f,source)
            for(origin in InputOrigin.entries){
                val id=s.inputIds().lastOrNull()?.plus(1)?:1;val t=ticket(input,origin)
                eventually{s.inputIds().contains(id)}
                val wait=async{input.flushInput(t)};delay(15);assertFalse(wait.isCompleted)
                s.full(id);assertEquals(InputWriteOutcome.Written,withTimeout(3000){wait.await()})
                eventually{f.owner.custody().single().inputItems==0}
                assertEquals(HelperInputKnowledge.DURABLE,f.owner.inputStatus(t).ok().knowledge)
            }
            assertEquals(InputOrigin.entries.size,s.inputIds().size);assertEquals(InputOrigin.entries,s.sentOrigins)
            val gated=HelperTerminalOwner(f.owner)
            assertTrue(gated.availability(Location.Remote(f.p.endpoint,AbsolutePath("/old"))) is TerminalAvailability.Unavailable)
            assertTrue(gated.reattach(f.owner.sourceSession(source).ok().id) is Outcome.Failed)
            assertTrue(f.owner.releaseSource(source).ok() is HelperSourceDisposition.HeldLive)
            assertEquals(HelperShutdownDisposition.HeldLive,f.owner.shutdownDisposition())
        }
    }
    @Test fun noDurableEpochMeansNoStartOrRawInputFallback()=runBlocking {
        Fixture().use{f->f.next={s->s.beforeHello={f.failStore.set(true)}}
            val open=f.open();assertTrue(withTimeout(5000){f.owner.awaitAdmission(open)} is Outcome.Failed)
            assertTrue(f.channels.single().writes.none{it.type==HelperWire.START||it.type==HelperWire.INPUT})
            assertTrue(f.owner.retainOriginalSource(open) is Outcome.Failed)
            assertFalse(f.record().inputMayOccur)
        }
    }
    @Test fun readyJournalFailureKeepsNativeOrderingAndOriginalRawSourceWithoutAdmission()=runBlocking {
        Fixture().use{f->f.next={s->s.beforeReady={f.failStore.set(true)}}
            val open=f.open();assertTrue(withTimeout(5000){f.owner.awaitAdmission(open)} is Outcome.Failed)
            val source=f.owner.retainOriginalSource(open).ok();val input=registered(f,source)
            val t=ticket(input,text="original");assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(t)})
            eventually{f.owner.custody().single().inputItems==0}
            assertEquals(HelperInputKnowledge.MEMORY_ONLY,f.owner.inputStatus(t).ok().knowledge)
            assertTrue(f.owner.custody().single().framingUsable);assertTrue(f.owner.custody().single().rawOnlyHeld)
            assertTrue(f.owner.enqueueNativeDirectory(source,NavigationRequestId("held"),AbsolutePath("/new")) is Outcome.Failed)
            assertTrue(f.owner.inspectRecovery() is TerminalRecoveryState.Blocked)
        }
    }
    @Test fun withheldIntentBlocksCdButAbandonProgressesAndCancelNeverPrecedesRequest()=runBlocking {
        Fixture().use{f->
            val (_,_,source)=f.ready();val input=registered(f,source);val s=f.channels.single()
            // CWD/IDLE can still be unread when raw admission resolves.
            eventually{s.nativeSeq==3L};delay(20)
            val held=input.beginInput(InputOrigin.IME).ok()
            val cd=f.owner.enqueueNativeDirectory(source,NavigationRequestId("wait"),AbsolutePath("/new")).ok()
            delay(40);assertTrue(s.control().isEmpty())
            val late=ticket(input,text="after admission");delay(20);assertTrue(s.inputIds().isEmpty())
            repeat(100){f.owner.cancelNativeDirectory(cd).ok()}
            eventually{f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.LocalNoSend}
            input.abandonInput(held).ok();assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(late)})
            assertTrue(s.control().isEmpty()) // NO REQUEST and NO native CANCEL for the local no-send.
            val held2=input.beginInput(InputOrigin.KEY).ok()
            val cd2=f.owner.enqueueNativeDirectory(source,NavigationRequestId("abandon"),AbsolutePath("/next")).ok()
            input.abandonInput(held2).ok();eventually{s.control().any{it.startsWith("CD_REQUEST|")}}
            assertTrue(f.owner.nativeDirectoryStatus(cd2).ok() is SshHelperOwner.NativeDirectoryStatus.Sent)
        }
    }
    @Test fun unknownPtyInputIsNotEvictedAndBlocksCdWhileLaterOrdinaryInputLives()=runBlocking {
        Fixture().use{f->
            val (_,_,source)=f.ready();val input=registered(f,source);val s=f.channels.single();s.result=2
            val unknown=ticket(input);assertTrue(withTimeout(3000){input.flushInput(unknown)} is InputWriteOutcome.Unknown)
            val cd=f.owner.enqueueNativeDirectory(source,NavigationRequestId("unknown"),AbsolutePath("/new")).ok()
            eventually{f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.LocalNoSend}
            s.result=1;val next=ticket(input,text="live");assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(next)})
            eventually{f.owner.custody().single().inputItems==1}
            assertTrue(s.writes.none{it.type==HelperWire.INPUT_ACK&&ByteBuffer.wrap(it.body,32,8).long==1L})
            assertTrue(f.owner.inputStatus(unknown).ok().outcome is InputWriteOutcome.Unknown);assertTrue(s.control().isEmpty())
        }
    }
    @Test fun poisonedStoreRetiresKnownMemoryFullWindowButAckUnknownNeverEvicts()=runBlocking {
        Fixture().use{f->
            val (_,_,source)=f.ready();val input=registered(f,source);val s=f.channels.single();f.failStore.set(true)
            repeat(140){val t=ticket(input);assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(t)});eventually{f.owner.custody().single().inputItems==0}}
            assertEquals(140,s.inputIds().size)
            s.autoAck=false
            val t=ticket(input);assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(t)})
            eventually{f.owner.custody().single().inputBytes==0}
            assertEquals(1,f.owner.custody().single().inputItems)
            assertTrue(f.owner.inputStatus(t).ok().consumePending)
            s.identityLost();eventually{!f.owner.custody().single().framingUsable}
            assertEquals(InputWriteOutcome.Written,f.owner.inputStatus(t).ok().outcome)
            assertTrue(input.beginInput(InputOrigin.KEY) is Outcome.Failed)
            assertEquals(1,f.owner.custody().single().inputItems)
        }
    }
    @Test fun sharedJournalPoisonRevokesEveryCohortControlBeforeItsNextWriteButKeepsOriginalRawInput()=runBlocking {
        Fixture().use{f->
            val (_,_,sourceA)=f.ready()
            val second=SshHelperOwner(f.routes,f.deployments,f.journals,f.ui,f.scope,HelperOwnerBudget(),f.factory)
            val openB=second.admit(f.route,f.p,f.permit,TerminalSize(80,24,0,0)).ok()
            val memberB=withTimeout(5000){second.awaitAdmission(openB)}.ok()
            val sourceB=second.retainSource(memberB).ok()
            eventually{f.journal!!.snapshot().records.filterIsInstance<HelperJournalRecord.Observation>().size==2}
            assertTrue(second.resolveHelper(memberB,f.route) is Outcome.Success)
            f.failStore.set(true)
            val a=registered(f,sourceA);val ta=ticket(a)
            assertEquals(InputWriteOutcome.Written,withTimeout(3000){a.flushInput(ta)})
            eventually{f.journal!!.snapshot().poisoned}
            // B has not attempted a journal write since A poisoned their actual shared store.
            assertTrue(second.resolveHelper(memberB,f.route) is Outcome.Failed)
            assertTrue(second.custody().single().rawOnlyHeld)
            assertTrue(second.enqueueNativeDirectory(sourceB,NavigationRequestId("shared-poison"),AbsolutePath("/new")) is Outcome.Failed)
            assertTrue(f.channels[1].control().isEmpty())
            val b=second.sourceSession(sourceB).ok() as RegisteredTerminalInput
            val tb=ticket(b,text="original B")
            assertEquals(InputWriteOutcome.Written,withTimeout(3000){b.flushInput(tb)})
            eventually{second.custody().single().inputItems==0}
            assertEquals(HelperInputKnowledge.MEMORY_ONLY,second.inputStatus(tb).ok().knowledge)
            assertTrue(second.custody().single().framingUsable)
        }
    }
    @Test fun originalTicketsNeverRerouteAcrossTwoIdenticalNativeIdsOrCohorts()=runBlocking {
        Fixture().use{f->
            val (openA,_,sourceA)=f.ready();val (openB,_,sourceB)=f.ready()
            val a=registered(f,sourceA);val b=registered(f,sourceB)
            assertNotEquals(f.owner.sourceSession(sourceA).ok().id,f.owner.sourceSession(sourceB).ok().id)
            val ia=a.beginInput(InputOrigin.PASTE).ok();val tb=ticket(b,text="B");assertEquals(InputWriteOutcome.Written,withTimeout(3000){b.flushInput(tb)})
            val ta=a.encodeInput(ia,"A".toByteArray()).ok();assertEquals(InputWriteOutcome.Written,withTimeout(3000){a.flushInput(ta)})
            assertEquals("A",f.channels[0].writes.single{it.type==HelperWire.INPUT}.body.drop(40).toByteArray().toString(Charsets.UTF_8))
            assertEquals("B",f.channels[1].writes.single{it.type==HelperWire.INPUT}.body.drop(40).toByteArray().toString(Charsets.UTF_8))
            val foreign=SshHelperOwner(f.routes,f.deployments,f.journals,f.ui,f.scope,HelperOwnerBudget(),f.factory)
            assertTrue(foreign.retainOriginalSource(openA) is Outcome.Failed);assertTrue(foreign.status(openB) is Outcome.Failed)
            assertTrue(foreign.inputStatus(ta) is Outcome.Failed)
        }
    }

    @Test fun actualFullBarrierThenCdFinalConsumeRetireAndHistoricalDoesNotReplaceCurrentCwd()=runBlocking {
        Fixture().use{f->
            val (_,_,source)=f.ready();val input=registered(f,source);val s=f.channels.single();s.autoInput=false
            val prior=ticket(input,text="old cwd bytes");eventually{s.inputIds().size==1}
            val cd=f.owner.enqueueNativeDirectory(source,NavigationRequestId("cd"),AbsolutePath("/new")).ok()
            delay(30);assertTrue(s.control().isEmpty())
            s.full(1);assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(prior)})
            eventually{s.control().size==1};s.queued(s.control().single())
            eventually{f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.Queued}
            assertTrue(f.owner.retireNativeDirectory(cd) is Outcome.Failed)
            s.applied(1)
            eventually{f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.Final}
            val original=f.owner.nativeDirectoryStatus(cd).ok() as SshHelperOwner.NativeDirectoryStatus.Final
            assertTrue(original.durable)
            // A later real source cwd, then a historical old result with newer envelope.
            s.epoch++;s.cwd("/later");s.historical(1)
            eventually{f.journal!!.snapshot().records.filterIsInstance<HelperJournalRecord.Observation>().last().nativeReport.contains(NativeProtocol.hex("/later"))}
            f.owner.consumeNativeDirectory(cd).ok();eventually{s.control().size==2}
            assertTrue(s.control().last().startsWith("CD_ACK|1|APPLIED,"))
            assertEquals(original,f.owner.nativeDirectoryStatus(cd).ok())
            s.consumed(1)
            eventually{1L in s.consumedPublished&&f.journal!!.snapshot().records.filterIsInstance<HelperJournalRecord.Directory>().single().consumed}
            f.owner.retireNativeDirectory(cd).ok()
            assertTrue(f.owner.nativeDirectoryStatus(cd) is Outcome.Failed)
            val next=f.owner.enqueueNativeDirectory(source,NavigationRequestId("next"),AbsolutePath("/next")).ok()
            eventually{s.control().size==3}
            assertEquals(NativeProtocol.hex("/later"),s.control().last().substringAfterLast('|').split(',')[5])
            assertTrue(f.owner.nativeDirectoryStatus(next).ok() is SshHelperOwner.NativeDirectoryStatus.Sent)
        }
    }
    @Test fun finalJournalLossPreservesKnownEffectButRefusesConsumeWhileRawInputRemainsLive()=runBlocking {
        Fixture().use{f->
            val (_,_,source)=f.ready();val s=f.channels.single();val cd=f.owner.enqueueNativeDirectory(source,NavigationRequestId("effect"),AbsolutePath("/new")).ok()
            eventually{s.control().size==1};s.queued(s.control().single())
            eventually{f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.Queued}
            f.failStore.set(true);s.applied(1)
            eventually{f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.Final}
            val known=f.owner.nativeDirectoryStatus(cd).ok() as SshHelperOwner.NativeDirectoryStatus.Final
            assertFalse(known.durable);assertTrue(known.frame.body.startsWith("APPLIED,"))
            assertTrue(f.owner.consumeNativeDirectory(cd) is Outcome.Failed)
            val input=registered(f,source);val t=ticket(input,text="still live")
            assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(t)})
            s.identityLost();eventually{!f.owner.custody().single().framingUsable}
            assertEquals(known,f.owner.nativeDirectoryStatus(cd).ok());assertEquals(1,s.control().size)
        }
    }
    @Test fun forgedReceiptCannotResolveOriginalOperationAndOuterLossHoldsPendingInputs()=runBlocking {
        Fixture().use{f->
            val (_,_,source)=f.ready();val s=f.channels.single();val cd=f.owner.enqueueNativeDirectory(source,NavigationRequestId("forge"),AbsolutePath("/new")).ok()
            eventually{s.control().size==1};s.queued(s.control().single())
            eventually{f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.Queued}
            val input=registered(f,source);s.autoInput=false;val pending=ticket(input)
            eventually{s.inputIds().size==1};s.applied(1,forgedTarget=true)
            eventually{!f.owner.custody().single().framingUsable}
            assertTrue(withTimeout(3000){input.flushInput(pending)} is InputWriteOutcome.Unknown)
            assertFalse(f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.Final)
            assertTrue(f.owner.consumeNativeDirectory(cd) is Outcome.Failed)
            assertTrue(input.beginInput(InputOrigin.KEY) is Outcome.Failed)
            assertEquals(1,s.inputIds().size);assertEquals(1,f.owner.custody().single().inputItems)
        }
    }
    @Test fun applicationFacadeNoConstructorIoCohortIdentityAndOpeningFailureRemainDiscoverable()=runBlocking {
        Fixture().use{f->
            val facade=ApplicationHelperOwners.fixture(f.root,f.ui,f.scope,f.factory,f.openings)
            val owner=facade.domain(f.routes,f.deployments).ok()
            assertSame(owner,facade.domain(f.routes,f.deployments).ok())
            assertTrue(f.openings.inspection().isEmpty());assertTrue(f.channels.isEmpty())
            val lookalike=object:HelperDeploymentAuthority{override fun resolve(permit:HelperDeploymentPermit,route:SshRoutePermit,profile:SftpProfile)=f.deployments.resolve(permit,route,profile)}
            assertTrue(facade.domain(f.routes,lookalike) is Outcome.Failed)
            // Definite corrupt/missing-root refusal, with no fresh source/channel or reset.
            Files.createDirectory(f.root.resolve("terminal-ssh-owner"))
            val open=owner.admit(f.route,f.p,f.permit,TerminalSize(80,24,0,0)).ok()
            assertTrue(withTimeout(3000){owner.awaitAdmission(open)} is Outcome.Failed)
            assertTrue(facade.inspectRecovery() is TerminalRecoveryState.Blocked)
            assertTrue(facade.storeCustody().openings.single().hasPrimaryFailure);assertFalse(facade.storeCustody().openings.single().published)
            assertTrue(f.channels.isEmpty());assertTrue(facade.shutdownDisposition()!=HelperShutdownDisposition.ReleasedLocalReferences)
        }
    }

    @Test fun nativeControlLossKeepsOnlyOriginalAuthenticatedRawLaneAndHoldsDirectoryOutcome()=runBlocking {
        Fixture().use{f->
            val (_,member,source)=f.ready();val s=f.channels.single()
            val cd=f.owner.enqueueNativeDirectory(source,NavigationRequestId("control-loss"),AbsolutePath("/new")).ok()
            eventually{s.control().size==1}
            s.emit(HelperWire.CONTROL_LOST,"CONTROL_CHANNEL_LOST".toByteArray())
            eventually{f.owner.custody().single().rawOnlyHeld}
            assertTrue(f.owner.nativeDirectoryStatus(cd).ok() is SshHelperOwner.NativeDirectoryStatus.Unknown)
            assertTrue(f.owner.resolveHelper(member,f.route) is Outcome.Failed)
            assertTrue(f.owner.enqueueNativeDirectory(source,NavigationRequestId("refuse"),AbsolutePath("/next")) is Outcome.Failed)
            val input=registered(f,source);val t=ticket(input,text="old raw source")
            assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(t)})
            assertEquals(HelperInputKnowledge.MEMORY_ONLY,f.owner.inputStatus(t).ok().knowledge)
            assertTrue(f.owner.custody().single().framingUsable)
        }
    }
    @Test fun retainedEngineRegistersImePasteAndCprOnItsOriginalSession()=runBlocking {
        Fixture().use{f->
            val (_,_,source)=f.ready();val s=f.channels.single();val engine=f.owner.engine(source).ok()
            withContext(f.ui){
                assertTrue(engine.send(TerminalInput.CommitText("é")))
                assertTrue(engine.send(TerminalInput.Paste("漢\n")))
            }
            eventually{f.owner.custody().single().inputItems==0&&s.inputIds().size==2}
            s.emit(HelperWire.DATA,"\u001b[6n".toByteArray())
            eventually{s.inputIds().size==3&&f.owner.custody().single().inputItems==0}
            val bytes=s.writes.filter{it.type==HelperWire.INPUT}.map{it.body.copyOfRange(40,it.body.size).toString(Charsets.UTF_8)}
            assertEquals(listOf("é","漢\r","\u001b[1;1R"),bytes) // existing emulator paste newline conversion
            assertEquals(listOf(InputOrigin.IME,InputOrigin.PASTE,InputOrigin.TERMINAL_RESPONSE),s.sentOrigins)
            assertSame(engine,f.owner.engine(source).ok())
        }
    }

    @Test fun parentExitNeverMeansDescendantRetirementAndOriginalPtyInputRemainsOwned()=runBlocking {
        Fixture().use{f->
            val (_,_,source)=f.ready();val s=f.channels.single();val input=registered(f,source)
            s.emit(HelperWire.EXIT,ByteBuffer.allocate(37).put(s.incarnation).put(1).putInt(0).array())
            eventually{f.owner.custody().single().parentExited}
            val t=ticket(input,text="existing descendant")
            assertEquals(InputWriteOutcome.Written,withTimeout(3000){input.flushInput(t)})
            assertTrue(f.owner.releaseSource(source).ok() is HelperSourceDisposition.HeldUnknown)
            assertEquals(HelperShutdownDisposition.HeldUnknown,f.owner.shutdownDisposition())
            assertTrue(f.owner.custody().single().framingUsable)
            assertTrue(f.owner.custody().single().rawOnlyHeld)
        }
    }

    @Test fun unusedApplicationShutdownNeverLaterOpensStorageOrAnotherCohort()=runBlocking {
        Fixture().use{f->
            val facade=ApplicationHelperOwners.fixture(f.root,f.ui,f.scope,f.factory,f.openings)
            val owner=facade.domain(f.routes,f.deployments).ok()
            assertEquals(HelperShutdownDisposition.ReleasedLocalReferences,facade.shutdownDisposition())
            assertTrue(facade.domain(f.routes,f.deployments) is Outcome.Failed)
            assertTrue(owner.admit(f.route,f.p,f.permit,TerminalSize(80,24,0,0)) is Outcome.Failed)
            assertTrue(facade.inspectRecovery() is TerminalRecoveryState.Blocked)
            assertTrue(facade.storeCustody().openings.isEmpty());assertTrue(f.channels.isEmpty())
            assertEquals(0,Files.list(f.root).use{it.count()}.toInt())
        }
    }
}
