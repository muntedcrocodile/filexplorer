package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

enum class ArchiveTreeScopeAllocation { NOT_ATTEMPTED, ALLOCATING, CAPTURED, UNKNOWN }
class ArchiveTreeScopeFact internal constructor(val allocation:ArchiveTreeScopeAllocation,val actualJobCaptured:Boolean?,
    val actualScopeCaptured:Boolean?,val actualJobUnsettled:Boolean?,val actualTaskCaptured:Boolean)
enum class ArchiveTreePhase { RESERVED, BUILDING, AWAITING_MANIFEST, AWAITING_ADMISSION, QUIESCING, ATTENTION, DISPOSED }
class ArchiveTreeCustodyFact internal constructor(val id:String,val phase:ArchiveTreePhase,val workerRunning:Boolean,
    val producerCaptured:Boolean,val capturedWriters:Int,val sealedFiles:Int,val reservedBytes:Long,val resourcesJoined:Boolean,
    val codecLoansCaptured:Int,val manifestCaptured:Boolean,val manifestSha256:String?) {
    override fun toString()="ArchiveTreeCustodyFact(phase=$phase, writers=$capturedWriters, sealedFiles=$sealedFiles)"
}
/** Metadata only: no paths, Native tokens, disposal, source or job capability. */
class ArchiveTreeCustodySnapshot internal constructor(val entry:ArchiveTreeCustodyFact?)

/** Original archive target intent, distinct from actual Native cache FSTAT. */
class ArchiveTreeTargetMetadata internal constructor(val nativeIndex:Int,val archiveLocation:Location.Archive?,
    val syntheticDirectory:Boolean,val archiveMetadata:EntryMetadata,val options:ExtractionOptions,
    knownSourceLosses:List<ExtractionMetadataLoss>) {
    val knownSourceLosses:List<ExtractionMetadataLoss> = java.util.Collections.unmodifiableList(ArrayList(knownSourceLosses))
}

/** ONE original Root namespace, separate from its four regular file namespaces.
 * No Path/factory substitution, existing tree adoption or foundation-stage reuse. */
class ArchivePrivateTrees private constructor(private val namespace:PrivateArchiveTreeNamespace,
    private val sharedCache:ArchivePrivateContents,
    private val producerCaptured:(ArchivePrivateTreeStage,PrivateArchiveTreeProducer)->Unit,
    private val manifestCaptured:(ArchivePrivateTreeStage,PrivateArchiveTreeProducer,PrivateArchiveTreeManifest,List<ArchiveTreeTargetMetadata>)->Unit) {
    private val lock=Any();private var original:ArchivePrivateTreeStage?=null;private var stopped=false
    private var failPublicationForTests=false
    internal fun publicationFaultForTests()=synchronized(lock){check(original==null&&!stopped);failPublicationForTests=true}
    internal fun usesOriginalPool(actual:ArchivePrivateContents)=sharedCache===actual
    companion object {
        fun open(namespace:PrivateArchiveTreeNamespace,sharedCache:ArchivePrivateContents,
            retain:(ArchivePrivateTrees)->Unit,
            onProducerCaptured:(ArchivePrivateTreeStage,PrivateArchiveTreeProducer)->Unit={_,_->},
            onManifestCaptured:(ArchivePrivateTreeStage,PrivateArchiveTreeProducer,PrivateArchiveTreeManifest,List<ArchiveTreeTargetMetadata>)->Unit={_,_,_,_->}):ArchivePrivateTrees =
            ArchivePrivateTrees(namespace,sharedCache,onProducerCaptured,onManifestCaptured).also(retain)
    }
    internal suspend fun produce(plan:NativeExtractionPlan,budget:Budget,origins:List<ArchiveSourceOrigin>,
        retain:(ArchivePrivateTreeStage)->Unit,decode:suspend ArchivePrivateTreeStage.Work.()->Unit):ArchivePrivateTreeStage {
        val actual=synchronized(lock){
            if(stopped)reject(ArchiveCode.CLOSED)
            if(original!=null)reject(ArchiveCode.LIMIT)
            ArchivePrivateTreeStage(namespace,plan,budget,origins,producerCaptured,manifestCaptured,::disposed).also{
                // Pure same-pool debit BEFORE actor exposure, task or Native begin.
                sharedCache.reserveTree(it,plan.regularBytes);original=it
            }
        }
        try{withContext(ArchiveProducerContext.issued()){retain(actual)}}catch(primary:Throwable){actual.retentionFailed(primary);throw primary}
        actual.produce(decode);return actual
    }
    fun inspect()=ArchiveTreeCustodySnapshot(synchronized(lock){original}?.fact())
    private fun disposed(actual:ArchivePrivateTreeStage)=synchronized(lock){
        check(original===actual)
        try{
            sharedCache.treeDisposed(actual)
            if(failPublicationForTests)throw java.io.IOException("Controlled tree quota publication failure")
            actual.metadataRetired()
            original=null
        }catch(primary:Throwable){
            stopped=true;original=actual
            sharedCache.retainFailedTreePublication(actual,actual.plan.regularBytes)
            actual.metadataPublicationFailed()
            throw primary
        }
    }
    private fun stop(cancelActual:Boolean){val actual=synchronized(lock){stopped=true;original};actual?.requestStop(cancelActual)}
    fun abort()=stop(true)
    suspend fun closeAndJoin():Outcome<Unit>{
        if(currentCoroutineContext().deniesArchiveRetirement()){
            stop(false);return failed("Owned operation cannot retire its original tree pool")
        }
        stop(true)
        val actual=synchronized(lock){original}?:return Outcome.Success(Unit)
        return when(val result=actual.quiesce()){
            is Outcome.Failed->result
            is Outcome.Success->Outcome.Failed(Failure(FailureCode.CONFLICT,"Original private tree awaits actual admission or disposition"))
        }
    }
    private fun failed(message:String)=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,message))
}

