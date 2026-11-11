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
