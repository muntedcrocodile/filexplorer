package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ManagedInputFailure(val failure: Failure) : IOException(failure.message)

private class ManagedPreparationContext(val owner: ManagedInputController) :
    ThreadContextElement<ManagedPreparationContext?>, AbstractCoroutineContextElement(Key), NegativeRetirementContext {
    companion object Key : CoroutineContext.Key<ManagedPreparationContext> {
        private val active = ThreadLocal<ManagedPreparationContext?>()
        fun onThread() = active.get()
    }
    override fun updateThreadContext(context: CoroutineContext) = active.get().also { active.set(this) }
    override fun restoreThreadContext(context: CoroutineContext, oldState: ManagedPreparationContext?) { active.set(oldState) }
}

/** Original engine's private live catalog. A durable row/ref never reconstructs one of
 * these preparations, producer tickets, claim tickets or native session memberships. */
internal class ManagedInputController(private val factory: ManagedInputFactory,
    private val journal: JobJournal, private val rows: MutableMap<ManagedInputRef, ManagedInputRecord>,
    private val disposedHistory: MutableList<ManagedDisposedHistory>,
    private val scope: CoroutineScope, private val retirementIssuer:Any, private val change: suspend (() -> Unit) -> Unit,
    private val capture: suspend (() -> Unit) -> Unit, private val job: (JobId) -> WorkJob?) {
    private val monitor = Any()
    private val preparations = IdentityHashMap<Preparation, Unit>()
    private var session: ManagedContentCatalogSession? = null
    private var stopped = false
    private val discardReviews = IdentityHashMap<DiscardReview, Unit>()

    fun open() {
        factory.requireJournal(journal)
        check(session == null)
        factory.open(this) { actual -> session = actual }
    }
    internal fun openTrees(retain:(ManagedTreeCatalogSession)->Unit):ManagedTreeCatalogSession =
        factory.openTrees(checkNotNull(session),this,retain)
    internal fun originalCatalogOwner():Any=this
    fun inspection(): List<ManagedInputStatus> = synchronized(monitor) { preparations.keys.map { it.snapshot() } }
    suspend fun retirementRefusal(): Failure? {
        val original = currentCoroutineContext()[ManagedPreparationContext] ?: ManagedPreparationContext.onThread()
        val disposition = currentCoroutineContext()[DispositionContext] ?: DispositionContext.onThread()
        return if (original?.owner === this || disposition?.owner === this) failed("Managed preparation cannot retire its own catalog/task") else null
    }
    private fun failed(message: String) = Failure(FailureCode.IO, message)
    private class DispositionContext(val owner: ManagedInputController) :
        ThreadContextElement<DispositionContext?>, AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<DispositionContext> {
            private val active = ThreadLocal<DispositionContext?>()
            fun onThread() = active.get()
            fun <T> during(owner:ManagedInputController,action:()->T):T {
                val previous=active.get();active.set(DispositionContext(owner))
                try{return action()}finally{active.set(previous)}
            }
        }
        override fun updateThreadContext(context: CoroutineContext) = active.get().also { active.set(this) }
        override fun restoreThreadContext(context: CoroutineContext, oldState: DispositionContext?) { active.set(oldState) }
    }
    private inner class DiscardReview(val input: Preparation, val original: ManagedInputRecord,
        override val facts: ManagedInputDiscardFacts) : ManagedInputDiscardReview {
        var used = false
        var state = ManagedInputDiscardSnapshot(ManagedDiscardPhase.REVIEWED,null,null)
        override fun snapshot() = synchronized(monitor) { state }
    }
    /** Caller holds the original engine mutex; no IO, freeze or resource allocation.
     * Admission stop does not revoke SAME-issuer recovery while custodyPort keeps
     * the original journal live and serializes these calls with final closure. */
    fun reviewDiscard(admission: ManagedInputAdmission): ManagedInputDiscardReview = synchronized(monitor) {
        val input = admission as? ManagedInputController.Preparation
            ?: throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Foreign managed discard admission"))
        if (!preparations.containsKey(input) || input.selecting || input.taskAllocationUnknown ||
            input.dispositionReserved || input.dispositionTask != null || input.failure != null)
            throw ManagedInputFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original managed input is busy or uncertain"))
        val row = rows[input.ref] ?: throw ManagedInputFailure(failed("Original managed catalog row is unavailable"))
        val seal = input.seal
        require(row.source==seal.source&&row.sha256==seal.sha256&&row.sizeBytes==seal.sizeBytes)
        val kind: ManagedDiscardEligibility
        val durability: ManagedDiscardDestinationDurability?
        if (row.phase==ManagedInputPhase.SEALED && row.jobId==null && row.reads.isEmpty() && !row.futureReadsFrozen &&
            input.phase==ManagedPreparationPhase.SEALED && input.consumer==null && input.claimTask==null) {
            kind=ManagedDiscardEligibility.NEVER_ADMITTED;durability=null
        } else {
            val originalJob=row.jobId?.let(job)
                ?: throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED,"No verified settled original job"))
            val item=originalJob.items.singleOrNull()
            val verification=item?.snapshot?.checkpoint?.verification
            if (row.phase!=ManagedInputPhase.SETTLED || !row.futureReadsFrozen || !row.jobScopeJoined || row.reads.isEmpty() ||
                row.reads.any { it.phase!=ManagedReadPhase.CLOSE_CONFIRMED || it.observedBytes!=seal.sizeBytes || !it.eofObserved } ||
                originalJob.state!=JobState.COMPLETED || item?.snapshot?.state!=ItemState.COMPLETED ||
                item.snapshot.checkpoint?.phase!=TransferPhase.FINISHED || verification?.digest!=Digest(ChecksumAlgorithm.SHA256,seal.sha256) ||
                verification.readBackBytes!=seal.sizeBytes)
                throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED,"Original input lacks verified completed and actually joined consumers"))
            kind=ManagedDiscardEligibility.VERIFIED_COMPLETED_JOB
            durability=if(item.snapshot.observedPathResult!=null)ManagedDiscardDestinationDurability.NOT_CONFIRMED else ManagedDiscardDestinationDurability.valueOf(item.durability.name)
        }
        if(disposedHistory.size>=4096)throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED,"Managed disposition history capacity reached; no native effects"))
        if(discardReviews.size>=16)throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED,"Managed discard review capacity reached"))
        DiscardReview(input,row,ManagedInputDiscardFacts(row.ref,kind,seal.sha256,seal.sizeBytes,row.jobId,durability)).also { discardReviews[it]=Unit }
    }
    /** Pure actual-reference retirement. An in-progress/unknown disposition review is
     * retained with its original preparation/task; no successful no-op upgrades it. */
    fun closeDiscardReview(review:ManagedInputDiscardReview):Boolean = synchronized(monitor){
        val actual=review as? ManagedInputController.DiscardReview ?: return@synchronized false
        if(!discardReviews.containsKey(actual)||actual.used)return@synchronized false
        discardReviews.remove(actual);true
    }
    suspend fun discard(review: ManagedInputDiscardReview, choice: ManagedInputDiscardChoice): ManagedInputDiscardReceipt {
        if(!choice.acceptLossOfRecoveryCopy)throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Explicit private recovery-copy loss confirmation required"))
        val actual=synchronized(monitor) {
            val original=review as? ManagedInputController.DiscardReview
                ?: throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Foreign managed discard review"))
            if(!discardReviews.containsKey(original)||original.used||!preparations.containsKey(original.input)||
                original.input.selecting||original.input.dispositionReserved||original.input.dispositionTask!=null||rows[original.input.ref]!=original.original)
                throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original managed discard review changed or was attempted"))
            original.used=true
            original.input.dispositionReserved=true // Same actual reservation before lazy task allocation.
            original.input.phase=ManagedPreparationPhase.FROZEN // Deny actual admission BEFORE any dispatch/IO.
            original.state=ManagedInputDiscardSnapshot(ManagedDiscardPhase.FREEZING,null,null)
            original
        }
        val input=actual.input
        val negative=currentCoroutineContext().negativeRetirementContext()
        val task=try { scope.async(negative+DispositionContext(this),start=CoroutineStart.LAZY) {
            try {
                currentCoroutineContext().ensureActive()
                withContext(NonCancellable) {
                capture {
                    check(rows[input.ref]==actual.original)
                    rows[input.ref]=actual.original.copy(phase=ManagedInputPhase.FROZEN,futureReadsFrozen=true,discardAcceptedAt=choice.acceptedAt)
                } // DURABLE future-admission freeze BEFORE native producer/consumer close.
                when(val closed=checkNotNull(input.producer).freezeAndJoin()) {
                    is Outcome.Failed->throw ManagedInputFailure(closed.failure)
                    is Outcome.Success->Unit
                }
                capture {
                    val row=rows.getValue(input.ref)
                    check(row.phase==ManagedInputPhase.FROZEN&&row.futureReadsFrozen)
                    rows[input.ref]=row.copy(phase=ManagedInputPhase.DISPOSING)
                } // DURABLE DISPOSING BEFORE any unlink. No automatic replay.
                synchronized(monitor){actual.state=actual.state.copy(phase=ManagedDiscardPhase.DISPOSING)}
                withContext(NonCancellable) {
                    when(val disposed=checkNotNull(session).disposeInput(this@ManagedInputController,checkNotNull(input.producer),Any()){held->
                        synchronized(monitor){check(input.disposition==null);input.disposition=held}
                    }) {
                        is Outcome.Failed->throw ManagedInputFailure(disposed.failure)
                        is Outcome.Success->Unit
                    }
                    val held=checkNotNull(input.disposition)
                    val settled=held.closeAndJoin()
                    if(settled !is Outcome.Success || held.snapshot().state!=PrivateDispositionState.DISPOSED)
                        throw ManagedInputFailure(failed("Same actual managed disposition did not acknowledge closure"))
                    val completedAt=java.time.Instant.now()
                    capture {
                        val row=rows.getValue(input.ref);check(row.phase==ManagedInputPhase.DISPOSING)
                        rows[input.ref]=row.copy(phase=ManagedInputPhase.DISPOSED,discardCompletedAt=completedAt)
                    } // Actual native ACK -> DURABLE DISPOSED, never missing/no-op inference.
                    ManagedInputDiscardReceipt(input.ref,actual.facts.sha256,actual.facts.sizeBytes,choice.acceptedAt,
                        completedAt,actual.facts.actualJob).also { receipt -> synchronized(monitor){
                        input.discardReceipt=receipt;actual.state=ManagedInputDiscardSnapshot(ManagedDiscardPhase.DISPOSED,receipt,null)
                    } }
                }
                }
            } catch(primary:Throwable) {
                if(synchronized(monitor){input.discardReceipt!=null})throw primary // Lost return cannot erase a durable actual ACK.
                synchronized(monitor){input.phase=ManagedPreparationPhase.UNKNOWN;input.failure=failed("Original managed disposition retained; no retry")
                    input.dispositionPublicationFailed=true
                    actual.state=ManagedInputDiscardSnapshot(ManagedDiscardPhase.UNKNOWN,null,input.failure)}
                withContext(NonCancellable){try{capture{rows[input.ref]?.let{rows[input.ref]=it.copy(phase=ManagedInputPhase.UNKNOWN)}}}catch(_:Throwable){}}
                throw primary
            }
        } } catch(primary:Throwable) {
            synchronized(monitor){input.taskAllocationUnknown=true;input.phase=ManagedPreparationPhase.UNKNOWN;input.failure=failed("Managed disposition task allocation unconfirmed")}
            throw primary
        }
        synchronized(monitor){check(input.dispositionTask==null);input.dispositionTask=task}
        task.start()
        return withContext(NonCancellable){
            val receipt=try{task.await()}catch(cancel:CancellationException){
                synchronized(monitor){input.discardReceipt} ?: throw cancel
            }
            check(task.isCompleted)
            val event=synchronized(monitor){
                check(input.discardReceipt===receipt&&!input.retirementAttempted)
                input.retirementAttempted=true
                ManagedInputRetirement.issue(retirementIssuer,input,receipt).also{input.retirement=it}
            }
            try{
                // Pure source handoff AFTER actual task join and both native/durable ACKs.
                // No callback under controller/journal/native monitors. Hidden NC cannot
                // let this callback join/retire its own still-active source publication.
                DispositionContext.during(this@ManagedInputController){factory.inputRetired(event)}
                synchronized(monitor){input.retirementConfirmed=true}
            }catch(primary:Throwable){
                synchronized(monitor){input.dispositionPublicationFailed=true;input.failure=input.failure?:failed("Original retirement handoff remains held")}
                throw primary
            }
            receipt
        } // Lost delivery cannot erase the actual issued handoff or durable receipt.
    }

    private inner class Preparation(val reservedBytes:Long,val explicitlyReserved:Boolean=false) : ManagedInputPreparation, PreparedManagedInput {
        val originalIssuer=this@ManagedInputController
        var reservationConstructing=explicitlyReserved
        var reservationReady=!explicitlyReserved
        var reservationTask:Deferred<ManagedInputPreparation>?=null
        var reservationTaskRecorded=false
        var reservationTaskAllocationUnknown=false
        // Positive private pre-attempt ledger; no task/producer/row null inference.
        var preparationInvoked=!explicitlyReserved
        var unstartedSettlement:UnstartedSettlement?=null
        var unstartedSettlementFailed=false
        override val ref = ManagedInputRef(UUID.randomUUID().toString())
        val rawName = "managed-${ref.value}"
        val productionTicket = Any()
        val claimTicket = Any()
        var task: Deferred<PreparedManagedInput>? = null
        var claimTask: Deferred<Unit>? = null
        var dispositionTask: Deferred<ManagedInputDiscardReceipt>? = null
        var dispositionReserved = false
        var disposition: ManagedInputDisposition? = null
        var dispositionPublicationFailed = false
        var retirementAttempted=false
        var retirementConfirmed=false
        var retirement:ManagedInputRetirement?=null
        var discardReceipt: ManagedInputDiscardReceipt? = null
        var producer: ManagedInputProducer? = null
        var consumer: ManagedInputConsumer? = null
        var actualJob:WorkJob?=null
        var executionScope:Job?=null
        var consumerFrozen=false
        var sourceReader: OwnedStrictRead? = null
        var committedSeal: ManagedInputSeal? = null
        var phase = ManagedPreparationPhase.RESERVED
        var failure: Failure? = null
        var abortRequested = false
        var selecting = false
        var taskAllocationUnknown = false
        override val seal: ManagedInputSeal get() = synchronized(monitor) { checkNotNull(committedSeal) }
        override fun snapshot() = synchronized(monitor) {
            ManagedInputStatus(ref, phase, committedSeal?.sha256, committedSeal?.sizeBytes, failure)
        }
        override fun abort() {
            val actual = synchronized(monitor) {
                // After admission, only the actual job control path can stop its input.
                if (phase in setOf(ManagedPreparationPhase.SEALED, ManagedPreparationPhase.CLAIMED, ManagedPreparationPhase.FROZEN)) return
                abortRequested = true; task
            }
            actual?.cancel()
            synchronized(monitor){reservationTask}?.cancel()
        }
    }
    private inner class UnstartedSettlement(val input:Preparation):ManagedInputUnstartedSettlement {
        var acknowledged=false
    }
    /** No metadata compaction, bytes/hash, production task, journal or Native IO.
     * The actual private reservation owns its bounded callback task before start. */
    suspend fun reserve(expectedBytes:Long,retain:(ManagedInputPreparation)->Unit):ManagedInputPreparation {
        require(expectedBytes in 0..32L*1024*1024)
        currentCoroutineContext().ensureActive()
        val input=synchronized(monitor){
            if(stopped||session==null)throw ManagedInputFailure(Failure(FailureCode.CONFLICT,"Original managed reservation admission is stopped"))
            if(preparations.size>=64||expectedBytes>4L*1024*1024*1024-preparations.keys.sumOf{it.reservedBytes})
                throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED,"Original managed reservation capacity reached"))
            Preparation(expectedBytes,true).also{preparations[it]=Unit}
        }
        val negative=currentCoroutineContext().negativeRetirementContext()
        val task=try{scope.async(context=negative+ManagedPreparationContext(this),start=CoroutineStart.LAZY){
            try{
                currentCoroutineContext().ensureActive()
                retain(input)
                currentCoroutineContext().ensureActive()
                synchronized(monitor){input.reservationReady=true}
                input as ManagedInputPreparation
            }finally{synchronized(monitor){input.reservationConstructing=false}}
        }}catch(primary:Throwable){
            synchronized(monitor){input.reservationTaskAllocationUnknown=true;input.reservationConstructing=false
                input.phase=ManagedPreparationPhase.UNKNOWN;input.failure=failed("Original reservation task allocation is unconfirmed")}
            throw primary
        }
        val abort=synchronized(monitor){input.reservationTask=task;input.reservationTaskRecorded=true;stopped||input.abortRequested}
        task.invokeOnCompletion{synchronized(monitor){input.reservationConstructing=false}}
        if(abort)task.cancel()else task.start()
        return try{task.await()}catch(primary:Throwable){
            task.cancel();withContext(NonCancellable){task.join()};throw primary
        }
    }
    suspend fun prepareReserved(original:ManagedInputPreparation,bytes:ByteArray):PreparedManagedInput {
        retirementRefusal()?.let{throw ManagedInputFailure(Failure(FailureCode.CONFLICT,it.message))}
        val (input,reservation)=synchronized(monitor){
            val actual=original as? ManagedInputController.Preparation
                ?:throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Foreign managed reservation"))
            if(actual.originalIssuer!==this||!preparations.containsKey(actual)||!actual.explicitlyReserved||
                !actual.reservationTaskRecorded||actual.reservationTaskAllocationUnknown||actual.preparationInvoked||
                actual.unstartedSettlement!=null||stopped||actual.abortRequested)
                throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original reservation cannot enter production"))
            require(bytes.size.toLong()==actual.reservedBytes)
            // BEFORE the first copy/await/compaction/task/intent/Native, including
            // failures. A waiting production call cannot be called never-invoked.
            actual.preparationInvoked=true
            actual to checkNotNull(actual.reservationTask)
        }
        var owned:ByteArray?=null
        try{
            val frozen=bytes.copyOf();owned=frozen // Freeze BEFORE waiting for the callback scope.
            reservation.await()
            synchronized(monitor){
                if(!input.reservationReady||input.reservationConstructing||stopped||input.abortRequested)
                    throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original reservation callback is unsettled"))
            }
            return prepareActual(input.reservedBytes,{}, {frozen.fill(0)},input){_,producer->
                var offset=0
                while(offset<frozen.size){
                    currentCoroutineContext().ensureActive()
                    val n=producer.write(frozen,offset,minOf(32768,frozen.size-offset))
                    check(n in 1..minOf(32768,frozen.size-offset));offset+=n
                }
            }
        }catch(primary:Throwable){
            synchronized(monitor){if(input.committedSeal==null){input.phase=ManagedPreparationPhase.UNKNOWN
                input.failure=input.failure?:failed("Original reserved preparation remains held")}}
            throw primary
        }finally{owned?.fill(0)}
    }
    suspend fun settleUnstarted(original:ManagedInputPreparation,retain:(ManagedInputUnstartedSettlement)->Unit) {
        retirementRefusal()?.let{throw ManagedInputFailure(Failure(FailureCode.CONFLICT,it.message))}
        val (input,reservation)=synchronized(monitor){
            val input=original as? ManagedInputController.Preparation
                ?:throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Foreign managed reservation"))
            if(input.originalIssuer!==this||!preparations.containsKey(input)||!input.explicitlyReserved||
                !input.reservationTaskRecorded||input.reservationTaskAllocationUnknown||input.preparationInvoked||
                input.unstartedSettlement!=null||input.unstartedSettlementFailed)
                throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original reservation has no unstarted settlement"))
            input to checkNotNull(input.reservationTask)
        }
        reservation.await() // Callback/child failure cannot become successful source settlement.
        val receipt=synchronized(monitor){
            if(!preparations.containsKey(input)||input.preparationInvoked||input.unstartedSettlement!=null||!input.reservationReady)
                throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original reservation changed during settlement"))
            UnstartedSettlement(input).also{input.unstartedSettlement=it}
        }
        try{
            withContext(NonCancellable+ManagedPreparationContext(this)){
                retain(receipt) // Exact pending receipt captured before acknowledgement/delivery.
                synchronized(monitor){
                    check(preparations.containsKey(receipt.input)&&!receipt.input.preparationInvoked&&receipt.input.unstartedSettlement===receipt)
                    preparations.remove(receipt.input)
                    receipt.acknowledged=true
                }
            }
        }catch(primary:Throwable){synchronized(monitor){if(!receipt.acknowledged)receipt.input.unstartedSettlementFailed=true};throw primary}
    }
    fun verifyUnstarted(original:ManagedInputPreparation,settlement:ManagedInputUnstartedSettlement) {
        synchronized(monitor){
            val input=original as? ManagedInputController.Preparation
                ?:throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Foreign managed reservation"))
            val receipt=settlement as? ManagedInputController.UnstartedSettlement
                ?:throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Foreign unstarted settlement"))
            if(input.originalIssuer!==this||receipt.input!==input||input.unstartedSettlement!==receipt||
                !receipt.acknowledged||input.preparationInvoked||input.unstartedSettlementFailed||preparations.containsKey(input))
                throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original unstarted acknowledgement is unavailable"))
        }
    }
    private suspend fun compactDisposed() {
        val settled=synchronized(monitor){preparations.keys.filter {
            it.discardReceipt!=null && it.dispositionTask?.isCompleted==true && it.retirementConfirmed && !it.dispositionPublicationFailed
        }}
        if(settled.isEmpty())return
        change {
            for(input in settled){
                val row=rows[input.ref]?:continue
                val receipt=checkNotNull(input.discardReceipt)
                check(row.phase==ManagedInputPhase.DISPOSED&&row.discardAcceptedAt==receipt.acceptedAt&&row.discardCompletedAt==receipt.completedAt)
                check(disposedHistory.size<4096)
                disposedHistory+=ManagedDisposedHistory(row,receipt)
                rows.remove(input.ref)
            }
        } // Move acknowledged history and active-catalog release in ONE durable image.
        synchronized(monitor){
            for(input in settled)if(!rows.containsKey(input.ref)){
                preparations.remove(input)
                discardReviews.keys.removeAll{it.input===input}
            }
        } // Only SAME actual completed disposition + durable history move retires live membership.
    }
    suspend fun prepare(bytes: ByteArray, retain: (ManagedInputPreparation) -> Unit): PreparedManagedInput {
        if (bytes.size > 32 * 1024 * 1024) throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED, "Private input exceeds preparation bound"))
        val owned = bytes.copyOf()
        return prepareActual(owned.size.toLong(), retain, { owned.fill(0) }) { _, producer ->
            var offset = 0
            while (offset < owned.size) {
                currentCoroutineContext().ensureActive()
                val n = producer.write(owned, offset, minOf(32768, owned.size - offset))
                check(n in 1..minOf(32768, owned.size - offset)); offset += n
            }
        }
    }
    /** Copies bytes through a genuine original private read grant into a DISTINCT managed
     * production. This is not adoption or a managed consumer claim for the archive source. */
    suspend fun prepareFrom(request: StrictReadRequest, admission: PrivateReadAdmission,
        registry: BackendRegistry, retain: (ManagedInputPreparation) -> Unit): PreparedManagedInput {
        val original = request.owned()
        val size = (original.source.expected.sizeBytes as? Metadata.Reported)?.value
            ?: throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED,"Private copy source requires an original reported size"))
        if(size !in 0..(4L*1024*1024*1024) || original.source.location !is Location.Local || original.offsetBytes!=0L || original.maxObservedBytes!=Math.addExact(size,1L))
            throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Exact private source size plus EOF allowance required"))
        return prepareActual(size,retain,{}) { input, producer ->
            var primary:Throwable?=null
            try {
                val opened=BackendFileWorkspace(registry).openReadPrivateStrict(original,admission) { actual ->
                    synchronized(monitor){check(input.sourceReader==null);input.sourceReader=actual}
                }
                if(opened is Outcome.Failed)throw ManagedInputFailure(opened.failure)
                val reader=checkNotNull(input.sourceReader);val bytes=ByteArray(32768);var count=0L
                try {
                    while(true){
                        currentCoroutineContext().ensureActive()
                        val requested=minOf(bytes.size.toLong(),original.maxObservedBytes-count).toInt()
                        check(requested>0)
                        val n=reader.read(bytes,0,requested)
                        if(n == -1)break
                        if(n !in 1..requested || n.toLong()>size-count)throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Private copy source count changed"))
                        var offset=0
                        while(offset<n){val written=producer.write(bytes,offset,n-offset);check(written in 1..n-offset);offset+=written}
                        count+=n
                    }
                }finally{bytes.fill(0)}
                val receipt=when(val finished=reader.finish()){
                    is Outcome.Failed->throw ManagedInputFailure(finished.failure)
                    is Outcome.Success->finished.value
                }
                if(count!=size||receipt.id!=reader.id||receipt.request!=original||receipt.observedBytes!=size||!receipt.eofObserved||!receipt.checks.containsAll(StrictReadCheck.entries))
                    throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original private copy EOF/finish evidence unavailable"))
            }catch(failure:Throwable){primary=failure;throw failure}
            finally{
                withContext(NonCancellable){withContext(Dispatchers.IO){
                    input.sourceReader?.let { actual ->
                        try {
                            when(val closed=actual.closeAndJoin()){
                                is Outcome.Failed->throw ContentCloseException(closed.failure)
                                is Outcome.Success->check(actual.snapshot().state==StrictReadState.CLOSED)
                            }
                        }catch(cleanup:Throwable){if(primary==null)throw cleanup else primary!!.addSuppressed(cleanup)}
                    }
                }}
            }
        }
    }
    private suspend fun prepareActual(maxBytes:Long,retain:(ManagedInputPreparation)->Unit,wipe:()->Unit,reserved:Preparation?=null,
        write:suspend(Preparation,ManagedInputProducer)->Unit):PreparedManagedInput {
        try { compactDisposed() } catch(primary:Throwable){wipe();throw primary}
        val input = reserved ?: try { synchronized(monitor) {
            check(!stopped && session != null)
            if (preparations.size >= 64) throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED, "Managed input custody capacity reached"))
            val reserved=preparations.keys.sumOf{it.reservedBytes}
            if(maxBytes>4L*1024*1024*1024-reserved)throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED,"Original managed input byte capacity reached"))
            Preparation(maxBytes).also { preparations[it] = Unit }
        } } catch (primary: Throwable) { wipe(); throw primary }
        try { retain(input) } catch (primary: Throwable) {
            // Literal no-task/no-journal/no-native state. No effect has been dispatched.
            synchronized(monitor) { check(input.task == null && input.producer == null); preparations.remove(input) }
            wipe(); throw primary
        }
        val negative = currentCoroutineContext().negativeRetirementContext()
        val task = try { scope.async(context = negative + ManagedPreparationContext(this), start = CoroutineStart.LAZY) {
            try {
                currentCoroutineContext().ensureActive()
                change {
                    check(!rows.containsKey(input.ref) && rows.size < 64)
                    rows[input.ref] = ManagedInputRecord(input.ref, input.rawName, maxBytes, ManagedInputPhase.PRODUCING)
                } // Actual durable PRODUCING commit BEFORE native registration/CREATE.
                synchronized(monitor) { input.phase = ManagedPreparationPhase.PRODUCING }
                val producer = checkNotNull(session).beginProducing(this@ManagedInputController,
                    input.productionTicket, input.rawName, maxBytes) { actual ->
                    synchronized(monitor) { check(input.producer == null); input.producer = actual }
                }
                write(input, producer)
                currentCoroutineContext().ensureActive()
                val actual = producer.seal()
                val exposed = ManagedInputSeal(input.ref, actual.source, actual.sha256, actual.sizeBytes)
                change {
                    val original = rows.getValue(input.ref)
                    check(original.phase == ManagedInputPhase.PRODUCING)
                    rows[input.ref] = original.copy(phase = ManagedInputPhase.SEALED, source = exposed.source,
                        sha256 = exposed.sha256, sizeBytes = exposed.sizeBytes)
                } // No source Location escapes BEFORE this acknowledged SEALED commit.
                synchronized(monitor) { input.committedSeal = exposed; input.phase = ManagedPreparationPhase.SEALED }
                input
            } catch (primary: Throwable) {
                synchronized(monitor) { input.phase = ManagedPreparationPhase.UNKNOWN; input.failure = failed("Original managed preparation retained") }
                withContext(NonCancellable) {
                    try { change { rows[input.ref]?.let { rows[input.ref] = it.copy(phase = ManagedInputPhase.UNKNOWN) } } }
                    catch (_: Throwable) { primary.addSuppressed(ContentCloseException(failed("Managed preparation journal acknowledgement held"))) }
                }
                throw primary
            } finally { wipe() }
        } } catch (primary: Throwable) {
            wipe()
            synchronized(monitor) { input.taskAllocationUnknown = true; input.phase = ManagedPreparationPhase.UNKNOWN; input.failure = failed("Managed task allocation unconfirmed") }
            throw primary
        }
        val abort = synchronized(monitor) { input.task = task; stopped || input.abortRequested }
        // A cancelled LAZY task never enters its body/finally. Completion still wipes its copy.
        task.invokeOnCompletion { wipe() }
        if (abort) task.cancel() else task.start()
        return try { task.await() } catch (primary: Throwable) {
            task.cancel()
            withContext(NonCancellable) {
                task.join() // Actual producer completion, not abort scheduling or its own task.
                val actual = synchronized(monitor) { input.producer }
                // Discarded SEALED delivery keeps its immutable input; never freeze/delete
                // an original successfully prepared value merely because delivery was lost.
                if (actual != null && synchronized(monitor) { input.committedSeal == null }) try {
                    val result = actual.freezeAndJoin()
                    if (result is Outcome.Failed) primary.addSuppressed(ContentCloseException(result.failure))
                } catch (_: Throwable) { primary.addSuppressed(ContentCloseException(failed("Actual managed producer closure held"))) }
            }
            throw primary
        }
    }
    suspend fun recoverPrepared(original:ManagedInputPreparation,retain:(PreparedManagedInput)->Unit) {
        retirementRefusal()?.let{throw ManagedInputFailure(Failure(FailureCode.CONFLICT,it.message))}
        currentCoroutineContext().ensureActive()
        val (input,task)=synchronized(monitor) {
            val input=original as? ManagedInputController.Preparation
                ?:throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Foreign original preparation"))
            if(!preparations.containsKey(input))
                throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original preparation is unavailable"))
            if(input.selecting||input.dispositionReserved||input.dispositionTask!=null||input.claimTask!=null||input.consumer!=null||
                input.taskAllocationUnknown||input.abortRequested||input.failure!=null)
                throw ManagedInputFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original preparation is busy, admitted or uncertain"))
            val task=input.task?:throw ManagedInputFailure(Failure(FailureCode.CONFLICT,"Original preparation task is not yet captured"))
            input.selecting=true // Same admission/disposition reservation; no new Native work.
            input to task
        }
        try {
            withContext(NonCancellable) {
                task.join() // Cancellation of result delivery is not a producer/resource ACK.
                check(task.isCompleted)
                synchronized(monitor) {
                    if(!preparations.containsKey(input)||input.phase!=ManagedPreparationPhase.SEALED||input.failure!=null||
                        input.abortRequested||input.task!==task||input.committedSeal==null||rows[input.ref]?.phase!=ManagedInputPhase.SEALED)
                        throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original successful sealed preparation is unavailable"))
                }
                // committedSeal was captured only after actual Native seal AND the
                // original durable SEALED save. No public phase or cancelled-task
                // status substitutes for that positive private acknowledgement.
                val seal=inspectPrepared(input) // Actual retained producer/held evidence, never a refreshed seal.
                check(seal===input.committedSeal)
                retain(input) // Original capability captured outside all owner/journal monitors BEFORE return.
            }
        } finally {
            synchronized(monitor){input.selecting=false}
        }
    }
    fun inspectPrepared(admission: ManagedInputAdmission): ManagedInputSeal {
        val actual = synchronized(monitor) {
            val original = admission as? ManagedInputController.Preparation
                ?: throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT, "Foreign managed preparation"))
            if (!preparations.containsKey(original) || original.phase !in setOf(ManagedPreparationPhase.SEALED,ManagedPreparationPhase.CLAIMED,ManagedPreparationPhase.FROZEN) ||
                original.abortRequested || rows[original.ref]?.phase !in setOf(ManagedInputPhase.SEALED,ManagedInputPhase.CLAIMED,ManagedInputPhase.SETTLED))
                throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Original sealed preparation is unavailable"))
            original
        }
        val sealed = actual.seal
        val recorded = rows.getValue(actual.ref)
        if (recorded.source != sealed.source || recorded.sha256 != sealed.sha256 || recorded.sizeBytes != sealed.sizeBytes)
            throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Original managed catalog facts changed"))
        if (recorded.phase == ManagedInputPhase.SETTLED) {
            check(recorded.futureReadsFrozen && recorded.jobScopeJoined && recorded.reads.all { it.phase == ManagedReadPhase.CLOSE_CONFIRMED })
            return sealed // Original facts from actual settled consumer, NOT a fresh path/FD observation.
        }
        if(recorded.futureReadsFrozen || actual.phase==ManagedPreparationPhase.FROZEN)
            throw ManagedInputFailure(Failure(FailureCode.CONFLICT,"Original input read closure is waiting for actual job-scope settlement"))
        val checked = when (val result = checkNotNull(actual.producer).inspectSealed()) {
            is Outcome.Failed -> throw ManagedInputFailure(result.failure)
            is Outcome.Success -> result.value
        }
        if (checked.source != sealed.source || checked.sha256 != sealed.sha256 || checked.sizeBytes != sealed.sizeBytes)
            throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Original managed seal changed; never refreshed"))
        return sealed
    }
    /** No metadata/FD/read. Actual source identity plus the same successful journal
     * claim, never a search for an equal request or serialized input ref. */
    fun inspectClaim(admission:ManagedInputAdmission,committed:(JobId)->OperationRequest?):ManagedInputClaimFacts=synchronized(monitor){
        val actual=admission as? ManagedInputController.Preparation
            ?:throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT,"Foreign managed claim admission"))
        if(!preparations.containsKey(actual))throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original managed claim is unavailable"))
        val row=rows[actual.ref]?:throw ManagedInputFailure(failed("Original managed row unavailable"))
        val id=row.jobId?:throw ManagedInputFailure(Failure(FailureCode.NOT_FOUND,"No acknowledged original managed claim"))
        val request=committed(id)?:throw ManagedInputFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original claim has no successful full-image acknowledgement"))
        val seal=checkNotNull(actual.committedSeal)
        if(row.source!=seal.source||row.sha256!=seal.sha256||row.sizeBytes!=seal.sizeBytes)
            throw ManagedInputFailure(Failure(FailureCode.CHANGED,"Original managed claim facts changed"))
        ManagedInputClaimFacts(seal,id,canonicalOperationRequest(request))
    }
    /** Validate process-local SAME object before any metadata, plan or credential IO. */
    fun selected(admission: ManagedInputAdmission): Pair<ManagedInputRef, ManagedInputSeal> = synchronized(monitor) {
        val actual = admission as? ManagedInputController.Preparation
            ?: throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT, "Foreign managed input admission"))
        if (stopped || !preparations.containsKey(actual) || actual.phase != ManagedPreparationPhase.SEALED || actual.abortRequested)
            throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Original managed preparation unavailable or already used"))
        if (actual.selecting) throw ManagedInputFailure(Failure(FailureCode.CONFLICT, "Original managed input admission is already in progress"))
        if (rows[actual.ref]?.phase != ManagedInputPhase.SEALED)
            throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Original managed input is already claimed or uncertain"))
        actual.selecting = true
        actual.ref to checkNotNull(actual.committedSeal)
    }
    fun inspectSelected(admission:ManagedInputAdmission):DirectoryEntry {
        val actual=synchronized(monitor){
            val input=admission as? ManagedInputController.Preparation?:error("Foreign managed selection")
            check(preparations.containsKey(input)&&input.selecting&&rows[input.ref]?.phase==ManagedInputPhase.SEALED);input
        }
        return when(val inspected=checkNotNull(actual.producer).inspectSealedEntry()){
            is Outcome.Failed->throw ManagedInputFailure(inspected.failure)
            is Outcome.Success->inspected.value
        }
    }
    fun releaseUncommittedSelection(admission: ManagedInputAdmission) = synchronized(monitor) {
        val actual = admission as? ManagedInputController.Preparation ?: return@synchronized
        if (preparations.containsKey(actual) && rows[actual.ref]?.phase == ManagedInputPhase.SEALED && actual.claimTask == null)
            actual.selecting = false // Process admission reservation only; never a consumer/disposal proof.
    }
    /** Runs INSIDE the engine's atomic jobs+catalog mutation, before the single save. */
    fun recordClaim(admission: ManagedInputAdmission, work:WorkJob) {
        val id=work.id
        val actual = admission as? ManagedInputController.Preparation ?: error("Foreign managed claim")
        synchronized(monitor) { check(preparations.containsKey(actual) && actual.selecting && actual.phase == ManagedPreparationPhase.SEALED && !stopped) }
        val original = rows.getValue(actual.ref)
        check(original.phase == ManagedInputPhase.SEALED && original.jobId == null)
        rows[actual.ref] = original.copy(phase = ManagedInputPhase.CLAIMED, jobId = id)
        synchronized(monitor){check(actual.actualJob==null);actual.actualJob=work}
    }
    /** Actual native consumer admission occurs ONLY after that commit succeeded. */
    suspend fun admitCommitted(admission: ManagedInputAdmission, id: JobId) {
        val actual = admission as? ManagedInputController.Preparation ?: error("Foreign managed claim")
        val sealed = synchronized(monitor) { check(preparations.containsKey(actual) && actual.selecting); checkNotNull(actual.committedSeal) }
        val original = rows.getValue(actual.ref)
        check(original.phase == ManagedInputPhase.CLAIMED && original.jobId == id && original.source == sealed.source)
        synchronized(monitor) { actual.phase = ManagedPreparationPhase.CLAIMED }
        val negative = currentCoroutineContext().negativeRetirementContext()
        val task = try { scope.async(context = negative + ManagedPreparationContext(this), start = CoroutineStart.LAZY) {
            checkNotNull(session).claimSingleConsumer(this@ManagedInputController, actual.claimTicket, checkNotNull(actual.producer),
                Math.multiplyExact(Math.addExact(sealed.sizeBytes, 1L), 2L)) { consumer ->
                synchronized(monitor) { check(actual.consumer == null); actual.consumer = consumer }
            }
            Unit
        } } catch (primary: Throwable) {
            synchronized(monitor) { actual.taskAllocationUnknown = true; actual.failure = failed("Managed claim task allocation unconfirmed") }
            throw primary
        }
        synchronized(monitor) { check(actual.claimTask == null); actual.claimTask = task }
        task.start()
        // Admission is already committed. Caller-await cancellation does not cancel it;
        // shutdown still cancels/joins this exact registered engine task before raw close.
        try { withContext(NonCancellable) { task.await() } }
        finally { if(task.isCompleted)synchronized(monitor){actual.selecting=false} }
    }
    private fun original(job: WorkJob, input: ObservedObject): Preparation? {
        val record = rows.values.singleOrNull { it.jobId == job.id } ?: return null
        if (record.source != SourceObject(input.location, input.evidence))
            throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Managed request input differs from original catalog"))
        return synchronized(monitor) {
            preparations.keys.singleOrNull { it.ref == record.ref && it.committedSeal?.source == record.source && it.consumer != null }
        } ?: throw ManagedInputFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Original live managed consumer unavailable; no reopen/adoption"))
    }
    fun checkInput(job: WorkJob, input: ObservedObject): Boolean {
        val record = rows.values.singleOrNull { it.jobId == job.id }
        if (record?.futureReadsFrozen == true) throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Original managed consumer is frozen; no future read authority"))
        val actual = original(job, input) ?: return false
        when (val checked = checkNotNull(actual.producer).inspectSealed()) {
            is Outcome.Failed -> throw ManagedInputFailure(checked.failure)
            is Outcome.Success -> if (checked.value.source != actual.seal.source || checked.value.sha256 != actual.seal.sha256 || checked.value.sizeBytes != actual.seal.sizeBytes)
                throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Original managed seal changed; never refreshed"))
        }
        return true
    }
    fun inspectInput(job: WorkJob, source: SourceObject): DirectoryEntry? {
        val input = ObservedObject(source.location, source.expected)
        val actual = original(job, input) ?: return null
        checkInput(job, input)
        return when (val result = checkNotNull(actual.producer).inspectSealedEntry()) {
            is Outcome.Failed -> throw ManagedInputFailure(result.failure)
            is Outcome.Success -> result.value
        }
    }
    fun captureExecutionScope(work:WorkJob,scope:Job)=synchronized(monitor){
        val row=rows.values.singleOrNull{it.jobId==work.id}?:return@synchronized
        val actual=preparations.keys.single{it.ref==row.ref}
        check(actual.actualJob===work&&actual.consumer!=null)
        val previous=actual.executionScope
        check(previous==null||previous===scope||previous.isCompleted)
        actual.executionScope=scope
    }
    suspend fun finishExecutionScope(work:WorkJob,scope:Job){
        check(scope.isCompleted)
        val row=rows.values.singleOrNull{it.jobId==work.id}?:return
        val actual=synchronized(monitor){preparations.keys.single{it.ref==row.ref}.also{check(it.actualJob===work&&it.executionScope===scope)}}
        if(work.state==JobState.PAUSED)return
        capture {
            if(work.state in setOf(JobState.RUNNING,JobState.QUEUED,JobState.CANCELLING)){
                work.state=JobState.NEEDS_ATTENTION
                work.items.filter{it.snapshot.state !in setOf(ItemState.COMPLETED,ItemState.SKIPPED,ItemState.CANCELLED,ItemState.FAILED)}.forEach{item->
                    item.snapshot=item.snapshot.copy(state=ItemState.NEEDS_ATTENTION,failures=item.snapshot.failures+
                        Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original managed execution stopped; no automatic replay"))
                }
            }
        }
        freezeJob(work)
        if(synchronized(monitor){actual.consumerFrozen})confirmJobScopeJoined(work,scope)
    }
    suspend fun freezeJob(job: WorkJob) {
        val row = rows.values.singleOrNull { it.jobId == job.id } ?: return
        val source = row.source ?: throw ManagedInputFailure(failed("Managed original source missing"))
        val input = original(job, ObservedObject(source.location, source.expected)) ?: return
        // Actual original execution has stopped issuing reads. Persist that barrier
        // before revoking/joining Native grants; this capture remains valid while
        // the original Engine is closing, never after journal close/failure.
        capture {
            val original=rows.getValue(input.ref)
            rows[input.ref]=original.copy(futureReadsFrozen=true)
        }
        val consumer = checkNotNull(input.consumer)
        val result = consumer.freezeAndJoin()
        if (result is Outcome.Failed) {
            synchronized(monitor) { input.phase = ManagedPreparationPhase.UNKNOWN; input.failure = input.failure ?: result.failure }
            throw ManagedInputFailure(result.failure)
        }
        val producerClose = checkNotNull(input.producer).freezeAndJoin()
        if (producerClose is Outcome.Failed) {
            synchronized(monitor) { input.phase = ManagedPreparationPhase.UNKNOWN; input.failure = input.failure ?: producerClose.failure }
            throw ManagedInputFailure(producerClose.failure)
        }
        synchronized(monitor) { input.consumerFrozen=true;input.phase = if (input.failure == null) ManagedPreparationPhase.FROZEN else ManagedPreparationPhase.UNKNOWN }
    }
    suspend fun confirmJobScopeJoined(job: WorkJob, actualScope: Job) {
        check(actualScope.isCompleted) { "Original managed job scope has not actually joined" }
        val row = rows.values.singleOrNull { it.jobId == job.id } ?: return
        if (!row.futureReadsFrozen) return // Safe paused work retains its original, bounded consumer.
        synchronized(monitor){
            val actual=preparations.keys.single{it.ref==row.ref}
            check(actual.actualJob===job&&actual.executionScope===actualScope&&actual.consumerFrozen)
        }
        capture {
            val original = rows.getValue(row.ref)
            val allClosed = original.reads.all { it.phase == ManagedReadPhase.CLOSE_CONFIRMED }
            rows[row.ref] = original.copy(phase = if (allClosed) ManagedInputPhase.SETTLED else ManagedInputPhase.UNKNOWN,
                jobScopeJoined = allClosed)
        }
    }
    suspend fun openInput(job: WorkJob, input: ObservedObject, registry: BackendRegistry): ContentReader? {
        val actual = original(job, input) ?: return null
        checkInput(job, input)
        val backend = when (val resolved = registry.resolve(input.location)) {
            is Outcome.Failed -> throw ManagedInputFailure(resolved.failure)
            is Outcome.Success -> resolved.value
        }
        if (!backend.supportsPrivateOwnedStrictRead()) throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED, "Genuine private owned reader unavailable"))
        val cap = Math.addExact(actual.seal.sizeBytes, 1L)
        val id = UUID.randomUUID().toString(); val ticket = Any()
        change {
            val record = rows.getValue(actual.ref)
            check(record.phase == ManagedInputPhase.CLAIMED && record.jobId == job.id && !record.futureReadsFrozen)
            check(record.reads.size < 64)
            rows[actual.ref] = record.copy(reads = record.reads + ManagedReadRecord(id, ManagedReadPhase.INTENT, cap))
        }
        val reader = ManagedReader(actual, id, cap)
        try {
            val permit = checkNotNull(actual.consumer).readIntent(this, actual.claimTicket, ticket, cap)
            val result = backend.openReadPrivateOwnedStrict(StrictReadRequest(actual.seal.source, cap), permit) { owned -> reader.capture(owned) }
            if (result is Outcome.Failed) throw ManagedInputFailure(result.failure)
            reader.ready()
            return reader
        } catch (primary: Throwable) {
            withContext(NonCancellable) {
                val result = reader.closeAndJoin()
                if (result is Outcome.Failed) primary.addSuppressed(ContentCloseException(result.failure))
            }
            throw primary
        }
    }
    private inner class ManagedReader(private val input: Preparation, private val scopeId: String, cap: Long) : ContentReader, AsyncContentClose {
        private val expected = StrictReadRequest(input.seal.source, cap)
        private var actual: OwnedStrictRead? = null
        private var opening: StrictReadSnapshot? = null
        private val closing = kotlinx.coroutines.sync.Mutex()
        private var closed = false
        private var firstFailure: Failure? = null
        fun capture(value: OwnedStrictRead) {
            check(actual == null)
            actual = value // Actual holder retained before any validation can fail.
            val original = value.snapshot(); opening = original
            check(original.state == StrictReadState.OPENING && original.request == expected && original.observedBytes == 0L && original.readCalls == 0L && !original.eofObserved && original.receipt == null)
        }
        suspend fun ready() {
            val state = checkNotNull(actual).snapshot()
            check(state.id == opening?.id && state.request == expected && state.state == StrictReadState.OPEN && state.observedBytes == 0L && state.readCalls == 0L)
            changeRead(ManagedReadPhase.OPEN, state)
        }
        private suspend fun changeRead(phase: ManagedReadPhase, snapshot: StrictReadSnapshot) {
            val publication:()->Unit={
                val record=rows.getValue(input.ref)
                val original=record.reads.single{it.scopeId==scopeId}
                rows[input.ref]=record.copy(reads=record.reads.map{
                    if(it.scopeId!=scopeId)it else original.copy(phase=phase,readId=snapshot.id,
                        observedBytes=snapshot.observedBytes,readCalls=snapshot.readCalls,eofObserved=snapshot.eofObserved)
                })
            }
            // A known actual close result must still be saved during work shutdown.
            // New acquisition/OPEN admission keeps the ordinary closing guard.
            if(phase==ManagedReadPhase.CLOSE_CONFIRMED||phase==ManagedReadPhase.UNKNOWN)capture(publication)else change(publication)
        }
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(actual).read(buffer, offset, length)
        override fun abort() { actual?.abort() }
        override fun close() { abort(); if (!closed) throw ContentCloseException(failed("Actual managed read requires asynchronous close/join")) }
        override suspend fun closeAndJoin(): Outcome<Unit> = closing.withLock {
            firstFailure?.let { return@withLock Outcome.Failed(it) }
            if (closed) return@withLock Outcome.Success(Unit)
            val holder = actual ?: return@withLock Outcome.Failed(failed("Managed actual opening was not delivered; read INTENT retained"))
            val before = holder.snapshot()
            try {
                val result = holder.finish()
                if (result is Outcome.Failed) firstFailure = result.failure
                else if (result is Outcome.Success) {
                    val receipt = result.value
                    if (receipt.id != opening?.id || receipt.request != expected || !receipt.checks.containsAll(StrictReadCheck.entries))
                        firstFailure = failed("Actual managed read eligibility/receipt mismatch")
                }
                val retirement = checkNotNull(input.consumer).settleRead(holder)
                if (retirement is Outcome.Failed) firstFailure = firstFailure ?: retirement.failure
                val after = holder.snapshot()
                if (after.id != before.id || after.request != expected || after.state != StrictReadState.CLOSED)
                    firstFailure = firstFailure ?: failed("Actual managed reader closure remains unconfirmed")
                changeRead(if (firstFailure == null) ManagedReadPhase.CLOSE_CONFIRMED else ManagedReadPhase.UNKNOWN, after)
            } catch (primary: Throwable) {
                firstFailure = firstFailure ?: failed("Actual managed read settlement/journal acknowledgement retained")
                if (primary is CancellationException) throw primary
            }
            firstFailure?.let { reason -> synchronized(monitor) { input.failure = input.failure ?: reason; input.phase = ManagedPreparationPhase.UNKNOWN } }
            firstFailure?.let { Outcome.Failed(it) } ?: Outcome.Success(Unit).also { closed = true }
        }
    }
    suspend fun closeAndJoin(): Outcome<Unit> {
        retirementRefusal()?.let { return Outcome.Failed(it) } // BEFORE any admission stop/signal/join/NC.
        val actual = synchronized(monitor) { stopped = true; preparations.keys.toList() }
        actual.forEach { it.abort() }
        for (input in actual) {
            synchronized(monitor){input.reservationTask}?.join()
            synchronized(monitor) { input.task }?.join()
            synchronized(monitor) { input.claimTask }?.join()
            synchronized(monitor) { input.dispositionTask }?.join()
        }
        var failure: Failure? = null
        var referencesHeld = false
        for (input in actual) {
            var inputFailure = synchronized(monitor) {
                if (input.reservationTaskAllocationUnknown || input.taskAllocationUnknown)
                    input.failure ?: failed("Original managed task allocation is unsettled")
                else if (input.explicitlyReserved && (input.unstartedSettlementFailed ||
                    !input.reservationTaskRecorded || input.reservationConstructing || !input.reservationReady ||
                    input.reservationTask?.isCancelled != false))
                    input.failure ?: failed("Original reservation callback or publication is unconfirmed")
                else input.failure
            }
            val disposition = synchronized(monitor) { input.disposition }
            if(disposition!=null) {
                val closed=disposition.closeAndJoin()
                if(closed is Outcome.Failed)inputFailure=inputFailure?:closed.failure
                if(input.dispositionPublicationFailed || input.discardReceipt==null || disposition.snapshot().state!=PrivateDispositionState.DISPOSED)
                    inputFailure=inputFailure?:failed("Original managed disposition publication is unconfirmed")
            }
            val source=synchronized(monitor){input.sourceReader}
            if(source!=null){
                val result=source.closeAndJoin()
                if(result is Outcome.Failed)inputFailure=inputFailure?:result.failure
            }
            val producer = synchronized(monitor) { input.producer }
            if (producer != null && disposition==null) {
                val healthy = synchronized(monitor) {
                    inputFailure == null && input.task?.isCompleted == true && input.committedSeal != null &&
                        input.phase in setOf(ManagedPreparationPhase.SEALED,ManagedPreparationPhase.CLAIMED,ManagedPreparationPhase.FROZEN) &&
                        rows[input.ref]?.phase in setOf(ManagedInputPhase.SEALED,ManagedInputPhase.CLAIMED,ManagedInputPhase.SETTLED)
                }
                if (healthy) {
                    // No implicit freeze of a never-admitted sealed input: its held
                    // descriptor is needed by original inspect/review/disposition.
                    // Actual job reads were already joined by work quiescence.
                    referencesHeld = true
                } else {
                    val result = producer.freezeAndJoin()
                    if (result is Outcome.Failed) inputFailure = inputFailure ?: result.failure
                    inputFailure = inputFailure ?: failed("Original managed production remains unqualified")
                }
            } else if (disposition == null) {
                val unstarted = synchronized(monitor) {
                    inputFailure == null && input.explicitlyReserved && !input.preparationInvoked &&
                        input.unstartedSettlement == null && input.reservationTask?.isCompleted == true && input.reservationReady
                }
                if (unstarted) referencesHeld = true
                else inputFailure = inputFailure ?: failed("Original managed reservation remains unqualified")
            }
            failure = failure ?: inputFailure
            if(inputFailure!=null)synchronized(monitor) {
                input.phase = ManagedPreparationPhase.UNKNOWN
                if (input.failure == null) input.failure = inputFailure
            }
        }
        return failure?.let { Outcome.Failed(it) }
            ?: if(referencesHeld)Outcome.Failed(Failure(FailureCode.CONFLICT,"Original managed references require explicit settlement or reviewed disposition"))
            else Outcome.Success(Unit)
    }
}
