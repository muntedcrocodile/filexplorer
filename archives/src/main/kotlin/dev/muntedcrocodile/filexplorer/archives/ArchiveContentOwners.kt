package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

enum class ArchiveContentPhase { RESERVED, OPENING, OPEN, CLOSING, CLOSED, ATTENTION }
data class ArchiveContentCustodyFact(val id:String,val phase:ArchiveContentPhase,
    val actualTaskRunning:Boolean,val outputCaptured:Boolean,val inputCaptured:Boolean,
    val inputOpeningStarted:Boolean,val outputOpeningStarted:Boolean)
class ArchiveContentCustodySnapshot internal constructor(entries:List<ArchiveContentCustodyFact>,val truncated:Boolean){
    val entries:List<ArchiveContentCustodyFact> = Collections.unmodifiableList(ArrayList(entries))
}

/** Process-owned actual composites. Facts expose no locations, grants or capabilities.
 * Unknown opening/closure never evicts; successful actual composite release reclaims a
 * slot. This is not private-file admission: the actual producer/backend must grant it. */
internal class ArchiveContentOwners {
    private val lock=Any()
    private val owners=LinkedHashSet<Owner>()
    private var stopped=false
    fun reserve():Owner=synchronized(lock){
        if(stopped)reject(ArchiveCode.CLOSED)
        if(owners.size>=64)reject(ArchiveCode.LIMIT)
        Owner().also{owners+=it}
    }
    fun stop(){val actuals=synchronized(lock){stopped=true;owners.toList()};actuals.forEach{it.abort()}}
    fun requireQuiescent(){synchronized(lock){if(owners.isNotEmpty())reject(ArchiveCode.UNSUPPORTED)}}
    fun inspect(limit:Int):Outcome<ArchiveContentCustodySnapshot>{
        if(limit !in 1..1000)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid archive custody limit"))
        val selected=synchronized(lock){val result=ArrayList<Owner>();val it=owners.iterator();while(it.hasNext()&&result.size<=limit)result+=it.next();result}
        return Outcome.Success(ArchiveContentCustodySnapshot(selected.take(limit).map{it.fact()},selected.size>limit))
    }
    private class Operation:AbstractCoroutineContextElement(Key),NegativeRetirementContext{
        companion object Key:CoroutineContext.Key<Operation>
    }
    internal inner class Owner {
        private val state=Any()
        private val calls=Mutex()
        private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        private val id=UUID.randomUUID().toString()
        private var phase=ArchiveContentPhase.RESERVED
        private var stopped=false
        private var task:Deferred<*>?=null
        private var inputStarted=false;private var outputStarted=false
        private var output:Any?=null;private var releaseOutput:(suspend()->Outcome<Unit>)?=null
        private var input:Any?=null;private var abortInput:(()->Unit)?=null
        private var releaseInput:(suspend()->Outcome<Unit>)?=null
        private var inputCloseAttempted=false;private var outputCloseAttempted=false;private var inputSignalAttempted=false
        private var failure:Failure?=null
        fun isClosed()=synchronized(state){phase==ArchiveContentPhase.CLOSED}
        fun fact()=synchronized(state){ArchiveContentCustodyFact(id,phase,task?.isCompleted==false,output!=null,input!=null,inputStarted,outputStarted)}
        private fun failed(message:String):Outcome.Failed=synchronized(state){
            if(failure==null)failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,message)
            phase=ArchiveContentPhase.ATTENTION;Outcome.Failed(failure!!)
        }
        fun outputOpeningStarted()=synchronized(state){check(output==null&&!stopped);outputStarted=true;phase=ArchiveContentPhase.OPENING}
        /** Trusted actual factory callback, before CREATE/acquisition/delivery. An equal
         * path or a caller receipt cannot replace this concrete object/issuer closure. */
        fun captureOutput(actual:Any,releaseActual:suspend()->Outcome<Unit>)=synchronized(state){
            check(outputStarted&&output==null);output=actual;releaseOutput=releaseActual
        }
        fun inputOpeningStarted()=synchronized(state){check(!inputStarted&&!stopped);inputStarted=true;phase=ArchiveContentPhase.OPENING}
        fun captureInput(actual:ContentReader){
            val owned=actual as? AsyncContentClose
            synchronized(state){
                check(inputStarted&&input==null);input=actual
                abortInput=owned?.let{{it.abort()}}
                releaseInput=if(owned!=null){{owned.closeAndJoin()}}else{{
                    // One real legacy close may settle a resource, but conveys no typed
                    // owned retirement. Keep this original input and output UNKNOWN.
                    actual.close()
                    Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Legacy input has no actual typed retirement"))
                }}
            }
            if(synchronized(state){stopped})signalInputOnce()
        }
        fun captureStrict(actual:OwnedStrictRead,settleActual:suspend()->Outcome<Unit> = {actual.closeAndJoin()}){
            synchronized(state){
                check(inputStarted&&input==null);input=actual
                abortInput={actual.abort()};releaseInput=settleActual
            }
            val original=try{actual.snapshot().also{check(it.id==actual.id)}}catch(primary:Throwable){
                failed("Actual strict input metadata remains unconfirmed");throw primary
            }
            synchronized(state){
                releaseInput={
                    when(val closed=settleActual()){
                        is Outcome.Failed->closed
                        is Outcome.Success->{val after=actual.snapshot()
                            if(after.id==original.id&&after.request==original.request&&after.state==StrictReadState.CLOSED)Outcome.Success(Unit)
                            else Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual strict input settlement changed"))}
                    }
                }
            }
            if(synchronized(state){stopped})signalInputOnce()
        }
        fun opened()=synchronized(state){check(!stopped&&input!=null&&output!=null);phase=ArchiveContentPhase.OPEN}
        suspend fun <T> call(action:suspend()->T):T=calls.withLock{
            currentCoroutineContext().ensureActive()
            val negative=currentCoroutineContext().negativeRetirementContext()+Operation()
            val actual=synchronized(state){
                check(!stopped)
                scope.async(context=negative,start=CoroutineStart.LAZY){synchronized(state){check(!stopped)};action()}.also{task=it}
            }
            try{actual.start();actual.await()}
            catch(cancel:CancellationException){abort();throw cancel}
            finally{withContext(NonCancellable){actual.join()};synchronized(state){if(task===actual)task=null}}
        }
        private fun signalInputOnce(){
            val signal=synchronized(state){if(input==null||inputSignalAttempted)null else{inputSignalAttempted=true;abortInput}}
            try{signal?.invoke()}catch(_:Throwable){failed("Actual archive input stop remains unconfirmed")}
        }
        fun abort()=requestStop(cancelActual=true)
        private fun requestStop(cancelActual:Boolean){
            val actual=synchronized(state){
                stopped=true
                if(phase !in setOf(ArchiveContentPhase.CLOSED,ArchiveContentPhase.ATTENTION))phase=ArchiveContentPhase.CLOSING
                task
            }
            signalInputOnce()
            if(cancelActual)actual?.cancel() // Registered original task; requests are not join receipts.
        }
        suspend fun closeAndJoin():Outcome<Unit>{
            // A conservative negative-only refusal, before NC/mutex. Native producer
            // freeze also receives this marker and cannot join its own dependency.
            if(currentCoroutineContext().fold(false){found,element->found||element is NegativeRetirementContext}){
                requestStop(cancelActual=false)
                return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Owned operation cannot join archive dependencies"))
            }
            abort()
            return withContext(NonCancellable+Dispatchers.IO){calls.withLock{
                if(synchronized(state){phase==ArchiveContentPhase.CLOSED})return@withLock Outcome.Success(Unit)
                synchronized(state){task}?.join()
                if(synchronized(state){inputStarted&&input==null})return@withLock failed("Actual archive input opening remains unknown")
                val closeInput=synchronized(state){if(inputCloseAttempted)null else{inputCloseAttempted=true;releaseInput}}
                if(closeInput!=null)try{when(val result=closeInput()){
                    is Outcome.Failed->return@withLock failed("Actual archive input retirement remains unconfirmed")
                    is Outcome.Success->Unit
                }}catch(_:Throwable){return@withLock failed("Actual archive input retirement remains unconfirmed")}
                // Still settle a known independent input after a failed stop signal,
                // but never let that later success repair uncertainty or delete output.
                synchronized(state){failure}?.let{return@withLock Outcome.Failed(it)}
                if(synchronized(state){outputStarted&&output==null})return@withLock failed("Actual archive output opening remains unknown")
                val closeOutput=synchronized(state){if(outputCloseAttempted)null else{outputCloseAttempted=true;releaseOutput}}
                if(closeOutput!=null)try{when(val result=closeOutput()){
                    is Outcome.Failed->return@withLock failed("Actual archive output disposition remains unconfirmed")
                    is Outcome.Success->Unit
                }}catch(_:Throwable){return@withLock failed("Actual archive output disposition remains unconfirmed")}
                scope.cancel();scope.coroutineContext[Job]!!.join()
                synchronized(state){phase=ArchiveContentPhase.CLOSED}
                synchronized(lock){owners.remove(this@Owner)}
                Outcome.Success(Unit)
            }}
        }
    }
}
