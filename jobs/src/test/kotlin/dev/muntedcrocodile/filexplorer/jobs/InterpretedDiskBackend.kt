package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.time.Instant

/** Real-disk interpretation/stream SPI fixture ONLY. No network/encrypted SMB/DAV proof.
 * Synthetic facts stay synthetic. All content IO below operates actual private test files. */
internal class InterpretedDiskBackend(val root: Path, val protocol: RemoteProtocol) : StorageBackend by LocalStorageBackend() {
    override val id = "interpreted-test-${protocol.name}"
    val endpoint = RemoteEndpoint(EndpointId(id), protocol, "example.invalid", if (protocol == RemoteProtocol.SMB3) 445 else 443,
        if (protocol == RemoteProtocol.SMB3) "share" else null)
    val kind = if (protocol == RemoteProtocol.SMB3) ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE else ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION
    fun location(path: Path): Location.Remote {
        val raw = "/" + root.relativize(path).joinToString("/") { it.toString() }
        return Location.Remote(endpoint, AbsolutePath(if (protocol == RemoteProtocol.HTTPS_WEBDAV) java.net.URI(null, null, raw, null).toASCIIString() else raw))
    }
    fun path(location: Location): Path {
        val raw = (location as Location.Remote).path.value
        return root.resolve((if (protocol == RemoteProtocol.HTTPS_WEBDAV) java.net.URI(raw).path else raw).removePrefix("/"))
    }
    override fun accepts(location: Location) = location is Location.Remote && location.endpoint == endpoint && location.path.value.split('/').none { it in setOf(".", "..") }
    override fun observedPathInterpretations() = setOf(kind)
    var verbs = if (protocol == RemoteProtocol.SMB3) setOf(ObservedPathVerb.READ, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH)
        else setOf(ObservedPathVerb.READ, ObservedPathVerb.CREATE_FILE_STREAM)
    override fun observedPathCapabilities() = verbs
    var exposeIdentity = false
    var reportedDirectoryCreated: Instant? = null
    var directoryObjectToken: String? = null
    var beforeWrite: (suspend () -> Unit)? = null
    var beforeCapture: (suspend () -> Unit)? = null
    var beforeOpenStream: (suspend () -> Unit)? = null
    var reportedAddress: Location? = null
    var failJoin = false
    var maxReadChunk = 7 // Default preserves existing adversarial short-read fixtures.
    var onAbort: (() -> Unit)? = null
    var cancelFinishOnAbort = false
    var creates = 0; var streamOpens = 0; var uploads = 0L; var eligibleInspections = 0; var readOpens = 0; var joins = 0
    val live = ConcurrentHashMap.newKeySet<Stream>()
    private val fresh = ConcurrentHashMap<Location, ObservedPathOutput>()
    fun entry(location: Location): DirectoryEntry {
        val p = path(location); val stat = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val type: Metadata<EntryType> = when {
            stat.isSymbolicLink -> Metadata.Reported(EntryType.SYMBOLIC_LINK)
            stat.isDirectory -> Metadata.Reported(EntryType.DIRECTORY)
            stat.isRegularFile -> Metadata.Synthetic(EntryType.REGULAR_FILE, "Controlled protocol byte-file interpretation; POSIX provenance not reported")
            else -> Metadata.Reported(EntryType.OTHER)
        }
        val size = Metadata.Reported(stat.size()); val modified = Metadata.Reported(stat.lastModifiedTime().toInstant())
        return DirectoryEntry(location, p.fileName.toString(), EntryMetadata(type = type, sizeBytes = size, modified = modified,
            created = if (stat.isDirectory && reportedDirectoryCreated != null) Metadata.Reported(reportedDirectoryCreated!!) else Metadata.Unknown(UnknownReason.NOT_REPORTED)),
            ObjectEvidence(if (stat.isDirectory) directoryObjectToken else if (exposeIdentity && stat.isRegularFile) stat.fileKey().toString() else null, null, size, modified))
    }
    private suspend fun <T> outcome(action: suspend () -> T): Outcome<T> = try { Outcome.Success(action()) }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Fault) { Outcome.Failed(failure.failure) }
        catch (_: FileAlreadyExistsException) { Outcome.Failed(Failure(FailureCode.CONFLICT, "Actual destination exists")) }
        catch (_: Exception) { Outcome.Failed(Failure(FailureCode.IO, "Actual fixture IO failed")) }
    private class Fault(val failure: Failure) : IOException()
    private fun refuse(code: FailureCode): Nothing = throw Fault(Failure(code, "Controlled interpretation refused"))
    private fun checked(source: ObservedPathSource, afterRead: Boolean = false): DirectoryEntry {
        if (source.interpretation != kind || !accepts(source.location)) refuse(FailureCode.UNSUPPORTED)
        val actual = entry(source.location); observedPathMismatch(actual, source, afterRead)?.let { throw Fault(it) }
        if (actual.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) refuse(FailureCode.UNSUPPORTED)
        return actual
    }
    private fun parent(value: ObservedPathDirectory, afterRead: Boolean = false) {
        val row = entry(value.location); observedPathMismatch(row, ObservedPathSource(value.location, value.expected), afterRead)?.let { throw Fault(it) }
        if (row.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) refuse(FailureCode.UNSUPPORTED)
    }
    override suspend fun inspect(location: Location) = outcome { entry(location) }
    override suspend fun inspectObservedFile(source: ObservedPathSource, afterOwnRead: Boolean) = outcome {
        val row = checked(source, afterOwnRead)
        FileChannel.open(path(source.location), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { eligibleInspections++ }
        row
    }
    override suspend fun parent(location: Location): Outcome<ParentNavigation> = outcome {
        if (path(location) == root) ParentNavigation.Boundary(BoundaryKind.ENDPOINT_ROOT, "Test root") else ParentNavigation.Available(this.location(path(location).parent))
    }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit) = outcome {
        Files.newDirectoryStream(path(location)).use { entries -> for (p in entries) emit(ListingEvent.Entries(listOf(entry(this.location(p))))) }; Unit
    }
    override suspend fun openReadObserved(source: ObservedPathSource, offset: Long): Outcome<ContentReader> = outcome {
        checked(source); require(offset == 0L); readOpens++
        val channel = FileChannel.open(path(source.location), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        object : ContentReader {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                require(maxReadChunk > 0)
                return channel.read(ByteBuffer.wrap(buffer, offset, minOf(length, maxReadChunk)))
            }
            override fun close() = channel.close()
        }
    }
    override suspend fun createFileObserved(parent: ObservedPathDirectory, rawName: String, operationId: String, maxDirectoryEntries: Int,
        afterOwnDirectoryRead: Boolean, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathMutationReceipt> =
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Old direct call has no explicit protocol interpretation"))
    override suspend fun createFileObserved(parent: ObservedPathDirectory, rawName: String, operationId: String, maxDirectoryEntries: Int,
        afterOwnDirectoryRead: Boolean, interpretation: ObservedPathInterpretation, retain: suspend (ObservedPathOutput) -> Unit) = outcome {
        if (interpretation != kind || protocol != RemoteProtocol.SMB3) refuse(FailureCode.UNSUPPORTED)
        parent(parent, afterOwnDirectoryRead); val target = path(parent.location).resolve(rawName)
        FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }; creates++
        val address = location(target)
        withContext(NonCancellable) { retain(ObservedPathOutput(id, operationId, address, interpretation = kind)) }
        val row = entry(address); val output = ObservedPathOutput(id, operationId, address, PathObservation.from(row), kind)
        fresh[address] = output; withContext(NonCancellable) { retain(output) }
        forceParent(target); receipt(address, parent.location)
    }
    override suspend fun openWriteObserved(output: ObservedPathOutput): Outcome<ObservedPathWriter> = outcome {
        if (!fresh.remove(output.location, output)) refuse(FailureCode.UNSUPPORTED)
        val channel = FileChannel.open(path(output.location), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        object : ObservedPathWriter {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) { val data = ByteBuffer.wrap(buffer, offset, length); while (data.hasRemaining()) check(channel.write(data) > 0) }
            override suspend fun finish(): ObservedPathMutationReceipt { channel.force(true); channel.close(); return receipt(output.location, location(path(output.location).parent)) }
            override fun close() = channel.close()
        }
    }
    private fun forceParent(p: Path) { FileChannel.open(p.parent, StandardOpenOption.READ).use { it.force(true) } }
    private fun receipt(address: Location, parent: Location, bytes: Long? = null) = ObservedPathMutationReceipt(ObservedPathResult(
        ObservedPathSource(address, PathObservation.from(entry(address)), kind), ObservedPathDirectory(parent, PathObservation.from(entry(parent))),
        listOf(if (kind == ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE) ObservedPathCheck.SMB_NON_REPARSE_DISK_FILE_CHECKED else ObservedPathCheck.DAV_NON_COLLECTION_REPRESENTATION_CHECKED) +
            if (bytes != null) listOf(ObservedPathCheck.SINGLE_REQUEST_CONDITIONAL_CREATE) else emptyList(), streamedBodyBytesWritten = bytes))
    override suspend fun openCreateObserved(request: ObservedPathCreateRequest, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> = outcome {
        require(request.interpretation == kind && protocol == RemoteProtocol.HTTPS_WEBDAV)
        parent(request.parent, request.afterOwnDirectoryRead); beforeOpenStream?.invoke()
        streamOpens++; Stream(request, retain).also { live += it }
    }
    inner class Stream(private val request: ObservedPathCreateRequest, private val retain: suspend (ObservedPathOutput) -> Unit) : ObservedPathStreamWriter {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val target = path(request.parent.location).resolve(request.rawName)
        private var channel: FileChannel? = null
        private var response: Deferred<ObservedPathMutationReceipt>? = null
        private val abortSignal = CompletableDeferred<Unit>()
        private var aborted = false; private var body = 0L; private var closed = false
        private fun start() { if (channel == null) { channel = FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS); creates++ } }
        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            check(!aborted); require(length.toLong() <= request.maxPayloadBytes - body)
            beforeWrite?.invoke(); start(); val data = ByteBuffer.wrap(buffer, offset, length)
            while (data.hasRemaining()) check(channel!!.write(data) > 0)
            body += length; uploads += length
        }
        private fun response(): Deferred<ObservedPathMutationReceipt> {
            response?.let { return it }
            return scope.async { withContext(NonCancellable) {
                channel!!.force(true); forceParent(target); beforeCapture?.invoke()
                val address = reportedAddress ?: location(target)
                retain(ObservedPathOutput(id, request.operationId, address, interpretation = kind))
                // A hostile reported address is custody only; fixture makes no foreign IO.
                if (address != location(target)) refuse(FailureCode.AMBIGUOUS_OUTCOME)
                val value = receipt(address, request.parent.location, body)
                retain(ObservedPathOutput(id, request.operationId, address, value.result.actual!!.expected, kind))
                value
            } }.also { response = it }
        }
        override suspend fun finish(): ObservedPathMutationReceipt {
            check(!aborted); start()
            return if (!cancelFinishOnAbort) response().await() else select {
                response().onAwait { it }
                abortSignal.onAwait { throw CancellationException("Controlled output request aborted") }
            }
        }
        override fun abort() { aborted = true; abortSignal.complete(Unit); onAbort?.invoke() }
        override suspend fun closeAndJoin() {
            joins++; if (failJoin) throw IOException("Injected actual join refusal")
            if (closed) return
            try { if (channel != null) { try { response().await() } catch (_: Exception) { } } }
            finally { channel?.close(); scope.cancel(); scope.coroutineContext[Job]!!.join(); closed = true; live.remove(this) }
        }
        suspend fun testCleanupOnly() { try { response?.await() } catch (_: Exception) { }; channel?.close(); scope.cancel(); scope.coroutineContext[Job]!!.join() }
    }
}
