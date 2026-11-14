// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.NegativeRetirementContext
import dev.muntedcrocodile.filexplorer.core.negativeRetirementContext
import dev.muntedcrocodile.filexplorer.terminal.strictUtf8
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private val custodianEpochDependency=ThreadLocal<CustodianJournalEpoch?>()
/** Negative only; empty is never independent-work/closure/admission proof. */
fun hasCustodianJournalEpochRetirementDependencyOnCurrentThread():Boolean=custodianEpochDependency.get()!=null
private class CustodianEpochDependency(val original:CustodianJournalEpoch):
    AbstractCoroutineContextElement(Key),ThreadContextElement<CustodianJournalEpoch?>,NegativeRetirementContext {
    companion object Key:CoroutineContext.Key<CustodianEpochDependency>
    override fun updateThreadContext(context:CoroutineContext)=custodianEpochDependency.get().also{custodianEpochDependency.set(original)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:CustodianJournalEpoch?){custodianEpochDependency.set(oldState)}
}
/** Exact current-process durable metadata knowledge only. Not source/controller,
 * raw-input permission, Native SAFE, witness, mapped lease or remote retirement. */
internal class CustodianDurableInputEpoch private constructor() {
    internal companion object {fun committed()=CustodianDurableInputEpoch()}
}
internal data class CustodianEpochFacts(val attempted:Boolean,val taskCaptured:Boolean,val producerJoined:Boolean,
    val durableEpochKnown:Boolean,val receiverUnknown:Boolean,val failed:Boolean,val committedRevision:Long?)

/** NEW unselected journal bridge. Only the closed set of actual HelperJournalStore
 * implementations can participate. Pure original capture precedes UUID/task/FS.
 * No public boolean, journal interface, snapshot/revision/hash or serialized record
 * can issue/reconstruct the private committed epoch stored in THIS actual row.
 */
