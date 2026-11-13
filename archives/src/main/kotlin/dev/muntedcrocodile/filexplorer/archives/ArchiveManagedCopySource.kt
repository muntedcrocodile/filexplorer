package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*

enum class ArchiveManagedSourceState { OPENING, READY, CLOSED, CLOSE_FAILED }
class ArchiveManagedSourceSnapshot internal constructor(val state:ArchiveManagedSourceState,val openingTaskRunning:Boolean)

/** Current-process acknowledgement from the exact original private source scope.
 * It grants no read, job, retry, adoption, discard or durable catalog authority. */
class ArchiveManagedSourceSettlement private constructor(private val source:ArchiveManagedCopySource) {
    companion object { internal fun issued(source:ArchiveManagedCopySource)=ArchiveManagedSourceSettlement(source) }
    internal fun belongsTo(actual:ArchiveManagedCopySource)=source===actual
    override fun toString()="ArchiveManagedSourceSettlement([actual original scope])"
}

/** Scoped actual original-producer borrow. Metadata alone grants nothing. Root
 * compares original size/SHA with its actual managed preparation; this holder does
 * not attest a managed result, job, discard or durable acknowledgement. */
class ArchiveManagedCopySource internal constructor(private val owner:ArchivePrivateArtifact,
    private val producer:PrivateContentProducer,seal:PrivateContentSeal,val rawName:String) {
    val request=StrictReadRequest(seal.source.copy(expected=seal.source.expected.copy()),Math.addExact(seal.sizeBytes,1)).owned()
    val sizeBytes:Long=seal.sizeBytes
    val sha256:String=seal.sha256
    private val lock=Any();private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private var state=ArchiveManagedSourceState.OPENING;private var enteredIssuer=false
    private var opening:Deferred<Unit>?=null;private var grant:PrivateReadAdmission?=null
    private var confirmedSettlement:ArchiveManagedSourceSettlement?=null
    /** Available only during the original held scope. A saved reference is still
     * revoked/settled by the actual Native issuer when that scope ends. */
    val admission:PrivateReadAdmission get()=synchronized(lock){check(state==ArchiveManagedSourceState.READY);checkNotNull(grant)}
    fun snapshot()=synchronized(lock){ArchiveManagedSourceSnapshot(state,opening?.isCompleted==false)}
    /** Pure exact-issuer lookup, available after lost/cancelled delivery too.
     * CLOSED facts or an untouched pre-opening reservation cannot issue it. */
    fun settlement():Outcome<ArchiveManagedSourceSettlement> = synchronized(lock){
        confirmedSettlement?.let{Outcome.Success(it)}
            ?:Outcome.Failed(Failure(FailureCode.CONFLICT,"Original issued source scope has no confirmed settlement"))
    }
    fun verifiesSettlement(actual:ArchiveManagedSourceSettlement):Outcome<Unit> = synchronized(lock){
        if(state==ArchiveManagedSourceState.CLOSED&&confirmedSettlement===actual&&actual.belongsTo(this))Outcome.Success(Unit)
        else Outcome.Failed(Failure(FailureCode.CONFLICT,"Foreign or unconfirmed original source settlement"))
    }
    private suspend fun open(){
        val negative=currentCoroutineContext().negativeRetirementContext()+ArchiveProducerContext.issued()
        val actual=synchronized(lock){check(opening==null)
            scope.async(negative,start=CoroutineStart.LAZY){
                currentCoroutineContext().ensureActive();synchronized(lock){enteredIssuer=true}
                val original=producer.borrowReadAdmission(request.maxObservedBytes)
                // SAME returned capability retained before query/await delivery.
                synchronized(lock){grant=original;state=ArchiveManagedSourceState.READY}
            }.also{opening=it}
        }
        actual.start();actual.await()
    }
    internal suspend fun <T> use(retain:(ArchiveManagedCopySource)->Unit,action:suspend(ArchiveManagedCopySource)->T):T {
        var primary:Throwable?=null;val answer:T
        try{
            answer=withContext(ArchiveProducerContext.issued()){
                currentCoroutineContext().ensureActive();retain(this@ArchiveManagedCopySource) // Before metadata/issuer/task acquisition.
                open();currentCoroutineContext().ensureActive();action(this@ArchiveManagedCopySource)
            }
        }catch(error:Throwable){primary=error;throw error}
        finally{
            val closed=try{withContext(NonCancellable){withContext(Dispatchers.IO+ArchiveProducerContext.issued()){settle()}}}catch(_:Throwable){failed()}
            if(closed is Outcome.Failed){
                val secondary=ContentCloseException(closed.failure)
                if(primary==null)throw secondary else primary.addSuppressed(secondary)
            }
        }
        currentCoroutineContext().ensureActive()
        return answer
    }
    internal fun belongsTo(actual:ArchivePrivateArtifact)=owner===actual
    private suspend fun settle():Outcome<Unit>{
        synchronized(lock){
            if(state==ArchiveManagedSourceState.CLOSED)return Outcome.Success(Unit)
            if(state==ArchiveManagedSourceState.CLOSE_FAILED)return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original archive private source borrow remains held"))
        }
        val actual=synchronized(lock){opening}
        try{
            actual?.cancel();actual?.join()
            val original=synchronized(lock){grant}
            if(original!=null){
                when(val result=producer.settleBorrowedAdmission(original)){
                    is Outcome.Failed->return failed()
                    is Outcome.Success->Unit
                }
            }else if(synchronized(lock){enteredIssuer})return failed() // Entered issuer with unknown return is never "unused".
            scope.cancel();scope.coroutineContext[Job]!!.join()
            synchronized(lock){state=ArchiveManagedSourceState.CLOSED}
            owner.managedSourceSettled(this) // Only after actual opening/reader/registry settlement.
            // Last: owner index publication must succeed before any acknowledgement
            // can escape, and only a genuinely issued grant can have this receipt.
            if(original!=null)synchronized(lock){confirmedSettlement=ArchiveManagedSourceSettlement.issued(this)}
            return Outcome.Success(Unit)
        }catch(_:Throwable){return failed()}
    }
    private fun failed():Outcome.Failed{
        synchronized(lock){state=ArchiveManagedSourceState.CLOSE_FAILED;confirmedSettlement=null}
        owner.managedSourceFailed(this)
        return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original archive private source borrow remains held"))
    }
    override fun toString()="ArchiveManagedCopySource([actual scoped private borrow])"
}
