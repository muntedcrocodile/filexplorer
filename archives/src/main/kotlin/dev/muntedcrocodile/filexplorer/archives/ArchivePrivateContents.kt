package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID

enum class ArchivePrivatePhase { RESERVED, WRITING, SEALED, QUIESCING, DISPOSING, DISPOSED, ATTENTION }
class ArchivePrivateFact internal constructor(val id:String,val slot:Int,val rawName:String,val phase:ArchivePrivatePhase,
    val workerRunning:Boolean,val actualProducerCaptured:Boolean,val sealedSource:SourceObject?,val reservedBytes:Long,
    val managedSourceScopes:Int=0){
    override fun toString()="ArchivePrivateFact(slot=$slot, phase=$phase, workerRunning=$workerRunning)"
}
class ArchivePrivateSnapshot internal constructor(entries:List<ArchivePrivateFact>,val truncated:Boolean){
    val entries:List<ArchivePrivateFact> = Collections.unmodifiableList(ArrayList(entries))
}

/** Actual original-pool quota token ONLY. IDs, bytes, source/hash/phase facts or a
 * copied receipt cannot construct it. It grants no Native/read/write/job authority. */
class ArchiveExternalCacheDebit private constructor(private val issuer:Any,val reservedBytes:Long){
    internal companion object{fun issued(issuer:Any,bytes:Long)=ArchiveExternalCacheDebit(issuer,bytes)}
    internal fun belongsTo(actual:Any)=issuer===actual
    override fun toString()="ArchiveExternalCacheDebit([quota only])"
}

/** Original Application pool. Only actual namespace references are accepted; no Path,
 * source facts, caller Boolean or public type grants App-cohort membership. The App
 * must supply its four already-issued namespaces BEFORE its Local router freezes. */
