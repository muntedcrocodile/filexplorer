package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Original journal/session controller. The archive's native producer is retained, never
 * copied into a second tree or reconstructed from persisted source/manifest facts. */
internal class ManagedTreeController(private val input:ManagedInputController,
    private val rows:MutableMap<ManagedTreeRef,ManagedTreeRecord>,private val scope:CoroutineScope,
    private val factory:ManagedInputFactory,private val retirementIssuer:Any,
    private val capture:suspend(()->Unit)->Unit,private val job:(JobId)->WorkJob?) {
    private val monitor=Any()
    private var session:ManagedTreeCatalogSession?=null
    private val preparations=IdentityHashMap<PreparedManagedTree,Preparation>()
    private var stopped=false
    private val reviews=IdentityHashMap<ManagedTreeDiscardReview,Pair<Preparation,ManagedTreeRecord>>()
    private val catalog get()=input.originalCatalogOwner()
    private inner class Preparation(val producer:PrivateArchiveTreeProducer,val manifest:PrivateArchiveTreeManifest) {
        val ref=ManagedTreeRef(UUID.randomUUID().toString())
        var phase=ManagedTreePhase.RESERVED;var failure:Failure?=null
        var plan:RecursivePlan?=null;var nodes:List<ManagedTreePlanNode>?=null
        var task:Deferred<PreparedManagedTree>?=null
        var taskAllocationUnknown=false
        var selecting=false
        val claimTicket=Any()
        var claimTask:Deferred<Unit>?=null
        var consumer:ManagedTreeConsumer?=null
        var actualJob:WorkJob?=null
        var executionScope:Job?=null
        var consumerFrozen=false
        var nodeIndex:Map<Location,ManagedTreePlanNode> = emptyMap()
        val readers=ArrayList<TreeReader>()
        var dispositionTask:Deferred<ManagedTreeDiscardReceipt>?=null
        var disposition:ManagedTreeDisposition?=null
        var dispositionReserved=false
        var retirementAttempted=false
        var retirementConfirmed=false
        val public=PreparedManagedTree.issue(ref,this){synchronized(monitor){
            val row=rows[ref]
            ManagedTreeStatus(ref,phase,row?.root,row?.manifestSha256,row?.nodeCount?:0,row?.regularBytes?:0,row?.job,failure)
        }}
    }
    private class DispositionOperation(val owner:ManagedTreeController):ThreadContextElement<DispositionOperation?>,
        AbstractCoroutineContextElement(Key) {
        companion object Key:CoroutineContext.Key<DispositionOperation> {
            private val active=ThreadLocal<DispositionOperation?>()
            fun onThread()=active.get()
            fun <T> during(owner:ManagedTreeController,action:()->T):T {
                val previous=active.get();active.set(DispositionOperation(owner))
                try{return action()}finally{active.set(previous)}
            }
        }
        override fun updateThreadContext(context:CoroutineContext)=active.get().also{active.set(this)}
        override fun restoreThreadContext(context:CoroutineContext,oldState:DispositionOperation?){active.set(oldState)}
    }
    private class Operation(val owner:ManagedTreeController):ThreadContextElement<Operation?>,
        AbstractCoroutineContextElement(Key),NegativeRetirementContext {
        companion object Key:CoroutineContext.Key<Operation> {
            private val active=ThreadLocal<Operation?>()
            fun onThread()=active.get()
            fun <T> during(owner:ManagedTreeController,action:()->T):T {
                val previous=active.get();active.set(Operation(owner))
                try{return action()}finally{active.set(previous)}
            }
        }
        override fun updateThreadContext(context:CoroutineContext)=active.get().also{active.set(this)}
        override fun restoreThreadContext(context:CoroutineContext,oldState:Operation?){active.set(oldState)}
    }
    fun open(){check(session==null);Operation.during(this){input.openTrees{actual->session=actual}}}
    internal fun inspectIncomplete(work:NativeTreeSourceWork,permit:NativeIncompleteTreePermit):Outcome<NativeIncompleteTreeFacts> =
        checkNotNull(session).inspectIncompleteProof(catalog,work,permit)
    internal suspend fun disposeIncomplete(work:NativeTreeSourceWork,permit:NativeIncompleteTreePermit,ticket:Any,
        retain:(NativeIncompleteTreeDisposition)->Unit):Outcome<Unit> =
        checkNotNull(session).disposeIncomplete(catalog,work,permit,ticket,retain)
    suspend fun retirementRefusal():Failure? = if((currentCoroutineContext()[Operation]?:Operation.onThread())?.owner===this ||
        (currentCoroutineContext()[DispositionOperation]?:DispositionOperation.onThread())?.owner===this)
        Failure(FailureCode.IO,"Original tree operation cannot retire its own catalog/task") else null
    private fun reject(code:FailureCode,message:String):Nothing=throw ManagedInputFailure(Failure(code,message))
    private fun <T> Outcome<T>.value():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ManagedInputFailure(failure)}
    suspend fun prepare(producer:PrivateArchiveTreeProducer,manifest:PrivateArchiveTreeManifest,
        targetMetadata:List<ManagedTreeTargetMetadata>,limits:RecursiveJobLimits,retain:(PreparedManagedTree)->Unit):PreparedManagedTree {
        val actual=synchronized(monitor){
            if(stopped)reject(FailureCode.CONFLICT,"Original tree catalog admission stopped")
            if(preparations.size>=64||rows.size>=4096)reject(FailureCode.UNSUPPORTED,"Original tree catalog capacity reached")
            if(preparations.values.any{it.producer===producer})reject(FailureCode.CONFLICT,"Original tree preparation already retained")
            Preparation(producer,manifest).also{preparations[it.public]=it}
        }
        try {
            val targets=Operation.during(this){
                retain(actual.public) // Actual original p/m retained BEFORE metadata/task/native work.
                val frozen=ArrayList<ManagedTreeTargetMetadata>()
                val iterator=targetMetadata.iterator();var text=0L
                while(iterator.hasNext()) {
                    require(frozen.size<10_001)
                    val target=iterator.next().owned{units->text=Math.addExact(text,units);require(text<=8L*1024*1024)}
                    require(target.nativeIndex==frozen.size)
                    frozen+=target
                }
                frozen
            }
            val negative=currentCoroutineContext().negativeRetirementContext()
            val task=try{scope.async(negative+Operation(this),start=CoroutineStart.LAZY){
                val issued=checkNotNull(session).inspectManifest(catalog,producer,manifest).value()
                require(issued.isNotEmpty()&&issued.size<=limits.maxItems&&issued.size==targets.size)
                var knownBytes=0L;var textUnits=0L
                val planned=ArrayList<PlannedNode>()
                for((index,node) in issued.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    require(node.index==index&&node.parentIndex in -1 until index)
                    require(index==0&&node.parentIndex==-1||index>0&&node.parentIndex>=0)
                    val entry=node.entry;val type=(entry.metadata.type as? Metadata.Reported)?.value
                    val current=if(node.file!=null)checkNotNull(session).inspectNode(catalog,producer,manifest,checkNotNull(node.file)).value()
                        else checkNotNull(session).inspectNode(catalog,producer,manifest,checkNotNull(node.directory)).value()
                    require(current.evidence==entry.evidence&&current.metadata.type==entry.metadata.type&&current.metadata.mode==entry.metadata.mode&&
                        current.metadata.owner==entry.metadata.owner&&current.metadata.group==entry.metadata.group)
                    require(type in setOf(EntryType.DIRECTORY,EntryType.REGULAR_FILE))
                    require((type==EntryType.DIRECTORY)==(node.directory!=null)&&(type==EntryType.REGULAR_FILE)==(node.file!=null))
                    require(node.source==SourceObject(entry.location,entry.evidence))
                    StrictReadRequest(node.source,1).owned()
                    var depth=0;var parent=node.parentIndex
                    while(parent>=0){require(issued[parent].directory!=null);depth++;require(depth<=limits.maxDepth);parent=issued[parent].parentIndex}
                    val target=targets[index]
                    require(!target.syntheticDirectory||type==EntryType.DIRECTORY)
                    (target.archiveMetadata.type as? Metadata.Reported)?.let{require(it.value==type)}
                    val bytes=if(type==EntryType.REGULAR_FILE)checkNotNull((entry.metadata.sizeBytes as? Metadata.Reported)?.value)else 0L
                    require(bytes>=0&&bytes<=limits.maxBytes-knownBytes);knownBytes+=bytes
                    textUnits+=entry.rawName.length+(entry.evidence.objectToken?.length?:0)+(entry.evidence.revisionToken?.length?:0)
                    require(textUnits<=limits.maxTextUnits)
                    planned+=PlannedNode(index,node.parentIndex.takeIf{it>=0},0,node.source,entry.rawName,checkNotNull(type),
                        entry.metadata.mode,entry.metadata.modified,null,entry.metadata.owner,entry.metadata.group,target,node.file?.sha256)
                }
                val plan=RecursivePlan(java.util.Collections.unmodifiableList(planned),limits.copy(),knownBytes,0)
                synchronized(monitor){actual.nodes=issued;actual.plan=plan;actual.nodeIndex=issued.associateBy{it.source.location}}
                capture {
                    check(!rows.containsKey(actual.ref))
                    rows[actual.ref]=ManagedTreeRecord(actual.ref,ManagedTreePhase.SEALED,planned.first().source,manifest.sha256,planned.size,knownBytes)
                } // Full original facts durably SEALED before capability delivery. Still NO native consumer.
                synchronized(monitor){actual.phase=ManagedTreePhase.SEALED}
                actual.public
            }}catch(primary:Throwable){synchronized(monitor){actual.taskAllocationUnknown=true};throw primary}
            synchronized(monitor){check(actual.task==null);actual.task=task}
            task.start()
            return try{task.await()}catch(cancel:CancellationException){task.cancel();withContext(NonCancellable){task.join()};throw cancel}
        }catch(primary:Throwable){
            synchronized(monitor){
                // Actual task joined above; its private SEALED publication follows all
                // metadata close ACKs and the original durable save. Lost delivery does
                // not erase that same live capability or reconstruct one from row facts.
                if(actual.phase!=ManagedTreePhase.SEALED||actual.task?.isCompleted!=true||actual.taskAllocationUnknown||rows[actual.ref]?.phase!=ManagedTreePhase.SEALED){
                    actual.phase=ManagedTreePhase.UNKNOWN;actual.failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original tree preparation remains retained")
                }
            }
            throw primary
        }
    }
    fun inspect(actual:PreparedManagedTree):ManagedTreeStatus = synchronized(monitor){
        if(!preparations.containsKey(actual))reject(FailureCode.INVALID_INPUT,"Foreign original tree preparation")
        actual.snapshot()
    }
    fun protects(location:Location):Boolean=synchronized(monitor){preparations.values.any{p->p.plan?.nodes?.any{it.source.location==location}==true}}
    fun select(prepared:PreparedManagedTree,limits:RecursiveJobLimits):RecursivePlan=synchronized(monitor){
        val actual=preparations[prepared]?:reject(FailureCode.INVALID_INPUT,"Foreign original tree admission")
        val row=rows[actual.ref]?:reject(FailureCode.CHANGED,"Original tree row unavailable")
        if(stopped||actual.selecting||actual.failure!=null||actual.phase!=ManagedTreePhase.SEALED||row.phase!=ManagedTreePhase.SEALED||
            row.job!=null||actual.claimTask!=null||actual.dispositionReserved||actual.task?.isCompleted!=true)
            reject(FailureCode.CHANGED,"Original tree admission is busy, uncertain or used")
        if(actual.producer.snapshot().state!=PrivateArchiveTreeState.SEALED)
            reject(FailureCode.CHANGED,"Original tree was stopped/frozen; no native claim attempted")
        val plan=checkNotNull(actual.plan)
        if(plan.nodes.size>limits.maxItems||plan.knownBytes>limits.maxBytes)reject(FailureCode.UNSUPPORTED,"Original tree exceeds this submission's chosen item/byte limit")
        for(node in plan.nodes){var depth=0;var parent=node.parent;while(parent!=null){depth++;parent=plan.nodes[parent].parent};if(depth>limits.maxDepth)reject(FailureCode.UNSUPPORTED,"Original tree exceeds this submission's chosen depth limit")}
        actual.selecting=true;plan.copy(limits=limits.copy())
    }
    fun releaseSelection(prepared:PreparedManagedTree)=synchronized(monitor){preparations[prepared]?.let{if(rows[it.ref]?.phase==ManagedTreePhase.SEALED)it.selecting=false}}
    /** Original engine mutex: same full PLAN/request/CLAIMED/JobID save follows. */
    fun recordClaim(prepared:PreparedManagedTree,id:JobId)=synchronized(monitor){
        val actual=preparations[prepared]?:reject(FailureCode.INVALID_INPUT,"Foreign tree admission")
        val row=rows.getValue(actual.ref)
        check(actual.selecting&&actual.phase==ManagedTreePhase.SEALED&&row.phase==ManagedTreePhase.SEALED&&row.job==null)
        rows[actual.ref]=row.copy(phase=ManagedTreePhase.CLAIMED,job=id)
        actual.phase=ManagedTreePhase.CLAIMED;actual.selecting=false
    }
    suspend fun admitCommitted(prepared:PreparedManagedTree,id:JobId) {
        val actual=synchronized(monitor){val p=preparations[prepared]?:reject(FailureCode.INVALID_INPUT,"Foreign tree admission")
            check(rows[p.ref]?.job==id&&rows[p.ref]?.phase==ManagedTreePhase.CLAIMED&&p.claimTask==null)
            p.actualJob=checkNotNull(job(id));p}
        val negative=currentCoroutineContext().negativeRetirementContext()
        try {
            val task=scope.async(negative+Operation(this),start=CoroutineStart.LAZY){
                val cap=checkNotNull(actual.nodes).filter{it.file!=null}.fold(0L){sum,node->
                    Math.addExact(sum,Math.multiplyExact(Math.addExact(checkNotNull(node.file).sizeBytes,1),2))}
                checkNotNull(session).claim(catalog,actual.claimTicket,actual.producer,actual.manifest,maxOf(1,cap)){consumer->
                    synchronized(monitor){check(actual.consumer==null);actual.consumer=consumer}
                }
                Unit
            }
            synchronized(monitor){actual.claimTask=task};task.start();task.await();task.join()
        }catch(primary:Throwable){
            synchronized(monitor){actual.phase=ManagedTreePhase.UNKNOWN;actual.failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original committed tree consumer remains uncertain; never replayed")}
            capture{rows[actual.ref]=rows.getValue(actual.ref).copy(phase=ManagedTreePhase.UNKNOWN)}
            throw primary
        }
    }
    private fun original(work:WorkJob,source:SourceObject):Pair<Preparation,ManagedTreePlanNode>?=synchronized(monitor){
        val row=rows.values.singleOrNull{it.job==work.id}?:return@synchronized null
        val actual=preparations.values.singleOrNull{it.ref==row.ref}
            ?:reject(FailureCode.AMBIGUOUS_OUTCOME,"Original native tree issuer unavailable; no reconstruction")
        if(actual.actualJob!==work)reject(FailureCode.CHANGED,"Original tree job identity differs")
        val node=actual.nodeIndex[source.location]?:reject(FailureCode.CHANGED,"Source is outside original tree PLAN")
        if(source!=node.source)reject(FailureCode.CHANGED,"Original tree source evidence changed")
        actual to node
    }
    fun inspectInput(work:WorkJob,source:SourceObject):DirectoryEntry? {
        val(actual,node)=original(work,source)?:return null
        val s=checkNotNull(session)
        return if(node.file!=null)s.inspectNode(catalog,actual.producer,actual.manifest,checkNotNull(node.file)).value()
            else s.inspectNode(catalog,actual.producer,actual.manifest,checkNotNull(node.directory)).value()
    }
    fun checkDirectory(work:WorkJob,node:PlannedNode):ObjectEvidence? {
        val actual=inspectInput(work,node.source)?:return null
        require(actual.metadata.type==Metadata.Reported(EntryType.DIRECTORY)&&actual.evidence==node.source.expected&&
            actual.metadata.mode==node.mode&&actual.metadata.owner==node.owner&&actual.metadata.group==node.group)
        return actual.evidence // Native inspected the EXACT current child set against the original node table.
    }
    suspend fun openInput(work:WorkJob,source:ObservedObject,registry:BackendRegistry):ContentReader? {
        val(actual,node)=original(work,SourceObject(source.location,source.evidence))?:return null
        val file=node.file?:reject(FailureCode.UNSUPPORTED,"Tree input must be the actual regular-file node")
        val backend=registry.resolve(source.location).value()
        if(!backend.supportsPrivateOwnedStrictRead())reject(FailureCode.UNSUPPORTED,"Original tree private reader unavailable")
        val cap=Math.addExact(file.sizeBytes,1);val id=UUID.randomUUID().toString();val intent=Any()
        capture {
            val row=rows.getValue(actual.ref);check(row.phase==ManagedTreePhase.CLAIMED&&row.job==work.id&&!row.futureReadsFrozen)
            require(row.reads.size<40_000)
            rows[actual.ref]=row.copy(reads=row.reads+ManagedTreeReadRecord(node.index,ManagedReadRecord(id,ManagedReadPhase.INTENT,cap)))
        }
        val reader=TreeReader(actual,node,id,cap)
        synchronized(monitor){actual.readers+=reader}
        try {
            val grant=checkNotNull(actual.consumer).readIntent(catalog,actual.claimTicket,file,intent,cap)
            check(grant.request==reader.expected)
            backend.openReadPrivateOwnedStrict(grant.request,grant.admission){held->reader.capture(held)}.value()
            reader.ready();return reader
        }catch(primary:Throwable){
            withContext(NonCancellable){val closed=reader.closeAndJoin();if(closed is Outcome.Failed)primary.addSuppressed(ContentCloseException(closed.failure))}
            throw primary
        }
    }
    private inner class TreeReader(val input:Preparation,val node:ManagedTreePlanNode,val id:String,cap:Long):ContentReader,AsyncContentClose {
        val expected=StrictReadRequest(node.source,cap)
        private var actual:OwnedStrictRead?=null;private var opening:StrictReadSnapshot?=null
        private val closure=Mutex();private var closed=false;private var failure:Failure?=null
        fun capture(value:OwnedStrictRead){
            check(actual==null);actual=value
            val first=value.snapshot();opening=first
            check(first.state==StrictReadState.OPENING&&first.request==expected&&first.observedBytes==0L&&first.readCalls==0L&&!first.eofObserved&&first.receipt==null)
        }
        suspend fun ready(){val snapshot=checkNotNull(actual).snapshot()
            check(snapshot.id==opening?.id&&snapshot.request==expected&&snapshot.state==StrictReadState.OPEN&&snapshot.observedBytes==0L&&snapshot.readCalls==0L)
            record(ManagedReadPhase.OPEN,snapshot)
        }
        private suspend fun record(phase:ManagedReadPhase,snapshot:StrictReadSnapshot)=capture {
            val row=rows.getValue(input.ref);val old=row.reads.single{it.actual.scopeId==id}
            rows[input.ref]=row.copy(reads=row.reads.map{if(it.actual.scopeId!=id)it else old.copy(actual=old.actual.copy(phase=phase,
                readId=snapshot.id,observedBytes=snapshot.observedBytes,readCalls=snapshot.readCalls,eofObserved=snapshot.eofObserved))})
        }
        override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=checkNotNull(actual).read(buffer,offset,length)
        override fun abort(){actual?.abort()}
        override fun close(){abort();if(!closed)throw ContentCloseException(Failure(FailureCode.IO,"Actual tree reader requires asynchronous close/join"))}
        override suspend fun closeAndJoin():Outcome<Unit> = closure.withLock {
            failure?.let{return@withLock Outcome.Failed(it)}
            if(closed)return@withLock Outcome.Success(Unit)
            val held=actual?:return@withLock Outcome.Failed(Failure(FailureCode.IO,"Original tree read opening not delivered; INTENT retained"))
            try {
                val receipt=held.finish()
                if(receipt is Outcome.Failed)failure=receipt.failure
                if(receipt is Outcome.Success)check(receipt.value.id==opening?.id&&receipt.value.request==expected&&receipt.value.checks.containsAll(StrictReadCheck.entries))
                val settled=checkNotNull(input.consumer).settleRead(held)
                if(settled is Outcome.Failed)failure=failure?:settled.failure
                val after=held.snapshot();check(after.id==opening?.id&&after.request==expected&&after.state==StrictReadState.CLOSED)
                record(if(failure==null)ManagedReadPhase.CLOSE_CONFIRMED else ManagedReadPhase.UNKNOWN,after)
            }catch(primary:Throwable){failure=failure?:Failure(FailureCode.IO,"Original tree reader settlement/publication unconfirmed");if(primary is CancellationException)throw primary}
            if(failure==null){closed=true;synchronized(monitor){input.readers.remove(this@TreeReader)};Outcome.Success(Unit)}else Outcome.Failed(checkNotNull(failure))
        }
    }
    suspend fun freezeJob(work:WorkJob) {
        val row=rows.values.singleOrNull{it.job==work.id}?:return
        val actual=synchronized(monitor){preparations.values.single{it.ref==row.ref}}
        capture{val original=rows.getValue(row.ref);rows[row.ref]=original.copy(futureReadsFrozen=true)}
        try {
            checkNotNull(actual.consumer).freezeAndJoin().value()
            synchronized(monitor){actual.consumerFrozen=true}
        }catch(primary:Throwable){
            synchronized(monitor){actual.failure=actual.failure?:Failure(FailureCode.IO,"Original tree consumer freeze remains unconfirmed");actual.phase=ManagedTreePhase.UNKNOWN}
            capture{rows[row.ref]=rows.getValue(row.ref).copy(phase=ManagedTreePhase.UNKNOWN)}
            throw primary
        }
    }
    fun captureExecutionScope(work:WorkJob,scope:Job)=synchronized(monitor){
        val row=rows.values.singleOrNull{it.job==work.id}?:return@synchronized
        val actual=preparations.values.single{it.ref==row.ref};check(actual.actualJob===work)
        val previous=actual.executionScope
        check(previous==null||previous===scope||previous.isCompleted)
        actual.executionScope=scope
    }
    /** Called only AFTER the original coroutineScope has completed, including an
     * interrupted path. Joined work is separate from successful bytes/native close. */
    suspend fun finishExecutionScope(work:WorkJob,scope:Job) {
        check(scope.isCompleted)
        val row=rows.values.singleOrNull{it.job==work.id}?:return
        val actual=synchronized(monitor){preparations.values.single{it.ref==row.ref}.also{check(it.actualJob===work&&it.executionScope===scope)}}
        if(work.state==JobState.PAUSED)return
        if(!row.futureReadsFrozen) {
            capture {
                if(work.state in setOf(JobState.RUNNING,JobState.QUEUED,JobState.CANCELLING)) {
                    work.state=JobState.NEEDS_ATTENTION
                    work.items.filter{it.snapshot.state !in setOf(ItemState.COMPLETED,ItemState.SKIPPED,ItemState.CANCELLED,ItemState.FAILED)}.forEach{item->
                        item.snapshot=item.snapshot.copy(state=ItemState.NEEDS_ATTENTION,failures=item.snapshot.failures+
                            Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original tree execution stopped; no automatic replay"))
                    }
                }
            }
            freezeJob(work)
        }
        if(synchronized(monitor){actual.consumerFrozen})confirmJobScopeJoined(work,scope)
    }
    suspend fun confirmJobScopeJoined(work:WorkJob,scope:Job) {
        check(scope.isCompleted)
        val row=rows.values.singleOrNull{it.job==work.id}?:return
        if(!row.futureReadsFrozen)return
        val actual=synchronized(monitor){preparations.values.single{it.ref==row.ref}}
        check(actual.executionScope===scope&&actual.consumerFrozen)
        capture{val original=rows.getValue(row.ref);val closed=original.reads.all{it.actual.phase==ManagedReadPhase.CLOSE_CONFIRMED}
            rows[row.ref]=original.copy(phase=if(closed)ManagedTreePhase.SETTLED else ManagedTreePhase.UNKNOWN,jobScopeJoined=closed)
        }
        synchronized(monitor){preparations.values.single{it.ref==row.ref}.phase=rows.getValue(row.ref).phase}
    }
    fun reviewDiscard(prepared:PreparedManagedTree):ManagedTreeDiscardReview=synchronized(monitor){
        val actual=preparations[prepared]?:reject(FailureCode.INVALID_INPUT,"Foreign tree preparation")
        val row=rows[actual.ref]?:reject(FailureCode.AMBIGUOUS_OUTCOME,"Original tree preparation is not durably sealed")
        if(actual.failure!=null||actual.taskAllocationUnknown||actual.selecting||actual.dispositionReserved||actual.dispositionTask!=null||actual.task?.isCompleted!=true)
            reject(FailureCode.AMBIGUOUS_OUTCOME,"Original tree work or closure remains uncertain")
        if(row.phase==ManagedTreePhase.SEALED) {
            require(row.job==null&&row.reads.isEmpty()&&!row.futureReadsFrozen)
        }else {
            val originalJob=row.job?.let(job)?:reject(FailureCode.UNSUPPORTED,"Original settled tree job is unavailable")
            if(row.phase!=ManagedTreePhase.SETTLED||!row.jobScopeJoined||!row.futureReadsFrozen||originalJob.state!=JobState.COMPLETED||
                row.reads.any{it.actual.phase!=ManagedReadPhase.CLOSE_CONFIRMED}||originalJob.items.any{it.snapshot.state!=ItemState.COMPLETED})
                reject(FailureCode.UNSUPPORTED,"Original tree lacks verified completed and actually joined consumers")
            for(node in checkNotNull(originalJob.plan).nodes)if(node.type==EntryType.REGULAR_FILE){
                val verification=originalJob.items[node.index].snapshot.checkpoint?.verification
                val file=checkNotNull(actual.nodes)[node.index].file?:reject(FailureCode.IO,"Original file token missing")
                if(verification?.digest!=Digest(ChecksumAlgorithm.SHA256,file.sha256)||verification.readBackBytes!=file.sizeBytes)
                    reject(FailureCode.UNSUPPORTED,"Original tree destination byte verification is incomplete")
            }
        }
        if(reviews.size>=16)reject(FailureCode.UNSUPPORTED,"Tree discard review capacity reached")
        ManagedTreeDiscardReview.issue(actual,prepared.snapshot()).also{reviews[it]=actual to row}
    }
    fun closeReview(review:ManagedTreeDiscardReview):Boolean=synchronized(monitor){reviews.remove(review)!=null}
    suspend fun discard(review:ManagedTreeDiscardReview,choice:ManagedTreeDiscardChoice):ManagedTreeDiscardReceipt {
        if(!choice.acceptLossOfRecoveryTree)reject(FailureCode.INVALID_INPUT,"Explicit recovery-tree loss confirmation required")
        val selected=synchronized(monitor){
            val selection=reviews[review]?:reject(FailureCode.CHANGED,"Original tree review is foreign or used")
            val actual=selection.first
            if(rows[actual.ref]!==selection.second||actual.dispositionReserved||actual.failure!=null)
                reject(FailureCode.CHANGED,"Original tree review no longer matches")
            reviews.remove(review);actual.dispositionReserved=true;actual.phase=ManagedTreePhase.FROZEN;selection
        }
        val actual=selected.first
        val negative=currentCoroutineContext().negativeRetirementContext()
        val task=try{scope.async(negative+DispositionOperation(this),start=CoroutineStart.LAZY){
            withContext(NonCancellable){
                capture {
                    check(rows[actual.ref]===selected.second)
                    rows[actual.ref]=selected.second.copy(phase=ManagedTreePhase.FROZEN,futureReadsFrozen=true,discardAcceptedAt=choice.acceptedAt)
                }
                checkNotNull(session).freezeForDisposition(catalog,actual.producer,actual.manifest).value()
                capture {val row=rows.getValue(actual.ref);check(row.phase==ManagedTreePhase.FROZEN);rows[actual.ref]=row.copy(phase=ManagedTreePhase.DISPOSING)}
                checkNotNull(session).disposeTree(catalog,actual.producer,actual.manifest,Any()){held->
                    synchronized(monitor){check(actual.disposition==null);actual.disposition=held}
                }.value()
                val held=checkNotNull(actual.disposition)
                held.closeAndJoin().value();actual.producer.verifyDisposition(held).value()
                val completed=java.time.Instant.now()
                capture {val row=rows.getValue(actual.ref);check(row.phase==ManagedTreePhase.DISPOSING);rows[actual.ref]=row.copy(phase=ManagedTreePhase.DISPOSED,discardCompletedAt=completed)}
                val row=rows.getValue(actual.ref)
                ManagedTreeDiscardReceipt(row.ref,row.manifestSha256,row.nodeCount,row.regularBytes,row.job,choice.acceptedAt,completed)
            }
        }}catch(primary:Throwable){synchronized(monitor){actual.taskAllocationUnknown=true};throw primary}
        synchronized(monitor){check(actual.dispositionTask==null);actual.dispositionTask=task};task.start()
        return try{withContext(NonCancellable){
            val receipt=task.await();task.join()
            val event=synchronized(monitor){check(!actual.retirementAttempted);actual.retirementAttempted=true
                ManagedTreeRetirement.issue(retirementIssuer,actual.public,checkNotNull(actual.disposition),receipt)}
            withContext(DispositionOperation(this@ManagedTreeController)){factory.treeRetired(event)}
            synchronized(monitor){actual.phase=ManagedTreePhase.DISPOSED;actual.retirementConfirmed=true;preparations.remove(actual.public)}
            receipt
        }}catch(primary:Throwable){
            synchronized(monitor){actual.phase=ManagedTreePhase.UNKNOWN;actual.failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original tree disposition or handoff remains retained; no replay")}
            throw primary
        }
    }
    suspend fun closeAndJoin():Outcome<Unit> {
        retirementRefusal()?.let{return Outcome.Failed(it)}
        val actual=synchronized(monitor){stopped=true;preparations.values.toList()}
        for(p in actual)synchronized(monitor){p.task}?.join()
        for(p in actual)synchronized(monitor){p.claimTask}?.join()
        for(p in actual)synchronized(monitor){p.dispositionTask}?.join()
        // No implicit disposal. A sealed source remains original Root/catalog custody
        // until an explicit reviewed native+durable disposition and handoff are added.
        return if(synchronized(monitor){preparations.isEmpty()})Outcome.Success(Unit)else Outcome.Failed(Failure(FailureCode.CONFLICT,"Original private tree preparations remain owned"))
    }
}