/** Actual process-owned stage, deliberately not PreparedArchiveOutput. Creation
 * facts and closed descriptors cannot stand in for final manifest/managed admission. */
class ArchivePrivateTreeStage internal constructor(private val namespace:PrivateArchiveTreeNamespace,
    internal val plan:NativeExtractionPlan,private val budget:Budget,origins:List<ArchiveSourceOrigin>,
    private val producerCaptured:(ArchivePrivateTreeStage,PrivateArchiveTreeProducer)->Unit,
    private val manifestCaptured:(ArchivePrivateTreeStage,PrivateArchiveTreeProducer,PrivateArchiveTreeManifest,List<ArchiveTreeTargetMetadata>)->Unit,
    private val disposed:(ArchivePrivateTreeStage)->Unit) {
    private val cleanupBudget=budget.forOperation(null) // SAME original counters/end; no caller Job, reset or refund.
    private val chargeOriginalWork:(Int)->Unit={units->cleanupBudget.check(units.toLong())}
    private val lock=Any();private val closure=Mutex()
    private var nativeWork:NativeTreeSourceWork?=null
    private var runCompletion:CompletableDeferred<Unit>?=null
    private var failCaptureForTests=false;private var preparing=false
    private val id=UUID.randomUUID().toString();private var phase=ArchiveTreePhase.RESERVED
    private var stopped=false;private var resourcesJoined=false
    private var producer:PrivateArchiveTreeProducer?=null;private var failure:Failure?=null
    private var manifest:PrivateArchiveTreeManifest?=null
    private var report:ArchiveNativeTreeReport?=null
    // Issued only on the original normal producer return AFTER actual source
    // resources and SAME worker join. Global resourcesJoined would freeze p and
    // must never be used for this source-only transfer.
    private class NormalSourceJoins(val actualWork:NativeTreeSourceWork)
    private var normalSourceJoins:NormalSourceJoins?=null
    private var originalPrimary:Throwable?=null // Retain exact failure separately from successful resource closure.
    private var captureUncertain=false
    private var failedResourcesUncertain=false
    private class SourceResourceJoins(val actualWork:NativeTreeSourceWork)
    private var failedSourceJoins:SourceResourceJoins?=null
    private var failedSourceToken:ArchiveFailedTreeSourceSettlement?=null
    private var failedTokenDeliveryUncertain=false
    private var sourceDetachAttempt:ArchivePreparedTreeSourceSettlement?=null
    private var sourceDetached:ArchivePreparedTreeSourceSettlement?=null
    private var sourceDetachFailure:Failure?=null
    private var dispositionFailure:Failure?=null
    private var verifiedDisposition:ManagedTreeDisposition?=null
    private var verifiedIncompleteDisposition:NativeIncompleteTreeDisposition?=null
    private var incompleteAttempted=false;private var incompleteStopRequested=false
    private var incompleteOpening:NativeIncompleteTreeOpening?=null
    private var incompleteProof:ArchiveIncompleteTreeProof?=null
    private var incompleteDeliveryUncertain=false
    private var codecLoansCaptured=0
    private val writers=ArrayList<Writer>();private val loans=ArrayList<Loan>()
    private val directories=HashMap<List<String>,PrivateArchiveTreeDirectory>()
    private val sealed=HashMap<List<String>,PrivateArchiveTreeFile>()
    private val remainingFiles=java.util.IdentityHashMap<ExtractionNode,Unit>().apply{plan.files.forEach{put(it,Unit)}}
    val sourceOrigins:List<ArchiveSourceOrigin> = java.util.Collections.unmodifiableList(ArrayList(origins))
    private class Writer(val actual:PrivateArchiveTreeWriter){var attempted=false;var closed=false}
    private class Loan(val actual:OwnedArchiveCodecs.Loan){var attempted=false;var closed=false}
    fun inspectScopeAllocation():ArchiveTreeScopeFact {
        val actual=synchronized(lock){nativeWork}?.snapshot()
        val allocation=actual?.allocation
        val captured=when(allocation){NativeTreeWorkAllocation.CAPTURED->true;NativeTreeWorkAllocation.UNKNOWN->null;else->false}
        return ArchiveTreeScopeFact(when(allocation){null,NativeTreeWorkAllocation.NOT_ATTEMPTED->ArchiveTreeScopeAllocation.NOT_ATTEMPTED
            NativeTreeWorkAllocation.ALLOCATING->ArchiveTreeScopeAllocation.ALLOCATING
            NativeTreeWorkAllocation.CAPTURED->ArchiveTreeScopeAllocation.CAPTURED;NativeTreeWorkAllocation.UNKNOWN->ArchiveTreeScopeAllocation.UNKNOWN},
            captured,captured,when(allocation){null,NativeTreeWorkAllocation.NOT_ATTEMPTED->false
                NativeTreeWorkAllocation.CAPTURED->if(synchronized(lock){runCompletion?.isCompleted==true})false else null
                else->null},actual?.taskCaptured?:false)
    }
    internal fun failSourceWorkCaptureForTests()=synchronized(lock){check(nativeWork==null);failCaptureForTests=true}
    private fun running()=synchronized(lock){preparing||runCompletion?.isCompleted==false}
    private suspend fun joinNativeWork():Outcome<Unit>{
        val original=synchronized(lock){nativeWork}?:return attention("Original Native source work is not captured")
        val joined=original.closeAndJoin()
        synchronized(lock){runCompletion}?.await() // SAME original run invocation, after Native task/scope finally.
        return joined
    }
    internal fun fact()=synchronized(lock){ArchiveTreeCustodyFact(id,phase,running(),producer!=null,writers.size,sealed.size,plan.regularBytes,resourcesJoined,codecLoansCaptured,manifest!=null,manifest?.sha256)}
    /** Pure retained preparation facts; phase/hash alone never supplies a report.
     * Callback failure/disposal does not erase the validated original target intent. */
    fun extractionReport():Outcome<ArchiveNativeTreeReport> = synchronized(lock){
        report?.let{Outcome.Success(it)}?:Outcome.Failed(Failure(FailureCode.CONFLICT,"Original native tree report is not validated"))
    }
    private fun captureConfirmedIncompleteProof():ArchiveIncompleteTreeProof? = synchronized(lock){
        incompleteProof?.let{return@synchronized it}
        val work=nativeWork?:return@synchronized null;val opening=incompleteOpening?:return@synchronized null
        val permit=opening.confirmedPermit()?:return@synchronized null
        ArchiveIncompleteTreeProof.issue(this,work,opening,permit).also{
            if(incompleteDeliveryUncertain)it.markDeliveryUncertain();incompleteProof=it
        }
    }
    fun retainedIncompleteProof():Outcome<ArchiveIncompleteTreeProof> =
        captureConfirmedIncompleteProof()?.let{Outcome.Success(it)}?:Outcome.Failed(Failure(FailureCode.CONFLICT,"Original incomplete proof is not confirmed"))
    fun verifiesIncompleteProof(actual:ArchiveIncompleteTreeProof):Outcome<Unit> {
        val original=captureConfirmedIncompleteProof()
        return if(original===actual&&actual.belongsTo(this)&&actual.opening.verifies(actual.permit))Outcome.Success(Unit)
            else Outcome.Failed(Failure(FailureCode.CONFLICT,"Foreign or unconfirmed original incomplete proof"))
    }
    fun inspectIncompleteProof():ArchiveIncompleteProofFact=synchronized(lock){
        ArchiveIncompleteProofFact(incompleteAttempted,incompleteOpening?.snapshot(),incompleteProof!=null,incompleteDeliveryUncertain)
    }
    suspend fun prepareIncompleteDispositionProof(sourceSettlement:ArchiveFailedTreeSourceSettlement,
        retainOpening:(NativeIncompleteTreeOpening)->Unit,retainProof:(ArchiveIncompleteTreeProof)->Unit):Outcome<ArchiveIncompleteTreeProof>{
        retirementRefusal()?.let{return it}
        currentCoroutineContext().ensureActive()
        val negative=verifiesFailedSourceSettlement(sourceSettlement);if(negative is Outcome.Failed)return negative // Negative consistency ONLY.
        return closure.withLock{
            val work=synchronized(lock){
                if(incompleteAttempted)return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Original incomplete proof attempt is retained; no replay"))
                incompleteAttempted=true
                nativeWork?:return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Original Native source work unavailable"))
            }
            var openingRetentionFailure:Throwable?=null
            try{
                val result=work.freezeIncompleteForDisposition{actual->
                    synchronized(lock){check(incompleteOpening==null);incompleteOpening=actual}
                    try{withArchiveProducerOnThread{retainOpening(actual)}}catch(primary:Throwable){openingRetentionFailure=primary;throw primary}
                }
                captureConfirmedIncompleteProof() // Actual Native task/scope/metadata ACK, captured BEFORE wrapper delivery.
                openingRetentionFailure?.let{throw it}
                if(result is Outcome.Failed)return@withLock result
                val actual=checkNotNull(captureConfirmedIncompleteProof())
                check(actual.permit===(result as Outcome.Success).value)
                currentCoroutineContext().ensureActive()
                synchronized(lock){if(incompleteStopRequested)reject(ArchiveCode.CLOSED)}
                withArchiveProducerOnThread{retainProof(actual)}
                currentCoroutineContext().ensureActive();Outcome.Success(actual)
            }catch(primary:Throwable){
                synchronized(lock){incompleteDeliveryUncertain=true;incompleteProof?.markDeliveryUncertain()}
                captureConfirmedIncompleteProof() // Retain known original result even after lost/cancelled return.
                throw primary
            }
        }
    }
    internal fun retentionFailed(primary:Throwable){synchronized(lock){if(originalPrimary==null)originalPrimary=primary;captureUncertain=true}}
    fun inspectFailedSource():ArchiveFailedTreeSourceFact = synchronized(lock){
        val primary=originalPrimary
        ArchiveFailedTreeSourceFact(when(primary){null->null;is CancellationException->ArchiveTreePrimaryFailureKind.CANCELLED
            is ArchiveException->ArchiveTreePrimaryFailureKind.ARCHIVE;else->ArchiveTreePrimaryFailureKind.OTHER},
            (primary as? ArchiveException)?.code,
            when{failedResourcesUncertain->ArchiveFailedSourceResources.UNCERTAIN;failedSourceJoins!=null->ArchiveFailedSourceResources.CONFIRMED
                else->ArchiveFailedSourceResources.UNSETTLED},running(),captureUncertain||failedTokenDeliveryUncertain,failedSourceToken!=null)
    }
    fun failedSourceSettlement():Outcome<ArchiveFailedTreeSourceSettlement> = synchronized(lock){
        if(!captureUncertain&&!failedResourcesUncertain&&!failedTokenDeliveryUncertain)failedSourceToken?.let{return@synchronized Outcome.Success(it)}
        Outcome.Failed(Failure(FailureCode.CONFLICT,"Original failed-source settlement is unavailable"))
    }
    fun verifiesFailedSourceSettlement(actual:ArchiveFailedTreeSourceSettlement):Outcome<Unit> = synchronized(lock){
        if(failedSourceToken===actual&&actual.belongsTo(this)&&!captureUncertain&&!failedResourcesUncertain&&!failedTokenDeliveryUncertain)Outcome.Success(Unit)
        else Outcome.Failed(Failure(FailureCode.CONFLICT,"Foreign or uncertain failed-source settlement"))
    }
    suspend fun settleFailedSource(retainActualSettlement:(ArchiveFailedTreeSourceSettlement)->Unit):Outcome<ArchiveFailedTreeSourceSettlement>{
        retirementRefusal()?.let{return it} // BEFORE NC/own join/cancellation.
        synchronized(lock){
            if(originalPrimary==null||normalSourceJoins!=null||captureUncertain||failedTokenDeliveryUncertain)
                return Outcome.Failed(Failure(FailureCode.CONFLICT,"Original failed-source acquisition is not eligible for resource settlement"))
        }
        currentCoroutineContext().ensureActive()
        val joined=quiesce();if(joined is Outcome.Failed)return joined
        return closure.withLock{
            val token=synchronized(lock){
                if(failedSourceJoins?.actualWork!==nativeWork||failedResourcesUncertain||captureUncertain||failedTokenDeliveryUncertain)
                    return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Original failed-source joins remain unconfirmed"))
                failedSourceToken?:ArchiveFailedTreeSourceSettlement.issued(this)
            }
            try{
                withContext(ArchiveProducerContext.issued()){retainActualSettlement(token)}
                currentCoroutineContext().ensureActive()
                synchronized(lock){failedSourceToken=token}
                Outcome.Success(token)
            }catch(primary:Throwable){synchronized(lock){failedTokenDeliveryUncertain=true};throw primary}
        }
    }
    internal fun reserveSourceDetach(parent:ArchiveSession):Outcome<ArchivePreparedTreeSourceSettlement> = synchronized(lock){
        sourceDetachFailure?.let{return@synchronized Outcome.Failed(it)}
        val proof=normalSourceJoins
        if(proof==null||proof.actualWork!==nativeWork||stopped||failure!=null||dispositionFailure!=null||sourceDetachAttempt!=null)
            return@synchronized Outcome.Failed(Failure(FailureCode.CONFLICT,"Original normal tree source joins are unavailable"))
        ArchivePreparedTreeSourceSettlement.issued(parent,this).let{sourceDetachAttempt=it;Outcome.Success(it)}
    }
    internal fun commitSourceDetach(parent:ArchiveSession,actual:ArchivePreparedTreeSourceSettlement):Outcome<Unit> = synchronized(lock){
        if(sourceDetachFailure!=null||sourceDetachAttempt!==actual||!actual.belongsTo(parent,this)||normalSourceJoins==null||stopped||failure!=null)
            Outcome.Failed(Failure(FailureCode.CONFLICT,"Original tree source settlement cannot be confirmed"))
        else{sourceDetached=actual;Outcome.Success(Unit)}
    }
    internal fun sourceDetachFailed(){synchronized(lock){
        sourceDetachFailure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original tree source index delivery remains held")
    }}
    internal fun verifySourceDetached(parent:ArchiveSession,actual:ArchivePreparedTreeSourceSettlement):Outcome<Unit> = synchronized(lock){
        if(sourceDetachFailure==null&&sourceDetached===actual&&actual.belongsTo(parent,this))Outcome.Success(Unit)
        else Outcome.Failed(Failure(FailureCode.CONFLICT,"Foreign or unconfirmed tree source settlement"))
    }
    internal fun positivelyDisposed()=synchronized(lock){phase==ArchiveTreePhase.DISPOSED}
    internal fun metadataRetired()=synchronized(lock){check((verifiedDisposition!=null||verifiedIncompleteDisposition!=null)&&resourcesJoined);phase=ArchiveTreePhase.DISPOSED}
    internal fun metadataPublicationFailed()=synchronized(lock){
        dispositionFailure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original tree disposition publication remains held")
        phase=ArchiveTreePhase.ATTENTION
    }
    private fun attention(message:String):Outcome.Failed=synchronized(lock){
        if(failure==null)failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,message)
        phase=ArchiveTreePhase.ATTENTION;Outcome.Failed(failure!!)
    }
    internal inner class Work internal constructor(internal val operation:Budget) {
        fun check(){operation.check();synchronized(lock){check(!stopped)}}
        suspend fun <T> io(action:(PrivateArchiveTreeProducer)->T):T=sourceWork().io(action)
        fun sourceWork():NativeTreeSourceWork=checkNotNull(synchronized(lock){nativeWork})
        fun retainCodec(actual:OwnedArchiveCodecs.Loan){
            val stop=synchronized(lock){check(loans.size<plan.files.size+1);loans+=Loan(actual);codecLoansCaptured++;stopped}
            if(stop)actual.abort()
        }
        fun sink(node:ExtractionNode):NativeDecodedSink {
            check();synchronized(lock){check(remainingFiles.remove(node)!=null)}
            val original=checkNotNull(synchronized(lock){producer})
            val parent=synchronized(lock){checkNotNull(directories[node.parts.dropLast(1)])}
            val writer=original.file(parent,node.parts.last(),checkNotNull(node.member).size){actual->
                synchronized(lock){writers+=Writer(actual)} // BEFORE Native FD acquisition.
            }
            return object:NativeDecodedSink {
                private var verified=false
                override fun write(bytes:ByteArray,offset:Int,length:Int){
                    check(!verified);var done=0
                    while(done<length){
                        check();val wanted=minOf(32768,length-done);operation.check(wanted.toLong())
                        val n=writer.write(bytes,offset+done,wanted);check(n in 1..wanted);done+=n
                    }
                }
                override fun verified(decoded:NativeDecodedMember,sourceCheckpoint:()->Unit){
                    check();check(!verified)
                    if(decoded.sizeBytes!=node.member.size)reject(ArchiveCode.SOURCE_FAILED)
                    val observed=writer.sealAndClose{sourceCheckpoint();operation.check(it.toLong())}
                    // Genuine SAME Native sealAndClose return includes actual lease
                    // close ACK. Record it even if later source/hash checks fail.
                    synchronized(lock){val held=writers.single{it.actual===writer};check(!held.attempted);held.attempted=true;held.closed=true}
                    if(observed.sizeBytes!=decoded.sizeBytes||observed.sha256!=decoded.sha256)reject(ArchiveCode.SOURCE_FAILED)
                    synchronized(lock){sealed[node.parts]=observed};verified=true
                }
            }
        }
    }
    internal suspend fun produce(decode:suspend Work.()->Unit){
        try{
            currentCoroutineContext().ensureActive()
            val operation=budget.forOperation(currentCoroutineContext()[Job]);operation.check()
            val bounds=PrivateArchiveTreeBounds(maxOf(1,plan.memberCount),maxOf(1,plan.depthIncludingRoot-1),
                plan.componentNameBytes,plan.regularBytes,operation.deadlineNanos)
            synchronized(lock){preparing=true}
            val actual=try{withContext(Dispatchers.IO+ArchiveProducerContext.issued()){
                namespace.prepareSourceWork(plan.rootName,bounds,chargeOriginalWork,{p->synchronized(lock){producer=p;phase=ArchiveTreePhase.BUILDING}},{work->
                    synchronized(lock){check(nativeWork==null);nativeWork=work}
                    try{
                        if(synchronized(lock){failCaptureForTests})throw java.io.IOException("Controlled Native source-work capture failure")
                        producerCaptured(this@ArchivePrivateTreeStage,checkNotNull(synchronized(lock){producer}))
                        operation.check();synchronized(lock){check(!stopped)}
                    }catch(primary:Throwable){synchronized(lock){captureUncertain=true};throw primary}
                })
            }
            }finally{synchronized(lock){preparing=false}}
            val completion=CompletableDeferred<Unit>() // Native owner captured BEFORE this completion gate allocation too.
            synchronized(lock){runCompletion=completion}
            try{withContext(ArchiveProducerContext.issued()){actual.run{p->
                val work=Work(budget.forOperation(currentCoroutineContext()[Job]))
                actual.io{
                    synchronized(lock){directories[emptyList()]=p.root}
                    for(node in plan.directories){
                        work.check();val parent=synchronized(lock){checkNotNull(directories[node.parts.dropLast(1)])}
                        p.directory(parent,node.parts.last()){d->synchronized(lock){directories[node.parts]=d}}
                    }
                }
                work.check();work.decode();work.check()
                for(loan in synchronized(lock){loans.toList()}){closeLoan(loan).required();synchronized(lock){loans.remove(loan)}}
                for(writer in synchronized(lock){writers.toList()})closeWriter(writer).required()
                synchronized(lock){check(sealed.size==plan.files.size);phase=ArchiveTreePhase.AWAITING_MANIFEST}
                val finalized=actual.io{it.sealManifest{work.operation.check(it.toLong())}.required()}
                synchronized(lock){manifest=finalized}
                val target=targetMetadata(finalized,work.operation)
                val validated=ArchiveNativeTreeReport(plan.rootName,plan.options,plan.regularBytes,target,plan.skipped,plan.knownMetadataLosses,sourceOrigins)
                synchronized(lock){check(report==null);report=validated}
                try{manifestCaptured(this@ArchivePrivateTreeStage,p,finalized,target)}catch(primary:Throwable){synchronized(lock){captureUncertain=true};throw primary}
                work.check();synchronized(lock){phase=ArchiveTreePhase.AWAITING_ADMISSION}
            }}}finally{completion.complete(Unit)}
            actual.closeAndJoin().required() // Native typed source/descendant ACK, NOT snapshot/count evidence.
            currentCoroutineContext().ensureActive()
            synchronized(lock){
                check(!stopped&&failure==null&&report!=null&&manifest!=null)
                check(loans.isEmpty()&&writers.all{it.attempted&&it.closed})
                check(normalSourceJoins==null);normalSourceJoins=NormalSourceJoins(actual)
            }
        }catch(primary:Throwable){
            synchronized(lock){if(originalPrimary==null)originalPrimary=primary}
            requestStop(true);attention("Original tree creation requires attention")
            withContext(NonCancellable+Dispatchers.IO){
                try{if(quiesce() is Outcome.Failed)primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
                catch(_:Throwable){attention("Original tree cleanup remains unconfirmed");primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
            }
            throw primary
        }
    }
    private fun targetMetadata(actual:PrivateArchiveTreeManifest,operation:Budget):List<ArchiveTreeTargetMetadata>{
        val expected=(plan.directories+plan.files).associateBy{it.parts}
        val losses=plan.knownMetadataLosses.groupBy{it.location}
        val observed=HashMap<Int,List<String>>();val found=HashSet<List<String>>();val target=ArrayList<ArchiveTreeTargetMetadata>()
        var roots=0;var bytes=0L
        for(entry in actual.entries){
            operation.check();if(target.size>=plan.memberCount+1)reject(ArchiveCode.SOURCE_FAILED)
            val parts=if(entry.parentIndex<0){
                if(++roots!=1||!entry.directory||entry.rawName!=plan.rootName)reject(ArchiveCode.SOURCE_FAILED)
                emptyList()
            }else (observed[entry.parentIndex]?:reject(ArchiveCode.SOURCE_FAILED))+entry.rawName
            if(observed.put(entry.index,parts)!=null||!found.add(parts))reject(ArchiveCode.SOURCE_FAILED)
            val node=if(parts.isEmpty())null else expected[parts]?:reject(ArchiveCode.SOURCE_FAILED)
            if(node!=null&&node.directory!=entry.directory)reject(ArchiveCode.SOURCE_FAILED)
            if(!entry.directory){
                val file=synchronized(lock){sealed[parts]}?:reject(ArchiveCode.SOURCE_FAILED)
                if(entry.sha256!=file.sha256||entry.nativeStat[6]!=file.sizeBytes)reject(ArchiveCode.SOURCE_FAILED)
                bytes=Math.addExact(bytes,file.sizeBytes)
            }
            target+=ArchiveTreeTargetMetadata(entry.index,node?.location,node?.member==null,node?.member?.metadata?:EntryMetadata(),plan.options.copy(),
                losses[node?.location].orEmpty())
        }
        if(roots!=1||target.size!=plan.memberCount+1||bytes!=plan.regularBytes)reject(ArchiveCode.SOURCE_FAILED)
        return java.util.Collections.unmodifiableList(target)
    }
    internal fun requestStop(cancelActual:Boolean){
        val held=synchronized(lock){stopped=true;if(cancelActual&&incompleteAttempted)incompleteStopRequested=true;nativeWork to loans.map{it.actual}}
        for(loan in held.second)try{loan.abort()}catch(_:Throwable){synchronized(lock){failedResourcesUncertain=true};attention("Actual tree codec stop remains unconfirmed")}
        // Every independent signal still runs after another failed; never close a
        // Native FD under active work or replace the original cancellation cause.
        if(cancelActual)try{held.first?.abort();synchronized(lock){incompleteOpening}?.abort()}catch(_:Throwable){synchronized(lock){failedResourcesUncertain=true};attention("Actual tree worker stop remains unconfirmed")}
    }
    fun abort()=requestStop(true)
    private suspend fun closeWriter(held:Writer):Outcome<Unit>{
        synchronized(lock){if(held.attempted)return if(held.closed)Outcome.Success(Unit)else attention("Actual tree writer close remains uncertain");held.attempted=true}
        val result=try{held.actual.closeAndJoin()}catch(_:Throwable){attention("Actual tree writer close failed")}
        if(result is Outcome.Success)synchronized(lock){held.closed=true}
        return result
    }
    private suspend fun closeLoan(held:Loan):Outcome<Unit>{
        synchronized(lock){if(held.attempted)return if(held.closed)Outcome.Success(Unit)else attention("Actual tree codec close remains uncertain");held.attempted=true}
        val result=try{held.actual.closeAndJoin()}catch(_:Throwable){attention("Actual tree codec close failed")}
        if(result is Outcome.Success)synchronized(lock){held.closed=true}
        return result
    }
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun retirementRefusal():Outcome.Failed?{
        if(currentCoroutineContext().deniesArchiveRetirement())return denyRetirement("Owned operation cannot retire its tree dependency")
        return null
    }
    private fun denyRetirement(message:String):Outcome.Failed{
        requestStop(false)
        return if(positivelyDisposed())Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,message))else attention(message)
    }
    internal suspend fun quiesce():Outcome<Unit>{
        retirementRefusal()?.let{return it}
        if(positivelyDisposed())return Outcome.Success(Unit)
        requestStop(true)
        val actual=synchronized(lock){nativeWork}
        return withContext(NonCancellable+Dispatchers.IO){closure.withLock{
            if(synchronized(lock){resourcesJoined})return@withLock if(synchronized(lock){failedResourcesUncertain})
                attention("Actual tree source resources remain uncertain")else synchronized(lock){incompleteOpening}?.closeAndJoin()?:Outcome.Success(Unit)
            val actualJoined=joinNativeWork()
            if(actualJoined is Outcome.Failed){synchronized(lock){failedResourcesUncertain=true};return@withLock actualJoined}
            var problem:Failure?=null
            for(loan in synchronized(lock){loans.toList()})when(val result=closeLoan(loan)){is Outcome.Failed->if(problem==null)problem=result.failure;is Outcome.Success->Unit}
            for(writer in synchronized(lock){writers.toList()})when(val result=closeWriter(writer)){is Outcome.Failed->if(problem==null)problem=result.failure;is Outcome.Success->Unit}
            if(synchronized(lock){producer}==null){synchronized(lock){failedResourcesUncertain=true};return@withLock attention("Original tree opening remains unconfirmed")}
            // Native SourceWork has typed task/writer/seek/metadata ACKs. Do not
            // generic-freeze p here: it would destroy known INCOMPLETE_STOPPED and
            // could stop a separate actual catalog consumer. Catalog owns its freeze.
            if(problem!=null){synchronized(lock){failedResourcesUncertain=true};return@withLock attention("Actual tree resources remain unconfirmed")}
            synchronized(lock){
                resourcesJoined=true
                if(!failedResourcesUncertain&&actual!=null&&failedSourceJoins==null)
                    failedSourceJoins=SourceResourceJoins(actual) // Actual source closes+original task AND scope joined above.
                if(phase!=ArchiveTreePhase.ATTENTION)phase=ArchiveTreePhase.QUIESCING
            }
            Outcome.Success(Unit) // Resource retirement only; no manifest/disposal/output success.
        }}
    }
    /** Physical owner/index/quota retirement ONLY. Root must invoke from the
     * original engine-issued ManagedTreeRetirement callback AFTER durable
     * DISPOSED. This method verifies actual Native ACK; it cannot verify a journal
     * commit and grants no job, retry, cleanup or catalog authority. */
    suspend fun acknowledgeDisposition(actual:ManagedTreeDisposition):Outcome<Unit>{
        retirementRefusal()?.let{return it}
        val original=synchronized(lock){producer}
            ?:return Outcome.Failed(Failure(FailureCode.CONFLICT,"Original tree producer is not captured"))
        if(synchronized(lock){manifest==null})return Outcome.Failed(Failure(FailureCode.CONFLICT,"Original tree manifest is not captured"))
        val initial=original.verifyDisposition(actual)
        if(initial is Outcome.Failed)return initial // Foreign/pending actor must not poison a healthy original tree.
        return withContext(NonCancellable){withContext(Dispatchers.IO){closure.withLock{
            synchronized(lock){dispositionFailure}?.let{return@withLock Outcome.Failed(it)}
            if(positivelyDisposed())return@withLock Outcome.Success(Unit)
            try{
                requestStop(true)
                joinNativeWork().required()
                for(loan in synchronized(lock){loans.toList()})closeLoan(loan).required()
                for(writer in synchronized(lock){writers.toList()})closeWriter(writer).required()
                original.verifyDisposition(actual).required() // SAME actual producer/manifest, full Native ACK.
                synchronized(lock){resourcesJoined=true;verifiedDisposition=actual}
                disposed(this@ArchivePrivateTreeStage) // Only actual index and shared negative cache quota.
                Outcome.Success(Unit)
            }catch(_:Throwable){
                val failed=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original tree disposition publication remains held")
                synchronized(lock){dispositionFailure=failed}
                attention("Original tree disposition publication remains held")
            }
        }}}
    }
    /** Physical original owner/index/quota only. Root MUST call solely from the
     * original Engine-issued post-durable INCOMPLETE_DISPOSED retirement event,
     * after verifying SAME event/admission. A bare Native actor proves no commit. */
    suspend fun acknowledgeIncompleteDisposition(actual:NativeIncompleteTreeDisposition):Outcome<Unit>{
        retirementRefusal()?.let{return it}
        val proof=synchronized(lock){incompleteProof?.takeIf{it.belongsTo(this)&&it.work===nativeWork&&manifest==null}}
            ?:return Outcome.Failed(Failure(FailureCode.CONFLICT,"Original incomplete proof is not retained"))
        val initial=proof.work.verifyIncompleteDisposition(actual)
        if(initial is Outcome.Failed)return initial // Known foreign/pending actor must not poison original custody.
        return withContext(NonCancellable){withContext(Dispatchers.IO){closure.withLock{
            synchronized(lock){dispositionFailure}?.let{return@withLock Outcome.Failed(it)}
            if(positivelyDisposed())return@withLock if(synchronized(lock){verifiedIncompleteDisposition===actual})Outcome.Success(Unit)
                else Outcome.Failed(Failure(FailureCode.CONFLICT,"Foreign original incomplete disposition"))
            try{
                requestStop(true)
                joinNativeWork().required()
                for(loan in synchronized(lock){loans.toList()})closeLoan(loan).required()
                for(writer in synchronized(lock){writers.toList()})closeWriter(writer).required()
                proof.work.verifyIncompleteDisposition(actual).required()
                synchronized(lock){resourcesJoined=true;verifiedIncompleteDisposition=actual}
                disposed(this@ArchivePrivateTreeStage)
                Outcome.Success(Unit)
            }catch(_:Throwable){
                val failed=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original incomplete disposition publication remains held")
                synchronized(lock){dispositionFailure=failed}
                attention("Original incomplete disposition publication remains held")
            }
        }}}
    }
    private fun <T> Outcome<T>.required():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ContentCloseException(failure)}
    override fun toString()="ArchivePrivateTreeStage([original actual owners])"
}
