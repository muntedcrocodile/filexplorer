package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.terminal.ssh.ApplicationHelperOwners
import dev.muntedcrocodile.filexplorer.terminal.ssh.HelperMemberJournalOpening
import dev.muntedcrocodile.filexplorer.terminal.ssh.HelperMemberJournalFacts
import dev.muntedcrocodile.filexplorer.terminal.ssh.HelperShutdownDisposition
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import java.util.IdentityHashMap
import java.util.UUID

/** Facts only: no path, descriptor, credentials, reconstructed facade or release authority. */
data class InfrastructureSnapshot(val phase:String,val generations:Int,val root:RuntimeRootOpeningSnapshot?,
    val connections:RuntimeConnectionsOpeningSnapshot?,val privateIo:PrivateIoGateSnapshot?)

/** SAME Application infrastructure across file policy generations. Construction is IO-free.
 * A generation borrows actual service membership, never an equal-path/new-root substitute.
 * Failed/unknown resources remain reachable here even if no generation was delivered. */
internal class ApplicationInfrastructure(
    private val rootSource:()->Path,
    private val keys:CredentialKeys,
    private val connectionFactory:suspend(ConnectionsOwner,Path,CredentialKeys)->ConnectionsOwnedOpen = {o,p,k->o.open(p,k)},
    private val remoteFactory:(Connections)->RuntimeRemotes = {RuntimeRemotes.canonical(it)},
    private val privateIoRoot:(()->Path)?=null,
    private val androidContext:ApplicationPrivateContext?=null,
    private val archiveInputPreparedObserver:((String)->Unit)?=null) {
    /** Fixed-construction diagnostic callback, default absent. Called only AFTER the
     * actual original prepared capability is retained, outside all owner monitors. */
    internal fun archiveInputPrepared(id:String){archiveInputPreparedObserver?.invoke(id)}
    internal class Generation internal constructor(internal val owner:ApplicationInfrastructure) {
        internal var serviceLease:ConnectionServiceLease?=null
        internal var releasing=false
    }
    internal class Borrow internal constructor(val generation:Generation,val root:PrivateRuntimeRoot,
        val connections:Connections,val remotes:RuntimeRemotes,val privateDirectories:Map<String,PrivateIoMember>)
    private val serial=Mutex();private val monitor=Any()
    private val generations=IdentityHashMap<Generation,Generation>()
    private val issuedBorrows=IdentityHashMap<Generation,Borrow>()
    private val connectionOwner=ConnectionsOwner()
    private val helperScope=CoroutineScope(SupervisorJob()+Dispatchers.IO+ApplicationHelperOperation())
    private var helpers:ApplicationHelperOwners?=null
    private var terminals:ApplicationTerminals?=null
    @Volatile private var terminalOpening:dev.muntedcrocodile.filexplorer.terminal.TerminalPrivateStoreOpening?=null
    fun terminalOpeningSnapshot()=terminalOpening?.snapshot()
    @Volatile private var helperOpening:HelperMemberJournalOpening?=null
    internal val residentJobs=ApplicationResidentJobs(this)
    internal val residentWorkspace=ApplicationWorkspaceStore(this)
    internal val residentDrafts=ApplicationDraftStore(this)
    internal val residentArchives=ApplicationArchiveStore(this)
    private val identity=UUID.randomUUID().toString()
    @Volatile private var phase="NEW"
    @Volatile private var rootOpening:RuntimeRootOpening?=null
    @Volatile private var gateOpening:PrivateIoGateOpening?=null
    private var root:PrivateRuntimeRoot?=null
    private var service:Connections?=null
    private var appLease:ConnectionServiceLease?=null
    private var remotes:RuntimeRemotes?=null
    private var gate:PrivateIoGate?=null
    private var member:PrivateIoMember?=null
    private var runtimeMember:PrivateIoMember?=null
    private var rootProbe:PrivateIoProbeOpening?=null
    private val privateDirectories=linkedMapOf<String,PrivateIoMember>()
    private var connectionBinding:PrivateIoStoreBinding?=null
    private var privateLocal:ApplicationPrivateLocal?=null
    private var privateBootstrap:ApplicationPrivateLocal.Bootstrap?=null
    private var evidence:LocalStrictEvidenceContext?=null
    private var evidenceOpening:PrivateIoEvidenceOpening?=null
    private enum class FinalStage { TERMINALS, ARCHIVE_ADMISSION, WORK, ARCHIVES, REMOTE_IO, EFFECTS, REMOTES, JOBS, STORES, HELPERS, CONNECTIONS, GATE, ROOT, DONE }
    private var finalStage=FinalStage.TERMINALS
    fun contextSnapshot():ApplicationPrivateContextSnapshot?=androidContext?.snapshot()
    fun snapshot()=InfrastructureSnapshot(phase,synchronized(monitor){generations.size},rootOpening?.snapshot(),
        RuntimeConnectionsOpeningSnapshot(identity,connectionOwner.inspect()),gateOpening?.snapshot())
    /** Pure actual-member check used only by this assembler's owner; borrow rechecks atomically. */
    internal fun permitsBorrow():Boolean=synchronized(monitor){phase=="OPEN"&&generations.isEmpty()}
    suspend fun borrow(retain:(Generation)->Unit):Borrow {
      var original:CancellationException?=null
      try{return withContext(Dispatchers.IO){try{serial.withLock{
        if(phase=="NEW")openActual()
        check(phase=="OPEN") {"Original infrastructure is retained/unavailable"}
        val token=synchronized(monitor){check(generations.isEmpty());Generation(this@ApplicationInfrastructure).also{generations[it]=it}}
        // Capture actual generation BEFORE supplier/lease work or cancellable return delivery.
        retain(token)
        when(val acquired=connectionOwner.retain(checkNotNull(appLease))){
            is ConnectionResult.Success->token.serviceLease=acquired.value
            is ConnectionResult.Failed->throw RuntimeUnavailable()
        }
        Borrow(token,checkNotNull(root),checkNotNull(service),checkNotNull(remotes),java.util.Collections.unmodifiableMap(LinkedHashMap(privateDirectories))).also{actual->
            synchronized(monitor){check(generations[token]===token&&issuedBorrows.put(token,actual)==null)}
        }
      }}catch(cancel:CancellationException){original=cancel;throw cancel}}}
      catch(cancel:CancellationException){throw original?:cancel}
    }
    private suspend fun openActual() {
        phase="OPENING"
        try{
            // Native opening is retained before native/proc/FS; root metadata protection is
            // enrolled before root/store ordinary IO. DENY_ALL remains until full graph seal.
            val actualAndroid=androidContext
            if(actualAndroid!=null){
                check(privateIoRoot==null)
                gate=PrivateIoGate.open{actual->gateOpening=actual}
                member=actualAndroid.enroll(checkNotNull(gate))
            }else privateIoRoot?.let{source->
                gate=PrivateIoGate.open{actual->gateOpening=actual}
                member=gate!!.enrollRoot(source()){actual->member=actual}
            }
            if(gate!=null){
                evidence=checkNotNull(gate).initializeEvidence{actual->check(evidenceOpening==null);evidenceOpening=actual}
                privateLocal=ApplicationPrivateLocal(this,checkNotNull(gate),checkNotNull(evidence))
                helpers=ApplicationHelperOwners.usingMember(checkNotNull(member),Dispatchers.Main.immediate,helperScope){actual->
                    check(helperOpening==null);helperOpening=actual // BEFORE helper FS/lock acquisition
                }
            }
            val parentMember=member
            if(parentMember==null)root=PrivateRuntimeRoot.open(rootSource){actual->rootOpening=actual}
            else{
                // Original logical path is a navigation hint only. All metadata/bytes and
                // root owner acquisition use SAME held actual member; no Path fallback.
                val hint=rootSource();val name=hint.fileName.toString()
                val prior=parentMember.probe(name){actual->rootProbe=actual}
                val selected=parentMember.child(name,prior==PrivateIoProbe.Missing){actual->runtimeMember=actual}
                root=PrivateRuntimeRoot.openPrivate({hint},selected,parentMember,prior==PrivateIoProbe.Missing){actual->rootOpening=actual}
                checkNotNull(gate).validateStoreBinding(checkNotNull(root!!.binding),checkNotNull(root))
                privateDirectories.putAll(root!!.privateDirectories)
            }
            if(actualAndroid!=null){
                terminals=actualAndroid.bindTerminals(checkNotNull(gate),checkNotNull(member),checkNotNull(root!!.binding),checkNotNull(root)){actual->
                    check(terminalOpening==null);terminalOpening=actual
                }
            }
            val connectionMember=privateDirectories["connections"]
            val opened=if(connectionMember==null)connectionFactory(connectionOwner,root!!.directory("connections"),keys)
                else connectionOwner.open(connectionMember,root!!.directory("connections"),keys)
            when(opened){
                is ConnectionsOwnedOpen.Ready->{service=opened.service;appLease=opened.lease}
                is ConnectionsOwnedOpen.Held,is ConnectionsOwnedOpen.Refused->throw RuntimeUnavailable()
            }
            if(connectionMember!=null){
                connectionBinding=when(val binding=checkNotNull(service).privateIoBinding()){
                    is ConnectionResult.Success->binding.value
                    is ConnectionResult.Failed->throw RuntimeUnavailable()
                }
                checkNotNull(gate).validateStoreBinding(checkNotNull(connectionBinding),checkNotNull(service))
            }
            remotes=remoteFactory(checkNotNull(service))
            phase="OPEN"
        }catch(primary:Throwable){phase="HELD_OPENING";throw primary}
    }
    /** Called only after SAME generation's consumers/jobs/owned IO have joined. No helper,
     * route, prepared supplier or root is closed by a file-policy generation release. */
    suspend fun release(actual:Generation)=withContext(NonCancellable+Dispatchers.IO){serial.withLock{
        residentJobs.requireGenerationReleased(actual)
        residentWorkspace.requireGenerationReleased(actual)
        residentDrafts.requireGenerationReleased(actual)
        residentArchives.requireGenerationReleased(actual)
        synchronized(monitor){check(actual.owner===this@ApplicationInfrastructure&&generations[actual]===actual&&!actual.releasing);actual.releasing=true}
        try{
            val lease=actual.serviceLease
            if(lease!=null)when(connectionOwner.release(lease)){
                ConnectionServiceRelease.ReleasedReference->actual.serviceLease=null
                else->throw RuntimeUnavailable() // Application's original reference must survive.
            }
            synchronized(monitor){check(generations.remove(actual)===actual);issuedBorrows.remove(actual)}
        }catch(primary:Throwable){phase="HELD_GENERATION";throw primary}
    }}
    fun helperOpeningSnapshot():HelperMemberJournalFacts?=helperOpening?.snapshot()
    internal fun helpers(actual:Generation):ApplicationHelperOwners {
        verifyGeneration(actual)
        return checkNotNull(helpers){"Original native helper infrastructure is unavailable"}
    }
    internal fun verifyBorrow(actual:Borrow)=synchronized(monitor){
        val generation=actual.generation
        check(generation.owner===this&&generations[generation]===generation&&!generation.releasing&&phase=="OPEN"&&issuedBorrows[generation]===actual)
    }
    internal fun verifyGeneration(actual:Generation)=synchronized(monitor){
        check(actual.owner===this&&generations[actual]===actual&&!actual.releasing&&phase=="OPEN")
    }
    internal fun localPort(actual:Generation):ApplicationPrivateLocal {
        synchronized(monitor){check(actual.owner===this&&generations[actual]===actual&&!actual.releasing&&phase=="OPEN")}
        return checkNotNull(privateLocal)
    }
    internal fun reservePrivateBootstrap(actual:Generation):ApplicationPrivateLocal.Bootstrap = synchronized(monitor){
        check(actual.owner===this&&generations[actual]===actual&&!actual.releasing&&phase=="OPEN"&&privateBootstrap==null&&privateLocal!=null)
        ApplicationPrivateLocal.Bootstrap.reserve(actual).also{privateBootstrap=it}
    }
    internal fun verifyPrivateBootstrap(port:ApplicationPrivateLocal,proof:ApplicationPrivateLocal.Bootstrap,
        actualGate:PrivateIoGate,context:LocalStrictEvidenceContext)=synchronized(monitor){
        val actual=proof.generation
        check(privateBootstrap===proof&&privateLocal===port&&gate===actualGate&&evidence===context&&
            actual.owner===this&&generations[actual]===actual&&!actual.releasing&&phase=="OPEN")
    }
    internal fun issuedContext(actual:Generation):LocalStrictEvidenceContext {
        synchronized(monitor){check(actual.owner===this&&generations[actual]===actual&&!actual.releasing&&phase=="OPEN")}
        return checkNotNull(evidence)
    }
    internal fun verifyStore(actual:Generation,binding:PrivateIoStoreBinding,store:Any){
        synchronized(monitor){check(actual.owner===this&&generations[actual]===actual&&!actual.releasing&&phase=="OPEN")}
        checkNotNull(gate).validateStoreBinding(binding,store)
    }
    /** Explicit Application final disposition, NOT Activity/file-generation shutdown.
     * Never kills held work, retries uncertain close, or infers process death from EOF. */
    suspend fun closeAndJoin():Outcome<Unit> {
      if(runtimeRetirementDependency())return Outcome.Failed(Failure(FailureCode.CONFLICT,"Active operation cannot close original infrastructure"))
      return withContext(NonCancellable+Dispatchers.IO){serial.withLock{
        if(phase=="CLOSED")return@withLock Outcome.Success(Unit)
        if(phase=="NEW"){phase="CLOSED";return@withLock Outcome.Success(Unit)}
        if(phase !in setOf("OPEN","WAITING_CHILDREN")||synchronized(monitor){generations.isNotEmpty()})return@withLock held()
        phase="CLOSING"
        try{
            if(finalStage==FinalStage.TERMINALS){
                if(terminals?.shutdownPrivateStores() is dev.muntedcrocodile.filexplorer.core.ReleaseDisposition.Held){phase="WAITING_CHILDREN";return@withLock held()}
                finalStage=FinalStage.ARCHIVE_ADMISSION
            }
            if(finalStage==FinalStage.ARCHIVE_ADMISSION){
                residentJobs.stopArchiveAdmission() // Signal only; admitted Native source consumers remain untouched.
                finalStage=FinalStage.WORK
            }
            if(finalStage==FinalStage.WORK){
                if(residentJobs.quiesceWorkAndJoin() is Outcome.Failed){phase="WAITING_CHILDREN";return@withLock held()}
                finalStage=FinalStage.ARCHIVES
            }
            if(finalStage==FinalStage.ARCHIVES){
                if(residentJobs.closeArchiveContents() is Outcome.Failed){phase="WAITING_CHILDREN";return@withLock held()}
                finalStage=FinalStage.REMOTE_IO
            }
            if(finalStage==FinalStage.REMOTE_IO){
                when(val settled=checkNotNull(remotes).settleIoForEffectReconciliation()){
                    is Outcome.Failed->if(settled.failure.code!=FailureCode.CONFLICT){phase="HELD_CLOSE";return@withLock held()}
                    else->Unit
                }
                finalStage=FinalStage.EFFECTS
            }
            if(finalStage==FinalStage.EFFECTS){
                if(residentJobs.reconcileEffects() is Outcome.Failed){phase="WAITING_CHILDREN";return@withLock held()}
                finalStage=FinalStage.REMOTES
            }
            if(finalStage==FinalStage.REMOTES){
                try{checkNotNull(remotes).shutdownIfUnreferenced()}
                catch(refusal:RemoteRouteException){
                    if(refusal.code==FailureCode.CONFLICT){phase="WAITING_CHILDREN";return@withLock held()}
                    throw refusal
                }
                finalStage=FinalStage.JOBS
            }
            if(finalStage==FinalStage.JOBS){
                if(residentJobs.closeAndJoin() is Outcome.Failed){phase="WAITING_CHILDREN";return@withLock held()}
                finalStage=FinalStage.STORES
            }
            if(finalStage==FinalStage.STORES){
                if(residentArchives.close() is Outcome.Failed){phase="HELD_CLOSE";return@withLock held()}
                if(residentDrafts.close() is Outcome.Failed){phase="HELD_CLOSE";return@withLock held()}
                if(residentWorkspace.close() is Outcome.Failed){phase="HELD_CLOSE";return@withLock held()}
                finalStage=FinalStage.HELPERS
            }
            if(finalStage==FinalStage.HELPERS){
                val disposition=helpers?.shutdownDisposition()?:HelperShutdownDisposition.ReleasedLocalReferences
                if(disposition!=HelperShutdownDisposition.ReleasedLocalReferences){phase="WAITING_CHILDREN";return@withLock held()}
                helperScope.cancel();helperScope.coroutineContext[Job]!!.join()
                finalStage=FinalStage.CONNECTIONS
            }
            if(finalStage==FinalStage.CONNECTIONS){
                when(connectionOwner.release(checkNotNull(appLease))){
                    ConnectionServiceRelease.ReleasedService->{appLease=null;finalStage=FinalStage.GATE}
                    is ConnectionServiceRelease.HeldReferences->{phase="WAITING_CHILDREN";return@withLock held()}
                    else->throw RuntimeUnavailable()
                }
            }
            // All children close positively before global owner exclusion is released.
            if(finalStage==FinalStage.GATE){
                if(gateOpening?.closeAndJoin() is Outcome.Failed)throw RuntimeUnavailable()
                finalStage=FinalStage.ROOT
            }
            if(finalStage==FinalStage.ROOT){checkNotNull(root).close();finalStage=FinalStage.DONE}
            phase="CLOSED";Outcome.Success(Unit)
        }catch(_:Throwable){phase="HELD_CLOSE";held()}
    }}
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original infrastructure resources remain retained"))
}
