// Host fixture adapted from existing editor test source; no production authority.
package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** Real isolated host bytes/channels only. Controlled private test ancestry, not production
 * Local/Android FD/SAF/protocol confinement or cancellation acceptance. */
internal class NativeDraftObservedFiles(val disk: DiskBackend, private val base: FileWorkspace): FileWorkspace by base {
    var opens = 0
    var failClose = false
    var falseCloseSuccess = false
    var invalidCount: Int? = null
    var beforeAcquire: (suspend () -> Unit)? = null
    var beforeRead: (suspend () -> Unit)? = null
    var afterOpen: (suspend () -> Unit)? = null
    // Test-only honest absence of access-time metadata, for independent repeated-save tests.
    var reportAccess = true
    val live = linkedMapOf<ObservedReadId, Reader>()
    suspend fun observation(location: Location): DirectoryEntry {
        val entry = base.inspect(location).get()
        val access = Files.readAttributes(disk.path(location), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).lastAccessTime().toInstant()
        return entry.copy(metadata = entry.metadata.copy(accessed = if(reportAccess) Metadata.Reported(access) else Metadata.Unknown(UnknownReason.UNSUPPORTED)))
    }
    inner class Reader(val request: ObservedReadRequest): OwnedObservedRead {
        override val id = ObservedReadId(UUID.randomUUID().toString())
        var channel: FileChannel? = null
        var state = ObservedReadState.OPENING
        var bytes = 0L; var calls = 0L; var eof = false
        var before: DirectoryEntry? = null; var receipt: ObservedReadReceipt? = null
        var failure: Failure? = null
        override fun snapshot() = ObservedReadSnapshot(id, request, state, bytes, calls, eof, receipt, failure)
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            require(state == ObservedReadState.OPEN && length > 0 && offset >= 0 && offset <= buffer.size-length)
            val allowed = minOf(length.toLong(), request.maxObservedBytes - bytes).toInt()
            if (allowed <= 0) fail(FailureCode.UNSUPPORTED, "Test owned allowance exhausted")
            currentCoroutineContext().ensureActive(); calls++
            beforeRead?.invoke()
            invalidCount?.let { return it }
            val count = channel!!.read(ByteBuffer.wrap(buffer, offset, allowed))
            if (count > 0) bytes += count else if (count == -1) eof = true
            return count
        }
        override suspend fun finish(): Outcome<ObservedReadReceipt> {
            val after = observation(request.source.location)
            observedPathMismatch(after, request.source, afterRead = calls > 0)?.let { return Outcome.Failed(it) }
            receipt = ObservedReadReceipt(id,request,before,after,bytes,calls,eof,listOf(
                ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ,ObservedReadCheck.ACTUAL_ELIGIBILITY_ON_OWNED_READER,
                ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ,ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE))
            state=ObservedReadState.FINISHED
            return Outcome.Success(receipt!!)
        }
        override fun abort() { /* No worker/task: closeAndJoin settles the actual synchronous channel. */ }
        override suspend fun closeAndJoin(): Outcome<Unit> {
            if (falseCloseSuccess) return Outcome.Success(Unit) // hostile no-op probe, leaves actual FD/state untouched
            if (failClose) {
                failure=Failure(FailureCode.IO,"Controlled actual channel remains open");state=ObservedReadState.CLOSE_FAILED
                return Outcome.Failed(failure!!)
            }
            channel?.close();channel=null;state=ObservedReadState.CLOSED;live.remove(id)
            return Outcome.Success(Unit)
        }
    }
    override suspend fun openReadObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        require(request.maxObservedBytes > 0 && request.offsetBytes == 0L)
        val reader=Reader(request); live[reader.id]=reader
        retain(reader) // actual holder BEFORE metadata/channel acquisition or suspension
        opens++
        beforeAcquire?.invoke()
        val before=observation(request.source.location)
        observedPathMismatch(before,request.source)?.let{return Outcome.Failed(it)}
        if (before.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Test path not regular"))
        reader.before=before
        reader.channel=FileChannel.open(disk.path(request.source.location), StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)
        afterOpen?.invoke()
        reader.state=ObservedReadState.OPEN
        return Outcome.Success(Unit)
    }
}

private fun <T> Outcome<T>.get():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw java.io.IOException(failure.code.name)}
private fun fail(code:FailureCode,message:String):Nothing=throw java.io.IOException("$code: $message")