class ArchivePrivateContents private constructor(private val namespaces:List<PrivateContentNamespace>,
    private var maximum:Long,private val producerCaptured:(ArchivePrivateArtifact,PrivateContentProducer)->Unit,
    private val sealedCaptured:(ArchivePrivateArtifact,PrivateContentSeal)->Unit){
    private val lock=Any();private val slots=arrayOfNulls<ArchivePrivateArtifact>(namespaces.size)
    private val retainedTrees=IdentityHashMap<ArchivePrivateTreeStage,Long>()
    private val debitIssuer=Any();private val managedCopyDebits=IdentityHashMap<ArchiveExternalCacheDebit,Long>()
    private var reserved=0L;private var stopped=false
    companion object {
        fun open(namespaces:List<PrivateContentNamespace>,retain:(ArchivePrivateContents)->Unit,
            onProducerCaptured:(ArchivePrivateArtifact,PrivateContentProducer)->Unit={_,_->},
            onSealed:(ArchivePrivateArtifact,PrivateContentSeal)->Unit={_,_->},
            maxCacheBytes:Long=1024L*1024*1024):ArchivePrivateContents {
            require(maxCacheBytes in 1..4L*1024*1024*1024)
            val owned=ArrayList<PrivateContentNamespace>();val seen=IdentityHashMap<PrivateContentNamespace,Unit>()
            val iterator=namespaces.iterator()
            while(iterator.hasNext()){require(owned.size<4);val actual=iterator.next();require(seen.put(actual,Unit)==null);owned+=actual}
            require(owned.isNotEmpty())
            return ArchivePrivateContents(owned.toList(),maxCacheBytes,onProducerCaptured,onSealed).also(retain)
        }
    }
    /** Future aggregate admission only. The Root must use its SAME original pool;
     * this changes no existing artifact cap, reservation, owner or IO authority.
     * A lower budget may remain exceeded until actual positive disposition frees it. */
    fun setAdmissionBudget(maxCacheBytes:Long){
        require(maxCacheBytes in 1..4L*1024*1024*1024)
        synchronized(lock){check(!stopped);maximum=maxCacheBytes}
    }
    /** Pure negative cache admission BEFORE managed preparation. Retain is called
     * outside the budget monitor AFTER indexing/debit; callback failure holds it.
     * Root keeps this exact token with its actual preparation/admission across
     * generations, including ambiguous delivery, save and discard outcomes. */
    fun reserveManagedCopyBytes(bytes:Long,retainActualDebit:(ArchiveExternalCacheDebit)->Unit):ArchiveExternalCacheDebit {
        require(bytes>=0)
        val actual=synchronized(lock){
            if(stopped)reject(ArchiveCode.CLOSED)
            if(managedCopyDebits.size>=1000||bytes>maximum-reserved)reject(ArchiveCode.LIMIT)
            ArchiveExternalCacheDebit.issued(debitIssuer,bytes).also{managedCopyDebits[it]=bytes;reserved+=bytes}
        }
        retainActualDebit(actual);return actual
    }
    /** Quota ONLY. Root calls inside the SAME actual engine discard Success path
     * after its original review/Native/durable acknowledgement chain. This method
     * neither verifies nor substitutes for that chain. No phase/id/hash/receipt
     * overload exists. A stopped pool still accepts its exact original release. */
    fun releaseManagedCopyBytes(actual:ArchiveExternalCacheDebit):Outcome<Unit> = synchronized(lock){
        if(!actual.belongsTo(debitIssuer))return@synchronized Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign actual cache debit"))
        val bytes=managedCopyDebits.remove(actual)
            ?:return@synchronized Outcome.Failed(Failure(FailureCode.CONFLICT,"Actual cache debit already released or unavailable"))
        reserved-=bytes;Outcome.Success(Unit)
    }
    /** Same Root cache allowance, not a second budget or any Native IO authority.
     * Foundation tree reservations remain held until actual tree disposal exists. */
    internal fun reserveTree(actual:ArchivePrivateTreeStage,upperBound:Long)=synchronized(lock){
        if(stopped)reject(ArchiveCode.CLOSED)
        check(!retainedTrees.containsKey(actual));require(upperBound>=0)
        if(upperBound>maximum-reserved)reject(ArchiveCode.LIMIT)
        retainedTrees[actual]=upperBound;reserved+=upperBound
    }
    /** Negative cache accounting only; the original stage invokes this after its
     * actual Native disposition verifier and all original source work have joined. */
    internal fun treeDisposed(actual:ArchivePrivateTreeStage)=synchronized(lock){
        val bytes=checkNotNull(retainedTrees[actual]);check(reserved>=bytes)
        retainedTrees.remove(actual);reserved-=bytes
    }
    internal fun retainFailedTreePublication(actual:ArchivePrivateTreeStage,bytes:Long)=synchronized(lock){
        require(bytes>=0)
        val prior=retainedTrees[actual]
        if(prior==null){retainedTrees[actual]=bytes;reserved=Math.addExact(reserved,bytes)}else check(prior==bytes)
    }
    internal suspend fun produce(rawName:String,maxBytes:Long,maxBorrowBytes:Long,budget:Budget,
        retain:(ArchivePrivateArtifact)->Unit,action:suspend ArchivePrivateArtifact.Writer.()->Unit):ArchivePrivateArtifact {
        // Validate BEFORE capacity/CREATE. Native names are exact UTF8 components, not display paths.
        if(safeName(rawName,budget.limits).size!=1||rawName.endsWith('/'))reject(ArchiveCode.UNSAFE)
        val encoded=Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(rawName))
        if(encoded.remaining()>255)reject(ArchiveCode.UNSUPPORTED)
        require(maxBytes>=0&&maxBorrowBytes>=0)
        val actual=synchronized(lock){
            if(stopped)reject(ArchiveCode.CLOSED)
            val index=slots.indexOfFirst{it==null}
            if(index<0||maxBytes>maximum-reserved)reject(ArchiveCode.LIMIT)
            ArchivePrivateArtifact(this,index,namespaces[index],rawName,maxBytes,maxBorrowBytes,budget,
                producerCaptured,sealedCaptured).also{slots[index]=it;reserved+=maxBytes}
        }
        retain(actual) // Original actor BEFORE Native producer/task/create/delivery.
        actual.produce(action);return actual
    }
    internal fun disposed(actual:ArchivePrivateArtifact)=synchronized(lock){
        check(slots[actual.slot]===actual);slots[actual.slot]=null;reserved-=actual.reservation
    }
    fun inspect(limit:Int=100):Outcome<ArchivePrivateSnapshot>{
        if(limit !in 1..1000)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid private archive inspection limit"))
        val actuals=synchronized(lock){slots.filterNotNull()}
        return Outcome.Success(ArchivePrivateSnapshot(actuals.take(limit).map{it.fact()},actuals.size>limit))
    }
    private fun requestStop(cancelActual:Boolean){val actuals=synchronized(lock){stopped=true;slots.filterNotNull()};actuals.forEach{it.requestStop(cancelActual)}}
    fun abort()=requestStop(true)
    /** Quiescence is not permission to delete retained outputs or reuse their slots. */
    suspend fun closeAndJoin():Outcome<Unit>{
        if(currentCoroutineContext().deniesArchiveRetirement()){
            requestStop(false);return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Owned operation cannot retire its archive pool"))
        }
        abort();var failure:Failure?=null
        for(actual in synchronized(lock){slots.filterNotNull()})when(val result=actual.quiesce()){
            is Outcome.Failed->if(failure==null)failure=result.failure
            is Outcome.Success->Unit
        }
        failure?.let{return Outcome.Failed(it)}
        return if(synchronized(lock){slots.any{it!=null}||retainedTrees.isNotEmpty()||managedCopyDebits.isNotEmpty()})Outcome.Failed(Failure(FailureCode.CONFLICT,"Actual private archive outputs require their original disposition owner"))else Outcome.Success(Unit)
    }
}