internal class CustodianJournalEpoch private constructor(private val store:HelperJournalStore,
    private val endpoint:String,private val policy:ByteArray) {
    companion object {
        fun capture(store:HelperJournalStore,endpoint:String,policy:ByteArray,retain:(CustodianJournalEpoch)->Unit):CustodianJournalEpoch {
            require(endpoint.isNotEmpty());strictUtf8(endpoint,256)
            require(policy.size==16);val owned=policy.copyOf();require(owned.any{it!=0.toByte()})
            val actual=CustodianJournalEpoch(store,endpoint,owned)
            actual.onThread {
                try{retain(actual)}catch(primary:Throwable){synchronized(actual.lock){actual.receiverUnknown=true;actual.primary=primary};throw primary}
            }
            return actual
        }
    }
    private val lock=Any()
    private val constructing=MutableStateFlow(false)
    private var attempted=false
    private var scope:CompletableJob?=null
    private var task:Deferred<CustodianDurableInputEpoch>?=null
    private var epoch:CustodianDurableInputEpoch?=null
    private var committedRecord:HelperJournalRecord.Open?=null
    private var revision:Long?=null
    private var primary:Throwable?=null
    private var receiverUnknown=false
    private var constructionUnknown=false
    private var producerJoined=false
    private fun <T> onThread(action:()->T):T {
        val previous=custodianEpochDependency.get();custodianEpochDependency.set(this)
        try{return action()}finally{custodianEpochDependency.set(previous)}
    }
    private suspend fun dependency()=hasCustodianJournalEpochRetirementDependencyOnCurrentThread()||
        currentCoroutineContext()[CustodianEpochDependency]!=null
    fun inspect()=synchronized(lock){CustodianEpochFacts(attempted,task!=null,producerJoined,epoch!=null,receiverUnknown,primary!=null,revision)}
    fun originalFailure():Throwable?=synchronized(lock){primary}
    /** Actual result knowledge, including lost caller delivery. No new write/replay. */
    fun retainedEpoch():CustodianDurableInputEpoch=synchronized(lock){epoch?:throw IOException("No actual committed custodian epoch")}
    fun verifyCommittedEpoch(actual:CustodianDurableInputEpoch) {
        synchronized(lock){if(epoch!==actual||committedRecord==null||revision==null)throw IOException("Foreign or uncommitted custodian epoch")}
    }
    /** Exactly one actual task/transaction. START and input-may-occur are a SINGLE
     * conservative durable record BEFORE any future client/source/CPR/input effect.
     * This does not start a client, source or native helper automatically.
     */
    suspend fun persistBeforeStart(retain:(CustodianDurableInputEpoch)->Unit):CustodianDurableInputEpoch {
        if(dependency())throw IOException("Custodian epoch producer reentry refused")
        val negatives=currentCoroutineContext().negativeRetirementContext()
        synchronized(lock){
            if(attempted||receiverUnknown)throw IOException("Custodian epoch original attempt held")
            attempted=true;constructing.value=true
        }
        val captured=try{onThread {
            val job=SupervisorJob();synchronized(lock){scope=job}
            CoroutineScope(job+Dispatchers.IO).async(negatives+CustodianEpochDependency(this),start=CoroutineStart.LAZY){
                try{
                    currentCoroutineContext().ensureActive()
                    if(!store.allowsNewControl())throw IOException("Original helper journal unavailable")
                    val record=HelperJournalRecord.Open(HelperIdentity(UUID.randomUUID().toString(),UUID.randomUUID().toString()),
                        endpoint,policy.joinToString(""){"%02x".format(it.toInt() and 255)},1,HelperStartStage.START_MAY_HAVE_EFFECT,
                        startMayHaveEffect=true,inputMayOccur=true)
                    val result=store.transact(store.snapshot().revision,record) // actual FS; no actor monitor/caller callback held
                    val committed=result as? HelperPersistResult.Committed?:throw IOException("Custodian durable epoch not acknowledged")
                    val actual=CustodianDurableInputEpoch.committed()
                    synchronized(lock){committedRecord=record;revision=committed.revision;epoch=actual}
                    // Actual committed result is retained BEFORE foreign callback/delivery.
                    try{retain(actual)}catch(failure:Throwable){synchronized(lock){receiverUnknown=true};throw failure}
                    actual
                }catch(failure:Throwable){synchronized(lock){if(primary==null)primary=failure};throw failure}
            }.also{actual->
                synchronized(lock){task=actual}
                actual.invokeOnCompletion{job.complete()}
            }
        }}catch(failure:Throwable){synchronized(lock){constructionUnknown=true;if(primary==null)primary=failure};throw failure}
        finally{constructing.value=false}
        captured.start()
        try{return captured.await()}
        catch(failure:CancellationException){
            synchronized(lock){if(primary==null)primary=failure}
            captured.cancel(failure) // SAME actual task, outside all monitors
            throw failure
        }
    }
    /** Observes original task+scope; never writes, creates a token, closes the
     * actual store, replays an epoch or reuses old producer negatives in cleanup. */
    suspend fun joinProducer():Boolean {
        if(dependency())return false
        constructing.first{!it}
        val actual=synchronized(lock){task}?:return false
        actual.join()
        val original=synchronized(lock){scope}?:return false
        original.join()
        return synchronized(lock){
            if(constructionUnknown)false else {producerJoined=true;true}
        }
    }
    /** Private original commit + actual joins + healthy SAME journal are required
     * for the future explicit startup operation. This method itself starts nothing
     * and grants no route/deployment/source/PTY/controller authority.
     */
    fun requireBeforeNewSource(actual:CustodianDurableInputEpoch) {
        verifyCommittedEpoch(actual)
        synchronized(lock){if(!producerJoined||receiverUnknown||constructionUnknown||primary!=null)throw IOException("Custodian epoch producer/publication held")}
        if(!store.allowsNewControl())throw IOException("Original helper journal poisoned or closed")
    }
}
