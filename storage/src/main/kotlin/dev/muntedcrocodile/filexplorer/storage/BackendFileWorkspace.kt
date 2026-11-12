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
    override suspend fun inspect(location: Location) = dispatch(location) { it.inspect(location) }
    override suspend fun capabilities(location: Location) = dispatch(location) { it.capabilities(location) }
    override suspend fun parent(location: Location) = dispatch(location) { it.parent(location) }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit) = dispatch(location) { it.list(location, emit) }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> =
        openReader(location, expected, offsetBytes)
    private suspend fun openReader(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
        var opened: ContentReader? = null
        try { return dispatch(location) { backend ->
            when (val result = backend.openRead(location, expected, offsetBytes)) {
                is Outcome.Failed -> result
                is Outcome.Success -> Outcome.Success(object : ContentReader {
                    override suspend fun read(buffer: ByteArray, offset: Int, length: Int) =
                        withContext(io) { result.value.read(buffer, offset, length) }
                    override fun close() = result.value.close()
                }.also { opened = it })
            }
        } } catch (e: kotlinx.coroutines.CancellationException) {
            opened?.let { runCatching { it.close() } }
            throw e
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