/** A process-owned artifact, not a reconstructed source or managed-job claim. */
class ArchivePrivateArtifact internal constructor(private val pool:ArchivePrivateContents,internal val slot:Int,
    private val namespace:PrivateContentNamespace,private val rawName:String,internal val reservation:Long,
    private val borrowBytes:Long,private val budget:Budget,
    private val producerCaptured:(ArchivePrivateArtifact,PrivateContentProducer)->Unit,
    private val sealedCaptured:(ArchivePrivateArtifact,PrivateContentSeal)->Unit):PreparedArchiveOutput,AsyncContentClose {
    private val lock=Any();private val closing=Mutex();private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val id=UUID.randomUUID().toString();private var phase=ArchivePrivatePhase.RESERVED
    private var stopped=false;private var task:Deferred<Unit>?=null;private var producer:PrivateContentProducer?=null
    private var seal:PrivateContentSeal?=null;private var disposition:PrivateContentDisposition?=null
    private var failure:Failure?=null;private var callbackFailed=false;private var cleanupSeal:PrivateCleanupSealReceipt?=null;private var nativeUncertain=false
    private val inputs=LinkedHashSet<Input>()
    private val managedSources=IdentityHashMap<ArchiveManagedCopySource,Unit>()
    internal class Input {var actual:Any?=null;var signal:(()->Unit)?=null;var close:(suspend()->Outcome<Unit>)?=null;var signalled=false;var attempted=false;var failed=false}
    internal fun fact()=synchronized(lock){ArchivePrivateFact(id,slot,rawName,phase,task?.isCompleted==false,producer!=null,seal?.source,reservation,managedSources.size)}
    private fun attention(message:String):Outcome.Failed=synchronized(lock){
        if(failure==null)failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,message)
        phase=ArchivePrivatePhase.ATTENTION;Outcome.Failed(failure!!)
    }
    internal inner class Writer {
        fun write(bytes:ByteArray,offset:Int=0,length:Int=bytes.size-offset){
            require(offset>=0&&length>=0&&offset<=bytes.size-length)
            var done=0
            while(done<length){
                synchronized(lock){check(!stopped&&!nativeUncertain&&!callbackFailed)};budget.check()
                val n=checkNotNull(producer).write(bytes,offset+done,minOf(32768,length-done))
                budget.check(n.toLong());done+=n
            }
        }
        internal fun inputOpening():InputCapture=synchronized(lock){
            check(!stopped);if(inputs.size>=32)reject(ArchiveCode.LIMIT)
            val entry=Input();inputs+=entry;InputCapture(entry)
        }
        internal fun codecOpening():CodecCapture=synchronized(lock){
            check(!stopped);if(inputs.size>=32)reject(ArchiveCode.LIMIT)
            val entry=Input();inputs+=entry;CodecCapture(entry)
        }
        internal fun codecViolation():Nothing{
            synchronized(lock){nativeUncertain=true};attention("Untracked archive codec IO remains unconfirmed")
            reject(ArchiveCode.ATTENTION)
        }
    }
    internal inner class CodecCapture internal constructor(private val entry:Input){
        private var normalClose:(suspend()->Outcome<Unit>)?=null
        /** Actual constructor is preceded by this ticket. Capture immediately on
         * return; an unfulfilled ticket stays UNKNOWN. Parent codecs must receive
         * non-owning close aliases so each real closer runs exactly once here. */
        fun capture(actual:AutoCloseable,closeNormal:()->Unit,closeCleanup:()->Unit){
            synchronized(lock){check(entry.actual==null);entry.actual=actual
                normalClose={closeNormal();Outcome.Success(Unit)};entry.close={closeCleanup();Outcome.Success(Unit)}}
        }
        suspend fun closeCaptured():Outcome<Unit> = settleInput(entry,normalClose)
    }
    internal inner class InputCapture internal constructor(private val entry:Input){
        fun codec(actual:OwnedArchiveCodecs.Loan){
            synchronized(lock){check(entry.actual==null);entry.actual=actual;entry.signal=actual::abort;entry.close=actual::closeAndJoin}
            if(synchronized(lock){stopped})signal(entry)
        }
        fun strict(actual:OwnedStrictRead,settle:suspend()->Outcome<Unit> = {actual.closeAndJoin()}){
            synchronized(lock){check(entry.actual==null);entry.actual=actual;entry.signal=actual::abort;entry.close=settle}
            val original=try{actual.snapshot()}catch(primary:Throwable){synchronized(lock){entry.failed=true};throw primary}
            synchronized(lock){entry.close={when(val result=settle()){
                is Outcome.Failed->result
                is Outcome.Success->{val after=actual.snapshot();if(after.id==original.id&&after.request==original.request&&after.state==StrictReadState.CLOSED)Outcome.Success(Unit)
                    else Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original strict input settlement mismatch"))}
            }}}
            if(synchronized(lock){stopped})signal(entry)
        }
        fun observed(actual:OwnedObservedRead){
            synchronized(lock){check(entry.actual==null);entry.actual=actual;entry.signal=actual::abort;entry.close={actual.closeAndJoin()}}
            val original=try{actual.snapshot()}catch(primary:Throwable){synchronized(lock){entry.failed=true};throw primary}
            synchronized(lock){entry.close={when(val result=actual.closeAndJoin()){
                is Outcome.Failed->result
                is Outcome.Success->{val after=actual.snapshot();if(after.id==original.id&&after.request==original.request&&after.state==ObservedReadState.CLOSED)Outcome.Success(Unit)
                    else Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original observed input settlement mismatch"))}
            }}}
            if(synchronized(lock){stopped})signal(entry)
        }
        suspend fun settle():Outcome<Unit> = settleInput(entry)
    }
    private fun signal(entry:Input){
        val action=synchronized(lock){if(entry.signalled)null else{entry.signalled=true;entry.signal}}
        try{action?.invoke()}catch(_:Throwable){synchronized(lock){entry.failed=true};attention("Private archive input stop remains unconfirmed")}
    }
    private suspend fun settleInput(entry:Input,normalClose:(suspend()->Outcome<Unit>)?=null):Outcome<Unit>{
        val action=synchronized(lock){
            if(entry.attempted)return if(entry in inputs)attention("Private archive input close lacks acknowledgement")else Outcome.Success(Unit)
            entry.attempted=true;normalClose?:entry.close
        }?:return attention("Private archive input opening remains unknown")
        val result=try{action()}catch(_:Throwable){attention("Private archive input close remains unconfirmed")}
        return if(result is Outcome.Success&&!synchronized(lock){entry.failed}){
            synchronized(lock){inputs.remove(entry)};result
        }else{synchronized(lock){entry.failed=true};attention("Private archive input close remains unconfirmed")}
    }
    internal suspend fun produce(action:suspend Writer.()->Unit){
        val negative=currentCoroutineContext().negativeRetirementContext()+ArchiveProducerContext.issued()
        val actual=synchronized(lock){check(task==null&&!stopped)
            scope.async(context=negative,start=CoroutineStart.LAZY){
                synchronized(lock){check(!stopped)}
                val created=namespace.createArchiveOutput(rawName,reservation,borrowBytes){captured->
                    synchronized(lock){producer=captured;phase=ArchivePrivatePhase.WRITING}
                    try{producerCaptured(this@ArchivePrivateArtifact,captured)}catch(primary:Throwable){synchronized(lock){callbackFailed=true};throw primary}
                }
                var primary:Throwable?=null
                try{Writer().action()}catch(error:Throwable){primary=error}
                withContext(NonCancellable+Dispatchers.IO){for(input in synchronized(lock){inputs.toList().asReversed()}){
                    val closed=settleInput(input);if(closed is Outcome.Failed){if(primary==null)primary=ContentCloseException(closed.failure)else primary!!.addSuppressed(ContentCloseException(closed.failure))}
                }}
                primary?.let{throw it};currentCoroutineContext().ensureActive()
                if(synchronized(lock){nativeUncertain||callbackFailed})reject(ArchiveCode.ATTENTION)
                val actualSeal=created.seal{budget.check(it.toLong())}
                synchronized(lock){seal=actualSeal;phase=ArchivePrivatePhase.SEALED}
                try{sealedCaptured(this@ArchivePrivateArtifact,actualSeal)}catch(error:Throwable){synchronized(lock){callbackFailed=true};throw error}
            }.also{task=it}
        }
        try{actual.start();actual.await()}
        catch(primary:Throwable){if(primary is CancellationException)abort();attention("Original private archive creation requires attention");throw primary}
        finally{withContext(NonCancellable){actual.join()}}
    }
    internal fun requestStop(cancelActual:Boolean){
        val actual=synchronized(lock){stopped=true;task to inputs.toList()}
        actual.second.forEach(::signal);if(cancelActual)actual.first?.cancel()
    }
    override fun abort()=requestStop(true)
    internal suspend fun quiesce():Outcome<Unit>{
        if(currentCoroutineContext().deniesArchiveRetirement()){
            requestStop(false);return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Owned operation cannot join its artifact"))
        }
        if(synchronized(lock){phase==ArchivePrivatePhase.DISPOSED})return Outcome.Success(Unit)
        synchronized(lock){
            if(managedSources.isNotEmpty())return Outcome.Failed(Failure(FailureCode.CONFLICT,"Actual managed source borrow scope remains active or unconfirmed"))
            stopped=true // Atomic with source-scope admission BEFORE producer freeze/disposal.
        }
        abort()
        return withContext(NonCancellable+Dispatchers.IO){closing.withLock{
            if(synchronized(lock){phase==ArchivePrivatePhase.DISPOSED})return@withLock Outcome.Success(Unit)
            synchronized(lock){task}?.join()
            var problem:Failure?=null
            for(input in synchronized(lock){inputs.toList().asReversed()})when(val result=settleInput(input)){is Outcome.Failed->if(problem==null)problem=result.failure;is Outcome.Success->Unit}
            val actual=synchronized(lock){producer}?:return@withLock attention("Native archive creation remains unknown")
            val before=actual.state()
            if(before==PrivateContentProducerState.WRITING&&problem==null&&!synchronized(lock){callbackFailed||nativeUncertain}){
                // Actual worker and every captured input have joined above. This uses
                // the SAME retained ledger/deadline, never a new read/job capability.
                val cleanup=budget.forOperation(null)
                when(val sealed=actual.sealForDisposal{cleanup.check(it.toLong())}){
                    is Outcome.Success->synchronized(lock){cleanupSeal=sealed.value}
                    is Outcome.Failed->{synchronized(lock){nativeUncertain=true};problem=sealed.failure}
                }
            }else if(before !in setOf(PrivateContentProducerState.SEALED,PrivateContentProducerState.CLEANUP_SEALED,PrivateContentProducerState.FROZEN)){
                synchronized(lock){nativeUncertain=true}
            }
            val closed=actual.freezeAndJoin() // Independent actual FD settlement, even when logical metadata is held.
            if(closed is Outcome.Failed)return@withLock attention("Native archive grants remain unconfirmed")
            synchronized(lock){if(phase!=ArchivePrivatePhase.DISPOSED&&phase!=ArchivePrivatePhase.ATTENTION)phase=ArchivePrivatePhase.QUIESCING}
            problem?.let{return@withLock Outcome.Failed(it)}
            if(synchronized(lock){callbackFailed||nativeUncertain})return@withLock attention("Private archive creation/custody remains unconfirmed")
            Outcome.Success(Unit)
        }}
    }
    override suspend fun closeAndJoin():Outcome<Unit>{
        if(synchronized(lock){phase==ArchivePrivatePhase.DISPOSED})return Outcome.Success(Unit)
        val joined=quiesce();if(joined is Outcome.Failed)return joined
        return withContext(NonCancellable+Dispatchers.IO){closing.withLock{
            if(synchronized(lock){phase==ArchivePrivatePhase.DISPOSED})return@withLock Outcome.Success(Unit)
            val actual=checkNotNull(synchronized(lock){producer})
            // Full cleanup-seal integration follows actual worker/input prerequisites;
            // unknown and unsealed producers never fall back to pathname disposal.
            if(synchronized(lock){seal==null&&cleanupSeal==null})return@withLock attention("Private partial has no acknowledged cleanup seal")
            synchronized(lock){if(disposition!=null)return@withLock attention("Original private disposition cannot replay");phase=ArchivePrivatePhase.DISPOSING}
            val result=try{actual.dispose{synchronized(lock){disposition=it}}}catch(_:Throwable){attention("Original private disposition outcome remains unknown")}
            if(result is Outcome.Failed)return@withLock attention("Original private disposition remains unconfirmed")
            synchronized(lock){phase=ArchivePrivatePhase.DISPOSED};pool.disposed(this@ArchivePrivateArtifact)
            scope.cancel();scope.coroutineContext[Job]!!.join();Outcome.Success(Unit)
        }}
    }
    override suspend fun source():SourceObject=synchronized(lock){
        if(phase!=ArchivePrivatePhase.SEALED||stopped)reject(ArchiveCode.ATTENTION)
        checkNotNull(seal).source.copy(expected=checkNotNull(seal).source.expected.copy())
    }
    internal fun sealedActual():Pair<PrivateContentProducer,PrivateContentSeal> = synchronized(lock){
        if(phase!=ArchivePrivatePhase.SEALED||stopped)reject(ArchiveCode.ATTENTION)
        checkNotNull(producer) to checkNotNull(seal)
    }
    internal fun sealedForTransfer():Pair<PrivateContentProducer,PrivateContentSeal> = synchronized(lock){
        if(managedSources.isNotEmpty())reject(ArchiveCode.ATTENTION)
        sealedActual()
    }
    internal fun reserveManagedSource():ArchiveManagedCopySource = synchronized(lock){
        val (original,seal)=sealedActual()
        if(managedSources.size>=32)reject(ArchiveCode.LIMIT)
        ArchiveManagedCopySource(this,original,seal,rawName).also{managedSources[it]=Unit}
    }
    private var failManagedSourcePublicationForTests=false
    internal fun managedSourcePublicationFaultForTests()=synchronized(lock){check(managedSources.isEmpty());failManagedSourcePublicationForTests=true}
    internal fun managedSourceSettled(actual:ArchiveManagedCopySource)=synchronized(lock){
        check(managedSources.remove(actual)!=null)
        if(failManagedSourcePublicationForTests)throw java.io.IOException("Controlled managed source index publication failure")
    }
    internal fun managedSourceFailed(actual:ArchiveManagedCopySource)=synchronized(lock){
        check(actual.belongsTo(this))
        managedSources[actual]=Unit // Restore SAME actual holder if index publication failed after removal.
        attention("Original managed source borrow remains unconfirmed")
    }
    override suspend fun prepareCopy(destination:Location,binding:DirectoryBinding):OperationRequest.Copy{
        val descendants=ArrayList<DirectoryIdentity>();val iterator=binding.descendants.iterator()
        while(iterator.hasNext()){if(descendants.size>=256)reject(ArchiveCode.LIMIT);descendants+=iterator.next().copy()}
        val owned=DirectoryBinding(binding.anchor.copy(),descendants.toList())
        if(destination is Location.Archive||owned.parent.location!=destination)reject(ArchiveCode.JOB_GUARANTEE_GAP)
        return OperationRequest.Copy(listOf(source()),destination,TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),
            expectedDestinationDirectory=owned) // Facts only; managed admission is separate.
    }
    override fun close(){if(synchronized(lock){phase==ArchivePrivatePhase.DISPOSED})return;abort();reject(ArchiveCode.ATTENTION)}
    override fun toString()="ArchivePrivateArtifact([actual private owner])"
}
