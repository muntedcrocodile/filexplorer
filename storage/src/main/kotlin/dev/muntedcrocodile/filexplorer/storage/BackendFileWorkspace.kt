package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class BackendFileWorkspace(
    private val registry: BackendRegistry,
    private val jobPort: JobControlPort = UnavailableJobs,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : FileWorkspace {
    private suspend fun <T> dispatch(location: Location, block: suspend (StorageBackend) -> Outcome<T>): Outcome<T> =
        withContext(io) {
            when (val backend = registry.resolve(location)) {
                is Outcome.Failed -> backend
                is Outcome.Success -> block(backend.value)
            }
        }
    override suspend fun reserveManagedInputPreparation(expectedBytes:Long,retain:(ManagedInputPreparation)->Unit)=
        jobPort.reserveManagedInputPreparation(expectedBytes,retain)
    override suspend fun prepareReservedManagedInput(original:ManagedInputPreparation,bytes:ByteArray):Outcome<PreparedManagedInput> {
        if(bytes.size>32*1024*1024)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Private input exceeds preparation bound"))
        val owned=bytes.copyOf()
        return try{withContext(io){jobPort.prepareReservedManagedInput(original,owned)}}finally{owned.fill(0)}
    }
    override suspend fun settleUnstartedManagedInput(original:ManagedInputPreparation,retain:(ManagedInputUnstartedSettlement)->Unit)=
        jobPort.settleUnstartedManagedInput(original,retain)
    override suspend fun verifyUnstartedManagedInputSettlement(original:ManagedInputPreparation,settlement:ManagedInputUnstartedSettlement)=
        jobPort.verifyUnstartedManagedInputSettlement(original,settlement)
    override suspend fun prepareManagedInput(bytes: ByteArray, retain: (ManagedInputPreparation) -> Unit): Outcome<PreparedManagedInput> {
        if (bytes.size > 32 * 1024 * 1024) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Private input exceeds preparation bound"))
        val owned = bytes.copyOf() // BEFORE first dispatch; never retain the caller's array.
        return try { withContext(io) { jobPort.prepareManagedInput(owned, retain) } } finally { owned.fill(0) }
    }
    override suspend fun prepareManagedInputFrom(request:StrictReadRequest,admission:PrivateReadAdmission,
        retain:(ManagedInputPreparation)->Unit):Outcome<PreparedManagedInput> {
        val owned=try{request.owned()}catch(_:IllegalArgumentException){return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid private copy source request"))}
        return withContext(io){jobPort.prepareManagedInputFrom(owned,admission,retain)}
    }
    override suspend fun recoverPreparedManagedInput(original:ManagedInputPreparation,
        retain:(PreparedManagedInput)->Unit):Outcome<Unit> =
        withContext(io){jobPort.recoverPreparedManagedInput(original,retain)}
    override suspend fun submitManagedInput(request: OperationRequest, admission: ManagedInputAdmission): Outcome<JobId> {
        val owned = try { request.freezeObservedPath() }
        catch (_: IllegalArgumentException) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid bounded managed request")) }
        catch (_: java.util.ConcurrentModificationException) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Managed choice changed while being copied")) }
        return withContext(io) { jobPort.submitManagedInput(owned, admission) }
    }
    override suspend fun inspectManagedInput(admission: ManagedInputAdmission) = withContext(io) { jobPort.inspectManagedInput(admission) }
    override suspend fun inspectManagedInputClaim(admission:ManagedInputAdmission)=withContext(io){jobPort.inspectManagedInputClaim(admission)}
    override suspend fun inspectManagedInputDiscard(ref: ManagedInputRef) = withContext(io) { jobPort.inspectManagedInputDiscard(ref) }
    override suspend fun reviewManagedInputDiscard(admission: ManagedInputAdmission) = withContext(io) { jobPort.reviewManagedInputDiscard(admission) }
    override suspend fun closeManagedInputDiscardReview(review: ManagedInputDiscardReview) = withContext(io) { jobPort.closeManagedInputDiscardReview(review) }
    override suspend fun discardManagedInput(review: ManagedInputDiscardReview, choice: ManagedInputDiscardChoice) = withContext(io) { jobPort.discardManagedInput(review, choice) }
    override suspend fun managedInputs() = withContext(io) { jobPort.managedInputs() }
    override suspend fun inspect(location: Location) = dispatch(location) { it.inspect(location) }
    override suspend fun capabilities(location: Location) = dispatch(location) { it.capabilities(location) }
    override suspend fun parent(location: Location) = dispatch(location) { it.parent(location) }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit) = dispatch(location) { it.list(location, emit) }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> =
        openReader(location, expected, offsetBytes)
    /** Structural dispatch only. Real eligibility/identity and resource custody belong to the
     * explicitly supporting issuer. No preliminary inspect or facade-owned cleanup fallback. */
    override suspend fun openReadStrict(request: StrictReadRequest,
        retain: (OwnedStrictRead) -> Unit): Outcome<Unit> = openStrict(request, retain, null)
    override suspend fun openReadPrivateStrict(request: StrictReadRequest, admission: PrivateReadAdmission,
        retain: (OwnedStrictRead) -> Unit): Outcome<Unit> = openStrict(request, retain, admission)
    private suspend fun openStrict(request: StrictReadRequest,
        retain: (OwnedStrictRead) -> Unit, admission: PrivateReadAdmission?): Outcome<Unit> {
        fun refused(message: String) = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, message))
        val owned = try { request.owned() } catch (_: IllegalArgumentException) {
            return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Strict read input exceeds bounded contract"))
        }
        if (owned.maxObservedBytes == 0L) return refused("Strict read cap is zero; acquisition refused")
        if (owned.offsetBytes != 0L) return refused("Owned strict offset read is not implemented")
        if (owned.source.location is Location.Archive) return refused("Owned strict archive read is not implemented")
        if (admission != null && owned.source.location !is Location.Local) return refused("Private native admission requires its exact Local context")
        val backend = when (val resolved = registry.resolve(owned.source.location)) {
            is Outcome.Failed -> return resolved
            is Outcome.Success -> resolved.value
        }
        if (admission == null && !backend.supportsOwnedStrictRead() || admission != null && !backend.supportsPrivateOwnedStrictRead())
            return refused("Exact owned strict read port unavailable")
        return withContext(io) {
            class InvalidOpening : Exception()
            var seen = false; var accepted = false; var violated = false
            val boundary = Any(); var callbackClosed = false
            var captured: OwnedStrictRead? = null; var originalId: StrictReadId? = null
            var consumerFailure: Throwable? = null
            fun reject(): Nothing { violated = true; throw InvalidOpening() }
            try {
                val capture: (OwnedStrictRead) -> Unit = { actual -> synchronized(boundary) {
                    if (callbackClosed || seen) reject()
                    seen = true
                    // The issuer ALREADY owns this holder; malformed snapshots/callback failure
                    // cannot transfer its cleanup obligation to a facade runCatching(close).
                    val id = actual.id; val opening = actual.snapshot()
                    if (opening.id != id || opening.request != owned || opening.state != StrictReadState.OPENING ||
                        opening.observedBytes != 0L || opening.readCalls != 0L || opening.eofObserved || opening.receipt != null) reject()
                    captured = actual; originalId = id
                    try { retain(actual) } catch (error: Throwable) { consumerFailure = error; throw error }
                    accepted = true
                } }
                val result = try {
                    if (admission == null) backend.openReadOwnedStrict(owned, capture)
                    else backend.openReadPrivateOwnedStrict(owned, admission, capture)
                } finally { synchronized(boundary) { callbackClosed = true } }
                consumerFailure?.let { throw it } // Even a misbehaving issuer cannot swallow the consumer's primary failure.
                if (result is Outcome.Failed && !violated) return@withContext result
                val ready = captured?.snapshot()
                if (violated || !accepted || ready == null || captured?.id != originalId || ready.id != originalId ||
                    ready.request != owned || ready.state != StrictReadState.OPEN || ready.observedBytes != 0L ||
                    ready.readCalls != 0L || ready.eofObserved || ready.receipt != null)
                    Outcome.Failed(Failure(FailureCode.IO, "Strict backend did not establish one accepted unused ready holder"))
                else result
            } catch (_: InvalidOpening) {
                consumerFailure?.let { throw it }
                Outcome.Failed(Failure(FailureCode.IO, "Strict backend opening ownership contract violated"))
            } catch (error: Throwable) {
                consumerFailure?.let { throw it }
                throw error
            }
        }
    }
    private suspend fun openReader(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
        var opened: ContentReader? = null
        try { return dispatch(location) { backend ->
            when (val result = backend.openRead(location, expected, offsetBytes)) {
                is Outcome.Failed -> result
                is Outcome.Success -> {
                    val actual = result.value
                    val wrapper = if(actual is AsyncContentClose) object : ContentReader, AsyncContentClose {
                        override suspend fun read(buffer: ByteArray, offset: Int, length: Int) =
                            withContext(io) { actual.read(buffer, offset, length) }
                        override fun close() = actual.close()
                        override fun abort() = actual.abort()
                        override suspend fun closeAndJoin(): Outcome<Unit> =
                            // Keep the caller Job in the ancestry until the actual issuer
                            // checks for producer/self retirement. The issuer owns its
                            // subsequent noncancellable resource settlement.
                            withContext(io) { actual.closeAndJoin() }
                    } else object : ContentReader {
                        override suspend fun read(buffer: ByteArray, offset: Int, length: Int) =
                            withContext(io) { actual.read(buffer, offset, length) }
                        override fun close() = actual.close()
                    }
                    opened = wrapper // Outside the prompt-cancellable return dispatch.
                    Outcome.Success(wrapper)
                }
            }
        } } catch (primary: kotlinx.coroutines.CancellationException) {
            val actual = opened
            if(actual != null) withContext(kotlinx.coroutines.NonCancellable) {
                // Returning from an IO dispatcher into an already-cancelled caller
                // must not replace the caught primary and lose its cleanup marker.
                withContext(io) { try {
                    if(actual is AsyncContentClose) {
                        if(actual.closeAndJoin() is Outcome.Failed)
                            primary.addSuppressed(IllegalStateException("Actual content close unconfirmed; original issuer retains ownership"))
                    } else actual.close() // Legacy closure only, not an owned-retirement acknowledgement.
                } catch (_: Throwable) {
                    primary.addSuppressed(IllegalStateException("Actual content close unconfirmed; original issuer retains ownership"))
                } }
            }
            throw primary
        }
    }
    /** Pure refusal gates precede the dispatcher and every backend acquisition. No preliminary
     * inspect client: actual reported/protocol eligibility belongs INSIDE the owned lease. */
    override suspend fun openReadObserved(request: ObservedReadRequest,
        retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        fun refuse(message:String)=Outcome.Failed(Failure(FailureCode.UNSUPPORTED,message))
        if(request.maxObservedBytes==0L)return refuse("Observed read cap is zero; content acquisition refused")
        if(request.offsetBytes!=0L)return refuse("Owned observed offset read is not implemented; no resume inferred")
        if(request.source.location is Location.Archive||!request.source.interpretation.accepts(request.source.location))
            return refuse("Observed interpretation does not serve this exact context")
        val owned=try{request.owned()}catch(_:IllegalArgumentException){return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Observed read input exceeds bounded contract"))}
        val backend=when(val resolved=registry.resolve(owned.source.location)) {is Outcome.Failed->return resolved;is Outcome.Success->resolved.value}
        if(ObservedPathVerb.READ_OWNED !in backend.observedPathCapabilities()||owned.source.interpretation !in backend.observedPathInterpretations())
            return refuse("Exact owned-read port/interpretation unavailable; no legacy or strong fallback")
        return withContext(io) {
            var captured=false;var registered=false;var capturedLease:OwnedObservedRead?=null
            val result=backend.openReadOwnedObserved(owned){lease->
                val snapshot=lease.snapshot()
                check(!captured&&lease.id==snapshot.id&&snapshot.request==owned&&snapshot.state==ObservedReadState.OPENING&&snapshot.observedBytes==0L&&snapshot.readCalls==0L&&!snapshot.eofObserved&&snapshot.receipt==null) { "Owned observed reader must be registered before acquisition" }
                captured=true;capturedLease=lease
                retain(lease) // NONSUSPENDING acceptance, BEFORE actual backend IO/return delivery.
                registered=true
            }
            if(result is Outcome.Success){
                val ready=capturedLease?.snapshot()
                if(!registered||ready==null||ready.id!=capturedLease?.id||ready.request!=owned||ready.state!=ObservedReadState.OPEN||ready.observedBytes!=0L||ready.readCalls!=0L||ready.eofObserved)
                    Outcome.Failed(Failure(FailureCode.IO,"Backend returned without an accepted ready owned reader"))else result
            }else result
        }
        // A registered owner survives cancellation/failed reply. Its issuer and consumer retain
        // actual close/join attention; never runCatching(close) and discard a failed resource.
    }
    override suspend fun submit(request: OperationRequest): Outcome<JobId> {
        val owned = try { request.freezeObservedPath() }
        catch (_: IllegalArgumentException) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid bounded observed-path request")) }
        catch (_: java.util.ConcurrentModificationException) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Observed-path request changed while being copied")) }
        return withContext(io) { jobPort.submit(owned) }
    }
    override suspend fun observeJob(id: JobId, emit: suspend (JobSnapshot) -> Unit) = withContext(io) { jobPort.observe(id, emit) }
    override suspend fun jobs() = withContext(io) { jobPort.jobs() }
    override suspend fun controlJob(id: JobId, control: JobControl) = withContext(io) { jobPort.control(id, control) }
}
