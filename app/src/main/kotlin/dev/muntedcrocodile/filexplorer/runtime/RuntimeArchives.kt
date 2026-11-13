package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import java.util.UUID

data class NativeArchiveRuntimeFacts(val id:String,val sessions:Outcome<ArchiveNativeCustodySnapshot>,
    val outputs:Outcome<ArchiveCreationCustodySnapshot>,val pool:Outcome<ArchivePrivateSnapshot>)
enum class OwnedArchiveKind { SESSION, OUTPUT, MANAGED_INPUT, TREE }
data class OwnedArchiveResource(val id: String, val kind: OwnedArchiveKind, val submissionHeld: Boolean, val cleanupId: ArchiveCleanupId? = null)

/** Explicit archive acquisitions only. Unknown retained cache is not adopted or deleted.
 * Live outputs are identified by opaque handles; user-content IO remains FileWorkspace. */
class RuntimeArchives private constructor(
    private val files:FileWorkspace,private val limits:ArchiveLimits,
    private val policy:dev.muntedcrocodile.filexplorer.jobs.JobPolicy,
    private val admissions:ArchiveAdmissionStore,private val service:ArchiveService,
    private val creator:ArchiveCreator,private val nativePool:ArchivePrivateContents?,
    private val nativeJobs:ApplicationResidentJobs.Lease?=null,private val nativeInputs:ApplicationArchiveInputs?=null,
    private val nativeTrees:ApplicationArchiveTrees?=null,
) {
    internal constructor(files:FileWorkspace,root:Path,limits:ArchiveLimits,admissionFault:(String)->Unit={},
        policy:dev.muntedcrocodile.filexplorer.jobs.JobPolicy):this(files,limits,policy,
        ArchiveAdmissions(root,admissionFault),ArchiveService(files,root,limits),ArchiveCreator(files,root,limits),null)
    internal constructor(files:FileWorkspace,pool:ArchivePrivateContents,limits:ArchiveLimits,
        admissions:ArchiveAdmissionStore,policy:dev.muntedcrocodile.filexplorer.jobs.JobPolicy,
        jobs:ApplicationResidentJobs.Lease?=null,inputs:ApplicationArchiveInputs?=null,trees:ApplicationArchiveTrees?=null):this(files,limits,policy,
        admissions,ArchiveService(files,pool,limits),ArchiveCreator(files,pool,limits),pool,jobs,inputs,trees)
    private val identity=UUID.randomUUID().toString()
    internal fun nativeFacts(limit:Int)=NativeArchiveRuntimeFacts(identity,inspectNativeSessions(limit),inspectNativeOutputs(limit),inspectNativePool(limit))
    /** Independent immutable issuer observations remain available while runtime IO is blocked. */
    fun inspectNativeSessions(limit:Int=100)=service.inspectNativeSessions(limit)
    fun inspectNativeOutputs(limit:Int=100)=creator.inspectNativeOutputs(limit)
    fun inspectNativePool(limit:Int=100)=nativePool?.inspect(limit)
        ?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original native archive pool unavailable"))
    internal fun locallyReleased()=closed
    internal fun ownsNativeOutput(id:String,actual:PrivateArchiveOutput)=nativePool!=null&&outputs[id]===actual
    fun inspectTreePreparations():List<ArchiveTreeRuntimeFacts> = nativeTrees?.facts(this)?:emptyList()
    fun inspectRecoveryInputs():List<ArchiveRecoveryInputFacts> = nativeInputs?.facts(this)?:emptyList()
    private val sessions = linkedMapOf<String, ArchiveSession>()
    private val outputs = linkedMapOf<String, PreparedArchiveOutput>()
    private val mutex = Mutex()
    @Volatile private var closed = false
    @Volatile private var stopping = false
    private val sessionCalls=java.util.IdentityHashMap<ArchiveSession,Int>()
    private val observedJobs = mutableMapOf<String, JobId>()
    private val attempted = linkedMapOf<String, ArchiveAdmission>()
    private val protected = mutableSetOf<String>()
    val reconciliationRequired: Boolean get() = admissions.blocked
    val retentionPoisoned: Boolean get() = admissions.poisoned
    private fun available(newWork: Boolean = false) {
        if (closed) throw RuntimeUnavailable()
        if(newWork&&stopping)throw RuntimeUnavailable()
        if (newWork && admissions.blocked) throw ArchiveException(ArchiveCode.JOB_GUARANTEE_GAP)
    }
    private fun mutable() { available(); if (admissions.poisoned) throw RuntimeUnavailable() }
    private fun submissionHeld(id: String) = admissions.poisoned || id in protected || id in attempted || admissions.records.any { it.id == id }
    /** Registration transfers custody to the Application, before a cancellable handle delivery.
     * An enclosing withServices await may discard a returned ID too. Keep every live registration
     * discoverable until explicit release or owner shutdown, regardless of delivery outcome. */
    suspend fun ownedResources(): List<OwnedArchiveResource> = withContext(Dispatchers.IO) { mutex.withLock {
        available()
        sessions.keys.map { OwnedArchiveResource(it, OwnedArchiveKind.SESSION, false) } +
            outputs.map { (id, output) -> OwnedArchiveResource(id, OwnedArchiveKind.OUTPUT,
                submissionHeld(id), (output as? PrivateExtractionTree)?.cleanupId) } +
            (nativeInputs?.facts(this@RuntimeArchives)?.filter{it.id !in outputs}?.map{OwnedArchiveResource(it.id,OwnedArchiveKind.MANAGED_INPUT,true)}?:emptyList()) + (nativeTrees?.facts(this@RuntimeArchives)?.map{OwnedArchiveResource(it.id,OwnedArchiveKind.TREE,true)}?:emptyList())
    } }
    suspend fun releaseUnsubmitted(id: String): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) { mutex.withLock {
        mutable()
        releaseUnsubmittedLocked(id)
    } }
    private suspend fun releaseUnsubmittedLocked(id: String): Outcome<Unit> {
        val original=outputs[id]
        if(nativeInputs!=null&&original is PrivateArchiveOutput&&nativeInputs.permitsUnsubmittedRelease(this,id,original)){
            nativeInputs.beginSourceDisposition(this,id,original)
            original.closeContent();outputs.remove(id)
            nativeInputs.sourceDisposed(this,id,original)
            check(nativeInputs.finishMetadata(this,id))
            return Outcome.Success(Unit)
        }
        if (submissionHeld(id))
            return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Submitted output retained; reconcile its actual job"))
        val output = outputs[id] ?: return Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Owned unsubmitted output not found"))
        // A failed close keeps the concrete owner discoverable for explicit retry.
        output.closeContent(); outputs.remove(id); return Outcome.Success(Unit)
    }
    /** These records remain readable even when admission persistence is poisoned. They describe
     * actual process-owned cleanup, never adoption authority for a reconstructed cache path. */
    suspend fun cleanupAttention(): List<RetainedArchiveCleanup> = withContext(Dispatchers.IO) { mutex.withLock {
        available(); if(nativePool==null)java.util.Collections.unmodifiableList(service.retainedCleanupFailures().toList()) else emptyList()
    } }
    suspend fun retryCleanup(id: ArchiveCleanupId): Outcome<Unit> = withContext(NonCancellable + Dispatchers.IO) { mutex.withLock {
        available()
        if(nativePool!=null)return@withLock Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Native archive disposition uses its original output owner"))
        val live = outputs.entries.singleOrNull { (_, value) -> (value as? PrivateExtractionTree)?.cleanupId == id }
        // Do not expose a lower-level shortcut around the exact output's submission hold.
        if (admissions.poisoned || live?.let { submissionHeld(it.key) } == true ||
            (live == null && (admissions.records.isNotEmpty() || protected.isNotEmpty() || attempted.isNotEmpty())))
            return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Archive cleanup retained; reconcile its actual submission"))
        if (service.retainedCleanupFailures().none { it.id == id })
            return@withLock Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Owned archive cleanup not found"))
        if (live != null) releaseUnsubmittedLocked(live.key)
        else { service.retryCleanup(id); Outcome.Success(Unit) }
    } }
    private fun copyPassword(password: CharArray?): CharArray? {
        if (password != null && password.size > 128) throw ArchiveException(ArchiveCode.LIMIT)
        return password?.copyOf()
    }
    suspend fun retained(): List<ArchiveAdmission> = withContext(Dispatchers.IO) { mutex.withLock {
        available()
        val records = admissions.records.associateBy { it.id } +
            if (admissions.poisoned) attempted else emptyMap()
        records.values.map { persisted ->
            val record = if (admissions.poisoned) persisted.copy(
                phase = AdmissionPhase.UNKNOWN, job = observedJobs[persisted.id] ?: persisted.job,
            ) else persisted
            record.copy(request = record.request.copy(
                sources = record.request.sources.toList(),
                expectedDestinationDirectory = record.request.expectedDestinationDirectory?.let {
                    it.copy(descendants = it.descendants.toList())
                },
            ))
        }
    } }
    suspend fun open(container: Location, expected: ObjectEvidence?, format: ArchiveFormat, consent: ArchiveConsent, password: CharArray? = null): String {
        val ownedPassword = copyPassword(password)
        try { return withContext(Dispatchers.IO) { mutex.withLock {
            available(true); check(sessions.size + outputs.size < 32)
            val id=UUID.randomUUID().toString()
            if(nativePool!=null){
                val evidence=expected?:throw ArchiveException(ArchiveCode.UNSUPPORTED)
                service.openStrict(StrictReadRequest(SourceObject(container,evidence),limits.compressedBytes+1),format,consent,ownedPassword){actual->sessions[id]=actual}
            }else sessions[id]=service.open(container,expected,format,consent,ownedPassword)
            id
        } } } finally { ownedPassword?.fill('\u0000') }
    }
    /** Explicit separate child acquisition: materialization charges the unchanged parent ledger;
     * the child owns another bounded ledger/snapshot. Registration survives cancelled delivery. */
    suspend fun openNested(parentId: String, member: ArchiveMember, format: ArchiveFormat,
        consent: ArchiveConsent, password: CharArray? = null): String {
        val ownedPassword = copyPassword(password)
        var child: ArchiveSession? = null
        var registered = false
        try {
            return withContext(Dispatchers.IO) { mutex.withLock {
                available(true); check(sessions.size + outputs.size < 32)
                val parent = sessions[parentId] ?: throw RuntimeUnavailable()
                val id=UUID.randomUUID().toString()
                if(nativePool!=null){
                    // Capture the actual opening wrapper BEFORE its LAZY producer,
                    // intermediate CREATE or opaque child construction can start.
                    // Failure retains it under this same original ID; no null means
                    // no-effect inference, automatic release or replacement session.
                    val returned=parent.openNestedOwned(member,format,consent,ownedPassword){actual->
                        check(sessions[id]==null);sessions[id]=actual;child=actual;registered=true
                    }
                    check(sessions[id]===returned);return@withLock id
                }
                try {
                    child = parent.openNested(member, format, consent, ownedPassword)
                    val id = UUID.randomUUID().toString()
                    sessions[id] = child!!; registered = true; id
                } catch (primary: Throwable) {
                    if (!registered) withContext(NonCancellable + Dispatchers.IO) {
                        try { child?.closeContent(); child = null } catch (_: Throwable) {
                            // Keep the concrete failed owner inspectable, never adopt a pathname.
                            sessions[UUID.randomUUID().toString()] = child!!; registered = true
                            primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))
                        }
                    }
                    throw primary
                }
            } }
        } finally { ownedPassword?.fill('\u0000') }
    }
    internal suspend fun <T> withSession(id:String,action:suspend ArchiveSession.()->T):T=withContext(Dispatchers.IO){
        val actual=mutex.withLock{
            available();val original=sessions[id]?:throw RuntimeUnavailable()
            val calls=sessionCalls[original]?:0;check(calls<64);sessionCalls[original]=calls+1;original
        }
        try{action(actual)}finally{withContext(NonCancellable){mutex.withLock{
            val calls=checkNotNull(sessionCalls[actual]);check(calls>0)
            if(calls==1)sessionCalls.remove(actual)else sessionCalls[actual]=calls-1
        }}}
    }
    suspend fun members(id: String): List<ArchiveMember> = withSession(id) {
        val result = ArrayList<ArchiveMember>(); list { result += it }; result
    }
    suspend fun <T> withView(id: String, action: suspend (FileWorkspace) -> T): T = withSession(id) { action(workspace()) }
    suspend fun materialize(id: String, member: ArchiveMember): String = withContext(Dispatchers.IO) { mutex.withLock {
        available(true); check(sessions.size + outputs.size < 32)
        val session=sessions[id]?:throw RuntimeUnavailable()
        val handle=UUID.randomUUID().toString()
        if(nativePool!=null){
            val returned=session.materializeOwned(member){actual->check(outputs[handle]==null);outputs[handle]=actual}
            check(outputs[handle]===returned)
        }else outputs[handle]=session.materialize(member)
        handle
    } }
    suspend fun selectForExtraction(id: String, locations: List<Location.Archive>): ArchiveSelection {
        val ownedLocations = locations.take(limits.entries + 1)
        return withSession(id) { selectForExtraction(ownedLocations) }
    }
    suspend fun extract(id: String, selection: ArchiveSelection, outputName: String, options: ExtractionOptions = ExtractionOptions(), consent: ArchiveConsent): String {
        val ownedOptions = options.copy()
        return withContext(Dispatchers.IO) { mutex.withLock {
            available(true); check(sessions.size + outputs.size < 32)
            val session=sessions[id]?:throw RuntimeUnavailable()
            if(nativePool!=null){
                val handle=UUID.randomUUID().toString()
                return@withLock checkNotNull(nativeTrees).stage(this@RuntimeArchives,handle,checkNotNull(nativeJobs),admissions,session,selection,outputName,ownedOptions)
            }
            val output = session.extract(selection, outputName, ownedOptions, consent)
            val handle = UUID.randomUUID().toString(); outputs[handle] = output; handle
        } }
    }
    suspend fun extractAll(id: String, outputName: String, options: ExtractionOptions = ExtractionOptions(), consent: ArchiveConsent): String {
        val ownedOptions = options.copy()
        return withContext(Dispatchers.IO) { mutex.withLock {
            available(true); check(sessions.size + outputs.size < 32)
            val session=sessions[id]?:throw RuntimeUnavailable()
            if(nativePool!=null){
                val locations=ArrayList<Location.Archive>();session.list{member->check(locations.size<limits.entries);locations+=member.location}
                val selection=session.selectForExtraction(locations)
                val handle=UUID.randomUUID().toString()
                return@withLock checkNotNull(nativeTrees).stage(this@RuntimeArchives,handle,checkNotNull(nativeJobs),admissions,session,selection,outputName,ownedOptions)
            }
            val output = session.extractAll(outputName, ownedOptions, consent)
            val handle = UUID.randomUUID().toString(); outputs[handle] = output; handle
        } }
    }
    suspend fun nativeTreeReport(id:String):Outcome<ArchiveNativeTreeReport> = withContext(Dispatchers.IO){mutex.withLock{
        available();nativeTrees?.report(this@RuntimeArchives,id)?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original native tree report unavailable"))
    }}
    suspend fun extractionReport(id: String): ExtractionReport = withContext(Dispatchers.IO) { mutex.withLock {
        available()
        val output = outputs[id] ?: throw RuntimeUnavailable()
        (output as? PrivateExtractionTree)?.report ?: throw ArchiveException(ArchiveCode.UNSUPPORTED)
    } }
    suspend fun closeSession(id:String)=withContext(Dispatchers.IO){mutex.withLock{
        available();sessions[id]?.let{actual->check(nativeTrees?.sourceMayClose(this@RuntimeArchives,actual)!=false){"Original tree source index remains unsettled"};check((sessionCalls[actual]?:0)==0){"Original archive view is still borrowed"};actual.closeContent();sessions.remove(id)};Unit
    }}
    suspend fun create(inputs:List<CreationSource>,format:ArchiveFormat,outputName:String,consent:ArchiveConsent,password:CharArray?=null):String {
        val ownedPassword=copyPassword(password)
        try{
            val ownedInputs=ownedApplicationList(inputs,limits.entries)
            return withContext(Dispatchers.IO){mutex.withLock{
                available(true);check(sessions.size+outputs.size<32)
                val id=UUID.randomUUID().toString()
                if(nativePool!=null){
                    val strict=ownedInputs.map{CreationReadSource.Strict(it.rawName,StrictReadRequest(it.source,limits.memberBytes+1))}
                    creator.createOwned(strict,format,outputName,consent,ownedPassword){actual->outputs[id]=actual}
                }else outputs[id]=creator.create(ownedInputs,format,outputName,consent,ownedPassword)
                id
            }}
        }finally{ownedPassword?.fill('\u0000')}
    }
    suspend fun createOwned(inputs:List<CreationReadSource>,format:ArchiveFormat,outputName:String,consent:ArchiveConsent,password:CharArray?=null):String {
        val ownedPassword=copyPassword(password)
        try{
            val ownedInputs=ownedApplicationList(inputs,limits.entries)
            return withContext(Dispatchers.IO){mutex.withLock{
                available(true);check(nativePool!=null&&sessions.size+outputs.size<32)
                val id=UUID.randomUUID().toString()
                creator.createOwned(ownedInputs,format,outputName,consent,ownedPassword){actual->outputs[id]=actual}
                id
            }}
        }finally{ownedPassword?.fill('\u0000')}
    }
    suspend fun openObserved(request:ObservedReadRequest,format:ArchiveFormat,consent:ArchiveConsent,password:CharArray?=null):String {
        val ownedPassword=copyPassword(password)
        try{
            val owned=request.owned()
            return withContext(Dispatchers.IO){mutex.withLock{
                available(true);check(nativePool!=null&&sessions.size+outputs.size<32)
                val id=UUID.randomUUID().toString()
                service.openObserved(owned,format,consent,ownedPassword){actual->sessions[id]=actual};id
            }}
        }finally{ownedPassword?.fill('\u0000')}
    }
    /** Exact request is committed before external admission. Never promise an actual job ID before
     * submit returns it. This method never auto-selects CHECKED or weakens a save guarantee. */
    suspend fun submitCopy(id: String, destination: Location, binding: DirectoryBinding): Outcome<JobId> {
        val ownedBinding = binding.copy(descendants = binding.descendants.toList())
        return withContext(Dispatchers.IO) { mutex.withLock {
        mutable()
        if(nativeTrees?.facts(this@RuntimeArchives)?.any{it.id==id}==true)return@withLock nativeTrees.submit(this@RuntimeArchives,id,destination,ownedBinding)
        if(nativePool!=null){
            if(nativeInputs==null||nativeJobs==null)return@withLock Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No original Application managed input issuer"))
            if(submissionHeld(id))return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original Native Copy already reserved; never replay"))
            val output=outputs[id] as? PrivateArchiveOutput?:return@withLock Outcome.Failed(Failure(FailureCode.NOT_FOUND,"Original regular Native output unavailable"))
            return@withLock checkNotNull(nativeInputs).submit(this@RuntimeArchives,id,output,checkNotNull(nativeJobs),admissions,destination,ownedBinding,null)
        }
        if (admissions.records.any { it.id == id }) return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Output already has an admission; reconcile rather than resubmit"))
        val output = outputs[id] ?: return@withLock Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Owned archive output not found"))
        val request = output.prepareCopy(destination, ownedBinding)
        val record = ArchiveAdmission(id, request, AdmissionPhase.SUBMITTING, attemptPolicy = policy.mutationGuarantee)
        protected += id; attempted[id] = record
        withContext(NonCancellable) { admissions.upsert(record) }
        try {
            when (val result = files.submit(request)) {
                is Outcome.Success -> {
                    observedJobs[id] = result.value
                    withContext(NonCancellable) { update(record.copy(phase = AdmissionPhase.TRACKING, job = result.value)) }
                    result
                }
                is Outcome.Failed -> { withContext(NonCancellable) { update(record.copy(phase = AdmissionPhase.UNKNOWN)) }; result }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) { if (!admissions.poisoned) runCatching { update(record.copy(phase = AdmissionPhase.UNKNOWN)) } }
            throw failure
        }
    } }
    }
    /** Explicit observed target choice; never derived from a null strong binding. */
    suspend fun submitObservedCopy(id:String,destination:Location,choice:ObservedPathConsent):Outcome<JobId> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();if(nativePool==null||nativeInputs==null||nativeJobs==null)return@withLock Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Legacy archive output has no managed input issuer"))
        if(submissionHeld(id))return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original Native Copy already reserved; never replay"))
        val output=outputs[id] as? PrivateArchiveOutput?:return@withLock Outcome.Failed(Failure(FailureCode.NOT_FOUND,"Original regular Native output unavailable"))
        checkNotNull(nativeInputs).submit(this@RuntimeArchives,id,output,checkNotNull(nativeJobs),admissions,destination,null,choice)
    }}
    suspend fun recoverPreparedTree(id:String):Outcome<dev.muntedcrocodile.filexplorer.jobs.ManagedTreeStatus> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();nativeTrees?.recover(this@RuntimeArchives,id)?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original tree controller unavailable"))
    }}
    suspend fun reviewTreeDisposition(id:String):Outcome<ArchiveTreeDiscardReview> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();nativeTrees?.review(this@RuntimeArchives,id)?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original tree controller unavailable"))
    }}
    suspend fun closeTreeDispositionReview(id:String,review:ArchiveTreeDiscardReview):Outcome<Unit> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();nativeTrees?.closeReview(this@RuntimeArchives,id,review)?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original tree controller unavailable"))
    }}
    suspend fun discardTree(id:String,review:ArchiveTreeDiscardReview,choice:dev.muntedcrocodile.filexplorer.jobs.ManagedTreeDiscardChoice):Outcome<dev.muntedcrocodile.filexplorer.jobs.ManagedTreeDiscardReceipt> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();nativeTrees?.discard(this@RuntimeArchives,id,review,choice)?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original tree controller unavailable"))
    }}
    suspend fun recoverPreparedInput(id:String):Outcome<ArchiveAdmission> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();nativeInputs?.recoverPreparation(this@RuntimeArchives,id,checkNotNull(nativeJobs),admissions)
            ?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original Native preparation unavailable"))
    }}
    suspend fun submitPreparedRecoveryCopy(id:String):Outcome<JobId> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();nativeInputs?.submitRecovered(this@RuntimeArchives,id,checkNotNull(nativeJobs),admissions)
            ?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original Native preparation unavailable"))
    }}
    suspend fun reviewRecoveryInput(id:String):Outcome<ArchiveInputDiscardReview> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();nativeInputs?.review(this@RuntimeArchives,id,checkNotNull(nativeJobs),admissions)
            ?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original Native recovery input unavailable"))
    }}
    suspend fun closeRecoveryInputReview(id:String,review:ArchiveInputDiscardReview):Outcome<Boolean> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();nativeInputs?.closeReview(this@RuntimeArchives,id,review,checkNotNull(nativeJobs),admissions)
            ?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original Native recovery input unavailable"))
    }}
    suspend fun discardRecoveryInput(id:String,review:ArchiveInputDiscardReview,choice:ManagedInputDiscardChoice):Outcome<ManagedInputDiscardReceipt> = withContext(Dispatchers.IO){mutex.withLock{
        mutable();val inputs=nativeInputs?:return@withLock Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original Native recovery input unavailable"))
        var primary:Throwable?=null
        try{inputs.discard(this@RuntimeArchives,id,review,choice,checkNotNull(nativeJobs),admissions)}
        catch(error:Throwable){primary=error;throw error}
        finally{withContext(NonCancellable){withContext(Dispatchers.IO){
            try{inputs.finishMetadata(this@RuntimeArchives,id)}catch(error:Throwable){if(primary==null)throw error else primary!!.addSuppressed(error)}
        }}}
    }}
    private fun update(record: ArchiveAdmission) = admissions.upsert(record)
    /** Match actual durable queue facts. Zero/multiple matches stay UNKNOWN, without replay or cleanup. */
    suspend fun reconcile(id: String): Outcome<ArchiveAdmission> = withContext(Dispatchers.IO) { mutex.withLock { mutable(); reconcileLocked(id) } }
    private suspend fun reconcileLocked(id: String): Outcome<ArchiveAdmission> {
        if(nativeTrees?.facts(this)?.any{it.id==id}==true)return nativeTrees.reconcile(this,id)
        if(nativePool!=null)return checkNotNull(nativeInputs).reconcile(this,id,checkNotNull(nativeJobs),admissions)
        val record = admissions.records.find { it.id == id } ?: return Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Admission not found"))
        if (record.phase == AdmissionPhase.RELEASING) return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Interrupted cache release requires separate reconciliation; cleanup not replayed"))
        val jobs = when (val result = files.jobs()) { is Outcome.Success -> result.value; is Outcome.Failed -> return result }
        val matches = jobs.filter { it.request == record.request && (record.job == null || it.id == record.job) }
        val next = if (matches.size == 1) record.copy(phase = AdmissionPhase.TRACKING, job = matches.single().id) else record.copy(phase = AdmissionPhase.UNKNOWN)
        withContext(NonCancellable) { update(next) }
        return Outcome.Success(next)
    }
    /** Explicit release only for a live owned output and exact completed job, never reconstructed
     * pathname adoption. Interrupted release itself requires attention and is not replayed. */
    suspend fun releaseCompleted(id: String): Outcome<Unit> = withContext(Dispatchers.IO) { mutex.withLock {
        mutable()
        val live = outputs[id] ?: return@withLock Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Retained cache needs explicit separate reconstruction/cleanup"))
        val record = when (val result = reconcileLocked(id)) { is Outcome.Success -> result.value; is Outcome.Failed -> return@withLock result }
        val jobs = when (val result = files.jobs()) { is Outcome.Success -> result.value; is Outcome.Failed -> return@withLock result }
        val job = jobs.singleOrNull { it.id == record.job && it.request == record.request }
        if (job?.state != JobState.COMPLETED || job.items.any { it.state != ItemState.COMPLETED })
            return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Archive copy has not completed; output retained"))
        withContext(NonCancellable) {
            if(nativePool!=null)checkNotNull(nativeInputs).beginSourceDisposition(this@RuntimeArchives,id,live as PrivateArchiveOutput)
            else update(record.copy(phase = AdmissionPhase.RELEASING))
            live.closeContent(); outputs.remove(id)
            if(nativePool!=null){
                checkNotNull(nativeInputs).sourceDisposed(this@RuntimeArchives,id,live as PrivateArchiveOutput)
                nativeInputs.finishMetadata(this@RuntimeArchives,id)
            }else admissions.removeExact(admissions.records.single{it.id==id})
            protected.remove(id); attempted.remove(id); observedJobs.remove(id)
        }
        Outcome.Success(Unit)
    } }
    /** Engine must already be quiesced. Prepared/submitted/uncertain inputs remain on disk with
     * durable evidence, block new work after reopen, and are never silently adopted or removed. */
    internal suspend fun shutdown(){
        if(runtimeRetirementDependency())throw RuntimeUnavailable()
        withContext(NonCancellable+Dispatchers.IO){mutex.withLock{
            if(closed)return@withLock
            check(sessionCalls.isEmpty()){"Original archive view calls must settle before shutdown"}
            check(nativeTrees?.canDetach(this@RuntimeArchives)!=false){"Original tree custody remains bound to this generation"}
            stopping=true
            var primary:Throwable?=null
            fun failed(actual:Throwable){if(primary==null)primary=actual else primary!!.addSuppressed(actual)}
            // Independent output disposition precedes session closure; an actual
            // session cannot positively retire while its returned output is live.
            for((id,output) in outputs.toList()){
                if(submissionHeld(id))continue
                try{output.closeContent();outputs.remove(id)}catch(error:Throwable){failed(error)}
            }
            for((id,session) in sessions.toList()){
                if((sessionCalls[session]?:0)!=0){failed(RuntimeUnavailable());continue}
                try{session.closeContent();sessions.remove(id)}catch(error:Throwable){failed(error)}
            }
            if(nativePool!=null){
                try{if(creator.quiesceNativeOutputs() is Outcome.Failed)failed(RuntimeUnavailable())}catch(error:Throwable){failed(error)}
                try{if(service.closeNativeSessionsAndJoin() is Outcome.Failed)failed(RuntimeUnavailable())}catch(error:Throwable){failed(error)}
            }
            if(outputs.isNotEmpty()||sessions.isNotEmpty()||sessionCalls.isNotEmpty()||nativeInputs?.canDetach(this@RuntimeArchives)==false||nativeTrees?.canDetach(this@RuntimeArchives)==false)failed(RuntimeUnavailable())
            primary?.let{throw it}
            if(nativePool==null)admissions.close() // Native primary/view belongs to original Application registry.
            closed=true
        }}
    }
}
