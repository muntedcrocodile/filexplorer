package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*

/** Actual host files for owned-writer/job lifecycle tests; NOT SMB/SFTP transport evidence. */
internal class OwnedInterpretedDiskBackend(val disk: InterpretedDiskBackend) : StorageBackend by disk {
    override val id get() = disk.id
    override fun observedPathCapabilities() = setOf(ObservedPathVerb.READ, ObservedPathVerb.CREATE_FILE_OWNED, ObservedPathVerb.REPLACE_FILE_OWNED)
    var beforeEffect: (suspend () -> Unit)? = null
    var beforeCapture: (suspend () -> Unit)? = null
    var opens = 0; var creates = 0; var truncates = 0; var joins = 0
    override suspend fun openCreateObserved(request: ObservedPathCreateRequest, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> =
        Outcome.Success(writer(request, null, retain))
    override suspend fun openReplaceOwnedObserved(request: ObservedPathReplaceRequest, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> {
        val actual = disk.entry(request.source.location)
        observedPathMismatch(actual, request.source)?.let { return Outcome.Failed(it) }
        return Outcome.Success(writer(ObservedPathCreateRequest(request.parent, request.source.expected.rawName, request.operationId, request.source.interpretation,
            request.maxDirectoryEntries, request.maxPayloadBytes, request.afterOwnDirectoryRead), request.source, retain))
    }
    private fun writer(request: ObservedPathCreateRequest, replacing: ObservedPathSource?, retain: suspend (ObservedPathOutput) -> Unit): ObservedPathStreamWriter {
        opens++
        val path = disk.path(request.parent.location).resolve(request.rawName); val location = disk.location(path)
        var channel = replacing?.let { FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS) }
        return object : ObservedPathStreamWriter {
            var started = false; var count = 0L; var aborted = false; var closed = false
            suspend fun start() {
                if (started) return
                check(!aborted); beforeEffect?.invoke()
                if (replacing == null) { channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS); creates++ }
                else { observedPathMismatch(disk.entry(location), replacing)?.let { throw java.io.IOException("Original source changed") }; channel!!.truncate(0); truncates++ }
                withContext(NonCancellable) { beforeCapture?.invoke(); retain(ObservedPathOutput(id, request.operationId, location, interpretation = request.interpretation)) }
                started = true
            }
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                require(length.toLong() <= request.maxPayloadBytes - count); start()
                val bytes = ByteBuffer.wrap(buffer, offset, length); while (bytes.hasRemaining()) check(channel!!.write(bytes) > 0)
                count += length
            }
            override suspend fun finish(): ObservedPathMutationReceipt {
                start(); channel!!.force(true); channel!!.close(); channel = null
                FileChannel.open(path.parent, StandardOpenOption.READ).use { it.force(true) }
                val actual = disk.entry(location); val parent = disk.entry(request.parent.location)
                return ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(location, PathObservation.from(actual), request.interpretation),
                    ObservedPathDirectory(parent.location, PathObservation.from(parent)), listOf(ObservedPathCheck.SMB_NON_REPARSE_DISK_FILE_CHECKED, ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE) +
                        if (replacing == null) listOf(ObservedPathCheck.OWNED_EXCLUSIVE_FILE_CREATE) else emptyList()))
            }
            override fun abort() { aborted = true }
            override suspend fun closeAndJoin() { if (!closed) { channel?.close(); channel = null; closed = true; joins++ } }
        }
    }
}
