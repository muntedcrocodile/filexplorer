// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import android.content.Context
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import dev.muntedcrocodile.filexplorer.storage.PrivateIoMember
import java.util.IdentityHashMap

/** Requested-only Application singleton. A file-runtime reopen may register a distinct
 * actual issuer cohort; it never rebinds or closes an old source. This does NOT implement
 * the separate app root-lock/RuntimeRemotes ownership transfer required by H3M. */
class ApplicationHelperOwners private constructor(private val journals:HelperJournalProvider,
    private val ui:CoroutineDispatcher,private val applicationScope:CoroutineScope,
    private val channels:HelperOwnerChannelFactory) {
    constructor(context:Context,ui:CoroutineDispatcher,applicationScope:CoroutineScope):
        this(AndroidJournals(context),ui,applicationScope,HelperOwnerChannelFactory.production())
    private class Domain(val deployments:HelperDeploymentAuthority,val owner:SshHelperOwner)
    private val gate=Any();private var stopped=false;private val domains=IdentityHashMap<SshRouteAuthority,Domain>()
    private val budget=HelperOwnerBudget()
    fun domain(routes:SshRouteAuthority,deployments:HelperDeploymentAuthority):Outcome<SshHelperOwner> = synchronized(gate){
        if(stopped)return Outcome.Failed(Failure(FailureCode.DENIED,"Application helper admission stopped; original source custody retained"))
        domains[routes]?.let{return if(it.deployments===deployments)Outcome.Success(it.owner)else Outcome.Failed(Failure(FailureCode.CONFLICT,"Original helper deployment issuer cannot be replaced"))}
        if(domains.size>=4)return Outcome.Failed(Failure(FailureCode.IO,"Retained helper issuer cohort capacity"))
        val owner=SshHelperOwner(routes,deployments,journals,ui,applicationScope,budget,channels)
        domains[routes]=Domain(deployments,owner);Outcome.Success(owner)
    }
    fun storeCustody():HelperStoreCustody=journals.custody() // inspection only; never opens storage
    suspend fun inspectRecovery():TerminalRecoveryState = withContext(Dispatchers.IO){when(val loaded=journals.requested()){
        is Outcome.Failed->TerminalRecoveryState.Blocked("Private helper owner opening/root remains held; no reset")
        is Outcome.Success->{val snapshot=loaded.value.snapshot()
            if(snapshot.poisoned)TerminalRecoveryState.Blocked("Private helper journal uncertain; original records retained")
            else TerminalRecoveryState.Ready(snapshot.records.map{r->TerminalRecoveryRecord(r.key,r::class.simpleName?:"HELPER","historical-only",
                when(r){is HelperJournalRecord.Open->r.stage.name;is HelperJournalRecord.Directory->r.stage.name;is HelperJournalRecord.Namespace->r.value.phase.name;else->"METADATA"},
                (r as? HelperJournalRecord.Directory)?.finalBody?.substringBefore(',')?.takeIf{it in setOf("APPLIED","FAILED","CANCELLED","REJECTED")},
                (r as? HelperJournalRecord.Directory)?.consumed?:false)})
        }
    }
    }
    suspend fun shutdownDisposition():HelperShutdownDisposition {
        val owned=synchronized(gate){stopped=true;domains.values.map{it.owner}}
        val dispositions=owned.map{it.shutdownDisposition()}
        if(HelperShutdownDisposition.LocalRetirementUnconfirmed in dispositions)return HelperShutdownDisposition.LocalRetirementUnconfirmed
        if(HelperShutdownDisposition.HeldUnknown in dispositions)return HelperShutdownDisposition.HeldUnknown
        if(HelperShutdownDisposition.HeldLive in dispositions)return HelperShutdownDisposition.HeldLive
        return journals.closeDisposition()
    }
    companion object {
        /** Pure construction from an actual original member; capture the actual opening
         * BEFORE any helper store/metadata/descriptor effect. No Context/path fallback. */
        fun usingMember(member:PrivateIoMember,ui:CoroutineDispatcher,scope:CoroutineScope,
            retainOpening:(HelperMemberJournalOpening)->Unit):ApplicationHelperOwners {
            val opening=HelperMemberJournalOpening(HelperJournalModeClaims.process)
            retainOpening(opening) // outside all provider/store/route monitors
            return ApplicationHelperOwners(MemberJournals(member,opening),ui,scope,HelperOwnerChannelFactory.production())
        }
        internal fun fixture(root:Path,ui:CoroutineDispatcher,scope:CoroutineScope,channels:HelperOwnerChannelFactory,
            opening:HelperJournalOpeningOwner=HelperJournalOpeningOwner.fixture()):ApplicationHelperOwners=
            ApplicationHelperOwners(FixtureJournals(root,opening),ui,scope,channels)
    }
}
internal interface HelperJournalProvider {
    suspend fun requested():Outcome<HelperJournalStore>
    fun inherited():Boolean
    suspend fun closeDisposition():HelperShutdownDisposition
    fun custody():HelperStoreCustody
}
private abstract class SharedJournals:HelperJournalProvider {
    private val gate=Mutex();private var ready:Outcome<HelperJournalStore>?=null;private var closed=false
    @Volatile private var inherited=false
    protected abstract suspend fun openActual():Outcome<HelperJournalStore>
    protected open suspend fun closeUnpublished():HelperShutdownDisposition=HelperShutdownDisposition.ReleasedLocalReferences
    protected open suspend fun closeFailed():HelperShutdownDisposition=HelperShutdownDisposition.HeldUnknown
    override suspend fun requested():Outcome<HelperJournalStore> = withContext(NonCancellable+Dispatchers.IO){gate.withLock{
        ready?.let{return@withLock it}
        if(closed)return@withLock Outcome.Failed(Failure(FailureCode.DENIED,"Helper store admission stopped; no new opening"))
        openActual().also{result->
            if(result is Outcome.Success)inherited=result.value.snapshot().records.any{r->when(r){
                is HelperJournalRecord.Open->r.startMayHaveEffect||r.stage!=HelperStartStage.NO_SEND_REFUSED
                is HelperJournalRecord.Directory->!r.retired
                is HelperJournalRecord.Namespace->!r.retired&&r.value.phase!=NamespaceJournalPhase.SCOPE_RELEASED
                is HelperJournalRecord.InputWindow->r.pending.isNotEmpty()||r.firstUnknown!=null
                is HelperJournalRecord.Reference->r.count>0
                is HelperJournalRecord.Observation->false
            }}
            ready=result
        }
    }}
    override fun inherited()=inherited
    override suspend fun closeDisposition():HelperShutdownDisposition=withContext(NonCancellable+Dispatchers.IO){gate.withLock{
        closed=true // even an unused facade cannot later acquire storage after released shutdown
        when(val r=ready){null->closeUnpublished()
            is Outcome.Failed->closeFailed()
            is Outcome.Success->if(r.value.closeLocalLock()==HelperJournalCloseResult.ReleasedLocalLock)HelperShutdownDisposition.ReleasedLocalReferences else HelperShutdownDisposition.HeldUnknown}
    }}
}
private class MemberJournals(private val member:PrivateIoMember,private val opening:HelperMemberJournalOpening):SharedJournals(){
    private var attempted=false
    private var originalFailure:Throwable?=null
    override suspend fun openActual():Outcome<HelperJournalStore> {
        if(attempted)return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original native helper opening remains held; no replay"))
        attempted=true
        try{return Outcome.Success(MemberHelperJournal.openOwned(member,opening){})}
        catch(original:CancellationException){originalFailure=original;throw original}
        catch(original:Throwable){originalFailure=original;return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original native helper journal opening remains held"))}
    }
    override suspend fun closeUnpublished()=opening.closeAndJoin()
    override suspend fun closeFailed()=opening.closeAndJoin()
    override fun custody():HelperStoreCustody {
        val facts=opening.snapshot()
        return HelperStoreCustody(false,listOf(HelperStoreOpening(facts.identity,facts.retainedResources+if(facts.ownerRetained)1 else 0,
            facts.uncertainResources,facts.hasPrimaryFailure,facts.published,facts.phase!="CLOSED")))
    }
}
private class AndroidJournals(context:Context):SharedJournals(){
    // Actual opening owner is strongly retained BEFORE Android root/FS preparation.
    private val openings=HelperJournalOpeningOwner.application()
    private val android=AndroidHelperJournal(context,openings)
    override suspend fun openActual()=android.requestedOpen()
    override fun custody()=storeFacts(android.rootPreparationHeld(),openings)
}
private class FixtureJournals(private val root:Path,private val openings:HelperJournalOpeningOwner):SharedJournals(){
    override fun custody()=storeFacts(false,openings)
    override suspend fun openActual():Outcome<HelperJournalStore> =when(val r=openings.open(root)){
        is HelperJournalOpenResult.Ready->Outcome.Success(r.journal)
        is HelperJournalOpenResult.Held->Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Owned fixture opening held"))
        is HelperJournalOpenResult.RefusedNoAllocation->Outcome.Failed(Failure(FailureCode.IO,"Owned fixture opening capacity"))
    }
}
/** Sanitized inspection; no root path, Throwable, descriptor or reset/close authority. */
data class HelperStoreOpening(val identity:Long,val actualResources:Int,val unconfirmed:Int,
    val hasPrimaryFailure:Boolean,val published:Boolean,val logicalHeld:Boolean)
class HelperStoreCustody internal constructor(val rootPreparationHeld:Boolean,openings:List<HelperStoreOpening>){
    val openings:List<HelperStoreOpening> = java.util.Collections.unmodifiableList(openings.toList())
}
private fun storeFacts(rootHeld:Boolean,openings:HelperJournalOpeningOwner)=HelperStoreCustody(rootHeld,
    openings.inspection().map{HelperStoreOpening(it.identity,it.actualResources,it.unconfirmed,it.hasPrimaryFailure,it.published,it.logicalHeld)})
/** One global in-process bound across actual issuer cohorts. Tokens are private objects,
 * not identities supplied by callers. No callback/IO under this monitor. */
internal class HelperOwnerBudget {
    private val gate=Any();private val contexts=IdentityHashMap<Any,Any>();private var items=0;private var bytes=0
    fun reserveContext():Any?=synchronized(gate){if(contexts.size>=8)null else Any().also{contexts[it]=it}}
    fun releaseContext(token:Any)=synchronized(gate){check(contexts.remove(token)===token)}
    fun reserveIntent():Boolean=synchronized(gate){if(items>=128)false else{items++;true}}
    fun addBytes(n:Int):Boolean=synchronized(gate){if(n<0||n>2*1024*1024-bytes)false else{bytes+=n;true}}
    fun releaseBytes(n:Int)=synchronized(gate){check(n in 0..bytes);bytes-=n}
    fun releaseIntent()=synchronized(gate){check(items>0);items--}
}
