package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.util.IdentityHashMap
import kotlinx.coroutines.currentCoroutineContext
import java.util.concurrent.CancellationException

/** SAME concrete journal catalog + actual tree namespace. Private postcommit sink;
 * objects/facts alone never prove schema13 PLAN/request/JobID or readINTENT ordering. */
class ManagedTreeCatalogSession private constructor(internal val managed:ManagedContentCatalogSession,
    private val catalog:Any,internal val namespace:PrivateArchiveTreeNamespace) {
    internal var native=0L;private set
    private var consumer:ManagedTreeConsumer?=null
    private val inspections=IdentityHashMap<ManagedTreeNodeInspection,Unit>()
    private enum class ClaimState { NEW, OPENING, CLAIMED, UNKNOWN }
    private var claimState=ClaimState.NEW
    private var frozenForDisposition=false
    private var disposition:ManagedTreeDisposition?=null
    private var completedProducer:PrivateArchiveTreeProducer?=null
    private fun currentProduction(p:PrivateArchiveTreeProducer){
        completedProducer?.let{check(it!==p);disposition=null;completedProducer=null}
    }
    companion object {
        fun open(actualManagedSession:ManagedContentCatalogSession,actualCatalog:Any,namespace:PrivateArchiveTreeNamespace,
            retain:(ManagedTreeCatalogSession)->Unit):ManagedTreeCatalogSession {
            val s=ManagedTreeCatalogSession(actualManagedSession,actualCatalog,namespace);retain(s)
            synchronized(namespace.member.gate.monitor){
                s.validate(actualCatalog);namespace.attachCatalog(s)
                s.native=treeHandle(NativePrivateIo.treeCatalog0(actualManagedSession.native,namespace.member.resource.token,namespace.catalogOwner().resource.token))
            };return s
        }
    }
    internal fun validate(actual:Any){
        require(actual===catalog && managed.member.gate===namespace.member.gate && managed.context===namespace.context)
        managed.validate(actual);namespace.validate()
    }
    internal fun validateOriginal()=validate(catalog)
    /** SAME private catalog/session/namespace/work/permit only. Facts are NOT a
     * durable-intent acknowledgement, source or replay/adoption authority. This
     * reads issuer state/Native latches only, with no new metadata FD/path IO. */
    fun inspectIncompleteProof(actualCatalog:Any,work:NativeTreeSourceWork,
        permit:NativeIncompleteTreePermit):Outcome<NativeIncompleteTreeFacts> = try{
        require(actualCatalog===catalog&&work.producer.namespace===namespace)
        synchronized(namespace.member.gate.monitor){namespace.requireCatalog(this);namespace.requireProducer(work.producer)}
        require(permit.opening.matches(work)&&work.incompleteOpening()===permit.opening)
        val actual=permit.opening.inspectFacts(permit)?:error("Unconfirmed Native incomplete proof")
        Outcome.Success(actual)
    }catch(_:Exception){Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Original incomplete proof issuer unavailable"))}
    /** Original Engine-private post-INCOMPLETE_DISPOSING commit sink ONLY. The
     * opaque ticket is held for exact correlation, never proof of a disk commit. */
    suspend fun disposeIncomplete(actualCatalog:Any,work:NativeTreeSourceWork,permit:NativeIncompleteTreePermit,
        privateTicket:Any,retain:(NativeIncompleteTreeDisposition)->Unit):Outcome<Unit> =
        disposeIncompleteOwned(actualCatalog,work,permit,privateTicket,retain)
    internal suspend fun disposeIncompleteOwned(actualCatalog:Any,work:NativeTreeSourceWork,permit:NativeIncompleteTreePermit,
        privateTicket:Any,retain:(NativeIncompleteTreeDisposition)->Unit,closeActual:(Long)->Int=NativePrivateIo::closeSlot0):Outcome<Unit>{
        if(currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext}||work.onOperationThread())
            return Outcome.Failed(Failure(FailureCode.IO,"Cannot dispose incomplete TREE from owned work"))
        val actor=try{synchronized(namespace.member.gate.monitor){
            validate(actualCatalog);namespace.requireCatalog(this);namespace.requireProducer(work.producer)
            check(work.incompleteDisposition()==null&&claimState==ClaimState.NEW&&consumer==null&&!frozenForDisposition)
            check(inspectIncompleteProof(actualCatalog,work,permit) is Outcome.Success)
            NativeIncompleteTreeDisposition(this,work,permit,privateTicket,closeActual).also{work.retainIncompleteDisposition(it)}
        }}catch(cancel:CancellationException){throw cancel}catch(_:Exception){return Outcome.Failed(Failure(FailureCode.IO,"Original incomplete disposition unavailable; no replay"))}
        return actor.start(retain)
    }
    internal fun validateIncomplete(work:NativeTreeSourceWork,permit:NativeIncompleteTreePermit){
        validateOriginal();namespace.requireCatalog(this);namespace.requireProducer(work.producer)
        check(claimState==ClaimState.NEW&&consumer==null&&!frozenForDisposition)
        check(inspectIncompleteProof(catalog,work,permit) is Outcome.Success)
    }
    internal fun confirmIncomplete(actual:NativeIncompleteTreeDisposition,work:NativeTreeSourceWork){
        check(work.incompleteDisposition()===actual&&work.producer.namespace===namespace)
        namespace.requireProducer(work.producer)
        work.producer.incompleteDispositionConfirmed()
        completedProducer=work.producer
    }
    /** Facts only, before atomic PLAN admission; no consumer/grant is created. */
    fun inspectManifest(actualCatalog:Any,producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,
        maxAddressBytes:Long=8L*1024*1024):Outcome<List<ManagedTreePlanNode>> = try {
        synchronized(namespace.member.gate.monitor){validate(actualCatalog);namespace.requireProducer(producer);producer.requireManifestForFreeze(manifest)
            Outcome.Success(producer.planNodes(maxAddressBytes))}
    }catch(cancel:java.util.concurrent.CancellationException){throw cancel}
     catch(f:StorageFailure){Outcome.Failed(f.failure)}
     catch(_:Exception){Outcome.Failed(Failure(FailureCode.IO,"Original TREE manifest inspection unavailable"))}
    fun inspectNode(actualCatalog:Any,producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,file:PrivateArchiveTreeFile):Outcome<DirectoryEntry> =
        inspectNodeOwned(actualCatalog,producer,manifest,file)
    fun inspectNode(actualCatalog:Any,producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,directory:PrivateArchiveTreeDirectory):Outcome<DirectoryEntry> =
        inspectNodeOwned(actualCatalog,producer,manifest,directory)
    internal fun inspectNodeOwned(actualCatalog:Any,p:PrivateArchiveTreeProducer,m:PrivateArchiveTreeManifest,token:Any,closeActual:(Long)->Int=NativePrivateIo::closeSlot0):Outcome<DirectoryEntry> {
        val owner=try{synchronized(namespace.member.gate.monitor){
            require(actualCatalog===catalog);namespace.requireProducer(p);p.requireManifestForFreeze(m)
            namespace.member.gate.usable();require(inspections.size<64)
            ManagedTreeNodeInspection(this,p,p.planNode(token),closeActual).also{inspections[it]=Unit} // BEFORE ANY metadata/FD.
        }}catch(cancel:CancellationException){throw cancel}catch(_:Exception){return Outcome.Failed(Failure(FailureCode.IO,"Original TREE inspection unavailable"))}
        return owner.inspect()
    }
    internal fun retireInspection(actual:ManagedTreeNodeInspection)=synchronized(namespace.member.gate.monitor){check(inspections.remove(actual)!=null);Unit}
    fun inspectNodeOpenings(limit:Int=32):List<ManagedTreeNodeInspectionSnapshot> = synchronized(namespace.member.gate.monitor){
        require(limit in 1..64);java.util.Collections.unmodifiableList(inspections.keys.take(limit).map{it.snapshot()})}
    fun claim(actualCatalog:Any,claimTicket:Any,producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,
        aggregateMaxBytes:Long,retain:(ManagedTreeConsumer)->Unit):ManagedTreeConsumer {
        producer.sourceWork?.claimAttempt()
        require(aggregateMaxBytes>0)
        val c=synchronized(namespace.member.gate.monitor){validate(actualCatalog);check(consumer==null && claimState==ClaimState.NEW && !frozenForDisposition)
            namespace.requireProducer(producer);producer.requireManifest(manifest);currentProduction(producer);check(producer.actualConsumer==null)
            ManagedTreeConsumer(this,producer,manifest,claimTicket).also{claimState=ClaimState.OPENING;consumer=it;producer.actualConsumer=it}}
        try {
            retain(c)
            synchronized(namespace.member.gate.monitor){validate(actualCatalog);c.native=treeHandle(NativePrivateIo.treeClaim0(native,aggregateMaxBytes));claimState=ClaimState.CLAIMED}
            return c
        }catch(primary:Throwable){synchronized(namespace.member.gate.monitor){claimState=ClaimState.UNKNOWN};throw primary}
    }
    /** Parent durably freezes future admission first; this is not job-scope proof. */
    suspend fun freezeForDisposition(actualCatalog:Any,producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest):Outcome<Unit> {
        if(currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})return Outcome.Failed(Failure(FailureCode.IO,"Cannot retire TREE from owned operation"))
        try {
            synchronized(namespace.member.gate.monitor){
                validate(actualCatalog);namespace.requireProducer(producer);currentProduction(producer)
                if(frozenForDisposition){producer.requireDisposableManifest(manifest);return Outcome.Success(Unit)}
                producer.requireManifestForFreeze(manifest)
                check(claimState==ClaimState.NEW || claimState==ClaimState.CLAIMED) // Explicit original attempt state, NEVER null inference.
                nativeResult(NativePrivateIo.treeFutureFreeze0(native,consumer?.native?:0L,claimState==ClaimState.NEW))
            }
            val closed=producer.freezeAndJoin();if(closed is Outcome.Failed)return closed
            synchronized(namespace.member.gate.monitor){producer.requireDisposableManifest(manifest);frozenForDisposition=true}
            return Outcome.Success(Unit)
        }catch(cancel:CancellationException){throw cancel}catch(_:Exception){return Outcome.Failed(Failure(FailureCode.IO,"Original TREE freeze unconfirmed"))}
    }
    /** ONLY original private post-DISPOSING-commit sink may invoke mutation. */
    suspend fun disposeTree(actualCatalog:Any,producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,
        dispositionTicket:Any,retain:(ManagedTreeDisposition)->Unit):Outcome<Unit> =
        disposeTreeOwned(actualCatalog,producer,manifest,dispositionTicket,retain,NativePrivateIo::closeSlot0)
    internal suspend fun disposeTreeOwned(actualCatalog:Any,producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,
        dispositionTicket:Any,retain:(ManagedTreeDisposition)->Unit,closeActual:(Long)->Int):Outcome<Unit> {
        if(currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})return Outcome.Failed(Failure(FailureCode.IO,"Cannot dispose TREE from owned operation"))
        val actual=try{synchronized(namespace.member.gate.monitor){
            validate(actualCatalog);namespace.requireProducer(producer);producer.requireDisposableManifest(manifest)
            if(!frozenForDisposition||disposition!=null)return Outcome.Failed(Failure(FailureCode.IO,"Original TREE disposition unavailable; no replay"))
            ManagedTreeDisposition(this,producer,manifest,dispositionTicket,consumer?.native?:0L,closeActual).also{disposition=it}
        }}catch(cancel:CancellationException){throw cancel}catch(_:Exception){return Outcome.Failed(Failure(FailureCode.IO,"Original TREE disposition refused"))}
        return actual.start(retain)
    }
    internal fun confirmDisposition(actual:ManagedTreeDisposition,producer:PrivateArchiveTreeProducer){
        check(disposition===actual && frozenForDisposition)
        producer.dispositionConfirmed(actual);completedProducer=producer;consumer=null;claimState=ClaimState.NEW;frozenForDisposition=false
        // Keep original completed disposition until next producer is actually claimed/registered.
    }
    internal suspend fun openRead(request:StrictReadRequest,permit:ManagedTreeReadPermit,registry:OwnedIoRegistry,
        slot:OwnedIoRegistry.Slot,retain:(OwnedStrictRead)->Unit):Outcome<Unit> {
        val r=ManagedTreeStrictOwner(this,request.owned(),permit,registry,slot)
        permit.consumer.attach(permit,r);return r.open(retain)
    }
}
class ManagedTreeReadGrant internal constructor(val request:StrictReadRequest,val admission:PrivateReadAdmission)
class ManagedTreeConsumer internal constructor(internal val session:ManagedTreeCatalogSession,
    private val producer:PrivateArchiveTreeProducer,private val manifest:PrivateArchiveTreeManifest,private val claimTicket:Any) {
    internal var native=0L
    private var frozen=false
    private val intents=IdentityHashMap<Any,ManagedTreeReadPermit>()
    private val readers=IdentityHashMap<ManagedTreeReadPermit,OwnedStrictRead?>()
    /** Original catalog has durably recorded this exact per-file readINTENT first. */
    fun readIntent(actualCatalog:Any,exactClaimTicket:Any,file:PrivateArchiveTreeFile,readIntentTicket:Any,cap:Long):ManagedTreeReadGrant {
        producer.sourceWork?.readAttempt()
        require(cap>0)
        return synchronized(session.namespace.member.gate.monitor){
            session.validate(actualCatalog);require(exactClaimTicket===claimTicket && !frozen && !intents.containsKey(readIntentTicket))
            require(readers.size<32 && intents.size<40000)
            producer.requireManifest(manifest)
            val source=producer.source(file)
            val p=ManagedTreeReadPermit(this,file,source,cap)
            intents[readIntentTicket]=p;readers[p]=null
            p.native=treeHandle(NativePrivateIo.treePermit0(session.native,native,file.node,cap))
            ManagedTreeReadGrant(StrictReadRequest(source,cap),p)
        }
    }
    internal fun attach(p:ManagedTreeReadPermit,r:OwnedStrictRead)=synchronized(session.namespace.member.gate.monitor){
        if(!frozen && readers.containsKey(p)&&readers[p]==null&&!p.used){p.used=true;readers[p]=r}
    }
    internal fun validateRead(p:ManagedTreeReadPermit,r:OwnedStrictRead,request:StrictReadRequest){
        require(!frozen && p.consumer===this && readers[p]===r && p.used && request.source==p.source && request.maxObservedBytes<=p.cap && request.offsetBytes==0L)
        session.namespace.requireCatalog(session);session.validateOriginal();producer.requireManifest(manifest)
    }
    suspend fun settleRead(r:OwnedStrictRead):Outcome<Unit>{
        val selected=synchronized(session.namespace.member.gate.monitor){readers.entries.firstOrNull{it.value===r}?.key}
            ?:return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign TREE reader"))
        val before=r.snapshot();val closed=r.closeAndJoin();if(closed is Outcome.Failed)return closed
        val after=r.snapshot()
        if(after.state!=StrictReadState.CLOSED||after.id!=before.id||after.request!=before.request)return Outcome.Failed(Failure(FailureCode.IO,"TREE reader close publication unconfirmed"))
        synchronized(session.namespace.member.gate.monitor){check(readers[selected]===r);readers.remove(selected)}
        return Outcome.Success(Unit)
    }
    suspend fun freezeAndJoin():Outcome<Unit>{
        if(currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})return Outcome.Failed(Failure(FailureCode.IO,"Cannot retire TREE consumer from owned operation"))
        val actual=synchronized(session.namespace.member.gate.monitor){frozen=true
            if(NativePrivateIo.treeConsumerFreeze0(session.native,native)!=0)return Outcome.Failed(Failure(FailureCode.IO,"Actual TREE consumer freeze unconfirmed"))
            readers.values.filterNotNull().toList()}
        actual.forEach{it.abort()}
        for(r in actual){val closed=settleRead(r);if(closed is Outcome.Failed)return closed}
        return Outcome.Success(Unit) // Parent STILL joins actual original job scope before SETTLED.
    }
}
internal class ManagedTreeReadPermit(val consumer:ManagedTreeConsumer,val file:PrivateArchiveTreeFile,val source:SourceObject,val cap:Long):PrivateReadAdmission {
    var native=0L;var used=false
    override fun toString()="ManagedTreeReadPermit(opaque)"
}
private fun treeHandle(n:Long):Long{if(n<=0)nativeResult((-n).toInt());check(n>0);return n}
private class ManagedTreeStrictOwner(private val session:ManagedTreeCatalogSession,private val request:StrictReadRequest,
    private val permit:ManagedTreeReadPermit,registry:OwnedIoRegistry,slot:OwnedIoRegistry.Slot):OwnedStrictReadOwner(request,"android-local-v1",registry,slot){
    private var resource:PrivateIoResource?=null;private var position=0L
    override suspend fun acquireStrict():DirectoryEntry{
        synchronized(session.namespace.member.gate.monitor){require(permit.consumer.session===session);permit.consumer.validateRead(permit,this,request)}
        val r=ownResource({PrivateIoResource(session.namespace.member.gate).also{session.namespace.member.gate.reserve(it)}}){if(it.closeNow() is Outcome.Failed)fail(FailureCode.IO,"TREE reader close unconfirmed")}
        resource=r
        return synchronized(session.namespace.member.gate.monitor){permit.consumer.validateRead(permit,this,request)
            nativeResult(NativePrivateIo.treeBorrow0(session.native,permit.consumer.native,permit.native,r.token))
            heldEntry(request.source.location as Location.Local,r.stat(false),session.namespace.context.bootId,"android-local-v1")}
    }
    override suspend fun readStrictActual(buffer:ByteArray,length:Int):Int=synchronized(session.namespace.member.gate.monitor){
        val n=NativePrivateIo.read0(resource!!.token,buffer,length,position);if(n<0)nativeResult(-n);if(n>0)position=Math.addExact(position,n.toLong());if(n==0)-1 else n}
    override suspend fun inspectStrictAfter():DirectoryEntry=synchronized(session.namespace.member.gate.monitor){heldEntry(request.source.location as Location.Local,resource!!.stat(false),session.namespace.context.bootId,"android-local-v1")}
    override fun signalStrictAbort(){}
}

/** Issuer-derived source facts ONLY, not a read/catalog/disposal capability. */
class ManagedTreePlanNode internal constructor(val index:Int,val parentIndex:Int,val entry:DirectoryEntry,
    val source:SourceObject,val file:PrivateArchiveTreeFile?,val directory:PrivateArchiveTreeDirectory?)
