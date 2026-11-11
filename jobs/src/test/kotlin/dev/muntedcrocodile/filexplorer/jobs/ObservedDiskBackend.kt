package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap

/** Actual host disk IO under an adapter which originally exposes NO identity/revision.
 * This is weak-provider semantics with real bytes, not Android/protocol execution or fake IO. */
internal class ObservedDiskBackend(val root: Path) : StorageBackend by LocalStorageBackend() {
    override val id = "host-real-disk-observed-v1"
    fun location(path: Path): Location = Location.Local(AbsolutePath(path.toString()))
    fun path(location: Location) = Paths.get((location as Location.Local).navigationPath.value)
    override fun accepts(location: Location) = location is Location.Local && path(location).startsWith(root)
    var implemented = setOf(ObservedPathVerb.READ, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH, ObservedPathVerb.REPLACE_FILE, ObservedPathVerb.RENAME, ObservedPathVerb.DELETE)
    override fun observedPathCapabilities() = implemented
    var reportAccessTime = false
    var reportMode = false
    var reportIds = false
    var reportRevisions = false
    var reportedSize: Long? = null
    var unknownSize = false
    var partialListing = false
    var beforeCreate: (suspend () -> Unit)? = null
    var beforeRetain: (suspend () -> Unit)? = null
    var afterCreatedAddress: (suspend () -> Unit)? = null
    var afterWrite: (suspend () -> Unit)? = null
    var beforeOpen: (suspend () -> Unit)? = null
    var afterRename: (suspend () -> Unit)? = null
    var afterDelete: (suspend () -> Unit)? = null
    var adjustCreatedName = false
    var failAfterCreate = false
    var failFinish = false
    var createCalls = 0; var writerOpens = 0; var renameCalls = 0; var deleteCalls = 0
    private val fresh = ConcurrentHashMap<Location, ObservedPathOutput>()
    private class Fault(val code: FailureCode) : Exception()
    private fun reject(code: FailureCode): Nothing = throw Fault(code)
    private suspend fun <T> result(effect: suspend () -> T): Outcome<T> = try { Outcome.Success(effect()) }
        catch (cancel: CancellationException) { throw cancel }
        catch (fault: Fault) { Outcome.Failed(Failure(fault.code, "Actual host observed operation refused/uncertain")) }
        catch (_: NoSuchFileException) { Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Actual host entry absent")) }
        catch (_: FileAlreadyExistsException) { Outcome.Failed(Failure(FailureCode.CONFLICT, "Actual host destination exists")) }
        catch (_: Exception) { Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Actual host observed IO uncertain")) }
    private fun key(path: Path) = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey().toString()
    fun entry(location: Location): DirectoryEntry {
        val path = path(location); val stat = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val type = when { stat.isSymbolicLink -> EntryType.SYMBOLIC_LINK; stat.isDirectory -> EntryType.DIRECTORY; stat.isRegularFile -> EntryType.REGULAR_FILE; else -> EntryType.OTHER }
        val size = if (unknownSize && !stat.isDirectory) unknown() else Metadata.Reported(if (stat.isDirectory) stat.size() else reportedSize ?: stat.size())
        val metadata = EntryMetadata(type = Metadata.Reported(type), mode = if (reportMode) Metadata.Reported(PosixMode((Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int) and 0xFFF)) else unknown(), sizeBytes = size, modified = Metadata.Reported(stat.lastModifiedTime().toInstant()), accessed = if (reportAccessTime) Metadata.Reported(stat.lastAccessTime().toInstant()) else unknown())
        return DirectoryEntry(location, path.fileName.toString(), metadata, ObjectEvidence(if (reportIds) key(path) else null,
            if (reportRevisions) "${Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS)}:${Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)}:${stat.size()}" else null, size, metadata.modified))
    }
    private fun check(source: ObservedPathSource, afterRead: Boolean = false): DirectoryEntry = entry(source.location).also {
        observedPathMismatch(it, source, afterRead)?.let { failure -> reject(failure.code) }
    }
    private fun file(source: ObservedPathSource) = check(source).also { if (it.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) reject(FailureCode.UNSUPPORTED) }
    private fun parent(parent: ObservedPathDirectory, afterOwnDirectoryRead: Boolean = false) = check(ObservedPathSource(parent.location, parent.expected), afterOwnDirectoryRead).also {
        if (it.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) reject(FailureCode.UNSUPPORTED)
    }
    override suspend fun inspect(location: Location) = result { entry(location) }
    override suspend fun parent(location: Location): Outcome<ParentNavigation> = result {
        if (path(location) == root) ParentNavigation.Boundary(BoundaryKind.ACCESS_LIMIT, "Fixture boundary") else ParentNavigation.Available(location(path(location).parent))
    }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> = result {
        Files.newDirectoryStream(path(location)).use { stream -> for (child in stream) emit(ListingEvent.Entries(listOf(entry(location(child))))) }
        if (partialListing) { val failure = Failure(FailureCode.DENIED, "Injected incomplete actual listing"); emit(ListingEvent.Incomplete(failure)); throw Fault(FailureCode.DENIED) }
    }
    override suspend fun openReadObserved(source: ObservedPathSource, offset: Long): Outcome<ContentReader> = result {
        if (offset != 0L || ObservedPathVerb.READ !in implemented) reject(FailureCode.UNSUPPORTED)
        file(source)
        val channel = FileChannel.open(path(source.location), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        object : ContentReader {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int) = channel.read(ByteBuffer.wrap(buffer, offset, length))
            override fun close() = channel.close()
        }
    }
    override suspend fun createFileObserved(parent: ObservedPathDirectory, rawName: String, operationId: String, maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean,
        retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathMutationReceipt> = result {
        if (ObservedPathVerb.CREATE_FILE !in implemented) reject(FailureCode.UNSUPPORTED)
        parent(parent, afterOwnDirectoryRead); beforeCreate?.invoke(); parent(parent, afterOwnDirectoryRead)
        require(rawName.isNotEmpty() && '/' !in rawName && rawName !in setOf(".", ".."))
        val target = path(parent.location).resolve(if (adjustCreatedName) "$rawName-adjusted" else rawName)
        FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }; createCalls++
        if (failAfterCreate) reject(FailureCode.AMBIGUOUS_OUTCOME)
        val actual = location(target)
        withContext(NonCancellable) { beforeRetain?.invoke(); retain(ObservedPathOutput(id, operationId, actual)) }
        afterCreatedAddress?.invoke()
        val observation = PathObservation.from(entry(actual)); val output = ObservedPathOutput(id, operationId, actual, observation)
        withContext(NonCancellable) { retain(output) }
        if (adjustCreatedName) reject(FailureCode.AMBIGUOUS_OUTCOME)
        fresh[actual] = output
        FileChannel.open(path(parent.location), StandardOpenOption.READ).use { it.force(true) }
        ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(actual, observation), ObservedPathDirectory(parent.location, PathObservation.from(entry(parent.location))),
            listOf(ObservedPathCheck.LOCAL_EXCLUSIVE_CREATE, ObservedPathCheck.ACTUAL_RETURNED_ADDRESS_AND_NAME) +
                if (afterOwnDirectoryRead) listOf(ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE) else emptyList()))
    }
    override suspend fun createFileObserved(parent: ObservedPathDirectory, rawName: String, operationId: String,
        maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean, interpretation: ObservedPathInterpretation,
        retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathMutationReceipt> =
        if (interpretation == ObservedPathInterpretation.REPORTED_REGULAR_FILE)
            createFileObserved(parent, rawName, operationId, maxDirectoryEntries, afterOwnDirectoryRead, retain)
        else Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Host legacy fixture supports strict interpretation only"))
    override suspend fun openWriteObserved(output: ObservedPathOutput): Outcome<ObservedPathWriter> = result {
        if (ObservedPathVerb.WRITE_FRESH !in implemented || !fresh.remove(output.location, output)) reject(FailureCode.UNSUPPORTED)
        val source = ObservedPathSource(output.location, output.observed!!); file(source)
        if (Files.size(path(output.location)) != 0L) reject(FailureCode.CHANGED)
        beforeOpen?.invoke(); writer(source, false)
    }
    override suspend fun openReplaceObserved(source: ObservedPathSource): Outcome<ObservedPathWriter> = result {
        if (ObservedPathVerb.REPLACE_FILE !in implemented) reject(FailureCode.UNSUPPORTED)
        file(source); beforeOpen?.invoke(); writer(source, true)
    }
    private fun writer(source: ObservedPathSource, truncate: Boolean): ObservedPathWriter {
        file(source)
        val expectedKey = key(path(source.location)); val channel = FileChannel.open(path(source.location), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        if (key(path(source.location)) != expectedKey) { channel.close(); reject(FailureCode.CHANGED) }
        if (truncate) channel.truncate(0)
        writerOpens++
        return object : ObservedPathWriter {
            private var closed = false
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                check(!closed); val data = ByteBuffer.wrap(buffer, offset, length); while (data.hasRemaining()) check(channel.write(data) > 0)
                afterWrite?.invoke()
            }
            override suspend fun finish(): ObservedPathMutationReceipt {
                channel.force(true); close()
                if (failFinish || key(path(source.location)) != expectedKey) reject(FailureCode.AMBIGUOUS_OUTCOME)
                return ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(source.location, PathObservation.from(entry(source.location))), null,
                    listOf(ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE)))
            }
            override fun close() { if (!closed) { closed = true; channel.close() } }
        }
    }
    override suspend fun renameObserved(source: ObservedPathSource, parent: ObservedPathDirectory, rawName: String,
        destination: ObservedPathDestinationExpectation, maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean, retain: suspend (Location) -> Unit): Outcome<ObservedPathMutationReceipt> = result {
        if (ObservedPathVerb.RENAME !in implemented) reject(FailureCode.UNSUPPORTED)
        file(source); parent(parent, afterOwnDirectoryRead); require('/' !in rawName && rawName.isNotEmpty())
        val from = path(source.location); val to = path(parent.location).resolve(rawName)
        when (destination) {
            ObservedPathDestinationExpectation.Absent -> {
                val helper = Paths.get("../storage/build/native-host/rename-noreplace-host").toAbsolutePath().normalize()
                check(Files.isExecutable(helper)) { "Prepare :storage:compileNoReplaceHost" }
                val process = ProcessBuilder(helper.toString(), from.parent.toString(), from.fileName.toString(), to.parent.toString(), to.fileName.toString()).start()
                check(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
                val status = process.inputStream.use { String(it.readNBytes(32)).trim().toInt() }
                if (status != 0) reject(if (status == 1) FailureCode.CONFLICT else FailureCode.AMBIGUOUS_OUTCOME)
            }
            is ObservedPathDestinationExpectation.Existing -> { file(destination.source); Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
        }
        renameCalls++; withContext(NonCancellable) { retain(location(to)) }; afterRename?.invoke()
        FileChannel.open(to.parent, StandardOpenOption.READ).use { it.force(true) }
        ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(location(to), PathObservation.from(entry(location(to)))),
            ObservedPathDirectory(parent.location, PathObservation.from(entry(parent.location))), listOf(ObservedPathCheck.RENAME_ACKNOWLEDGED)))
    }
    override suspend fun deleteObserved(source: ObservedPathSource, maxDirectoryEntries: Int): Outcome<ObservedPathMutationReceipt> = result {
        if (ObservedPathVerb.DELETE !in implemented) reject(FailureCode.UNSUPPORTED)
        file(source); val file = path(source.location)
        Files.newDirectoryStream(file.parent).use { stream -> check(stream is SecureDirectoryStream<Path>); stream.deleteFile(file.fileName) }; deleteCalls++
        afterDelete?.invoke(); FileChannel.open(file.parent, StandardOpenOption.READ).use { it.force(true) }
        ObservedPathMutationReceipt(ObservedPathResult(null, null, listOf(ObservedPathCheck.DELETE_ACKNOWLEDGED, ObservedPathCheck.POST_DELETE_ADDRESS_ABSENT)))
    }
}
