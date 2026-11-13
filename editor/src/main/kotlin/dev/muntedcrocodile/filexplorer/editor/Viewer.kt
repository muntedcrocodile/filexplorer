package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction.REPORT

/** Chunks may split logical lines; no readLine or whole-file/whole-line buffer. Raw newlines survive. */
data class ViewerTextChunk(val text: String, val characterOffset: Long, val startLine: Long, val startColumn: Long) {
    override fun toString() = "ViewerTextChunk(offset=$characterOffset, length=${text.length})"
}
class StreamedViewer internal constructor(private val workspace: FileWorkspace, val source: ObservedObject) {
    private class BoundedReader(private val actual: ContentReader, private val maximum: Long, private val progress: (Long) -> Unit) {
        private var consumed = 0L
        private var reserved = 0L
        suspend fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size): Int {
            currentCoroutineContext().ensureActive()
            require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
            if (length == 0) return 0
            if (reserved >= maximum) throw ViewerSourceLimit()
            val requested = minOf(length.toLong(), maximum - reserved, 65536L).toInt()
            reserved = Math.addExact(reserved, requested.toLong()) // own allowance BEFORE external IO
            val n = actual.read(buffer, offset, requested)
            if (n < -1 || n > requested || n == 0) fail(FailureCode.IO, "Viewer reader returned an invalid byte count")
            reserved -= requested - maxOf(n, 0) // short/EOF returns account only observed content
            if (n > 0) {
                consumed = try { Math.addExact(consumed, n.toLong()) } catch (_: ArithmeticException) { fail(FailureCode.IO, "Viewer byte progress overflow") }
                progress(consumed)
            }
            return n
        }
    }
    private suspend fun limited(action: suspend () -> Unit) { try { action() } catch (_: ViewerSourceLimit) { fail(FailureCode.UNSUPPORTED, "Viewer observed-content byte limit reached; partial result, EOF not established") } }
    // Forwarders preserve positional emit and trailing-lambda callers.
    suspend fun bytes(chunkBytes: Int = 64 * 1024, emit: suspend (ByteArray) -> Unit): Outcome<Unit> = bytes(chunkBytes, Long.MAX_VALUE, {}, emit)
    suspend fun bytes(chunkBytes: Int = 64 * 1024, maxSourceBytes: Long, onReadBytes: (Long) -> Unit = {}, emit: suspend (ByteArray) -> Unit): Outcome<Unit> = withContext(Dispatchers.IO) { result { limited {
        require(chunkBytes in 1..64 * 1024 && maxSourceBytes >= 0)
        if (maxSourceBytes == 0L) throw ViewerSourceLimit()
        workspace.openRead(source.location, source.evidence, 0).get().useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }) { actual ->
            val reader = BoundedReader(actual, maxSourceBytes, onReadBytes)
            val buffer = ByteArray(chunkBytes)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = reader.read(buffer); if (n < 0) break
                if (n == 0) fail(FailureCode.IO, "Reader made no progress")
                emit(buffer.copyOf(n))
            }
        }
        recheck()
    } } }
    private suspend fun recheck() {
        val actual = workspace.inspect(source.location).get().evidence
        if (source.evidence.objectToken != null && source.evidence.revisionToken != null) checkEvidence(actual, source.evidence)
        else if (actual != source.evidence) fail(FailureCode.CHANGED, "Viewer source metadata changed; stable revision unavailable")
    }
    suspend fun text(choice: EncodingChoice = EncodingChoice.AutoUnicode, emit: suspend (ViewerTextChunk) -> Unit): Outcome<Unit> = text(choice, Long.MAX_VALUE, {}, emit)
    suspend fun text(choice: EncodingChoice = EncodingChoice.AutoUnicode, maxSourceBytes: Long, onReadBytes: (Long) -> Unit = {}, emit: suspend (ViewerTextChunk) -> Unit): Outcome<Unit> = withContext(Dispatchers.IO) { result { limited {
        require(maxSourceBytes >= 0)
        if (maxSourceBytes == 0L) throw ViewerSourceLimit()
        workspace.openRead(source.location, source.evidence, 0).get().useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }) { actual ->
            val reader = BoundedReader(actual, maxSourceBytes, onReadBytes)
            ViewerTextDecoder.decode(choice, reader::read, emit)
        }
        recheck()
    } } }
}

/** Shared bounded decoder consumes the supplied reader only; it never opens/reopens a source.
 * A byte limit is explicitly partial, not EOF: retain complete prefix text without flushing
 * an incomplete codepoint or classifying an incomplete BOM as invalid encoding. */
internal class ViewerSourceLimit : Exception()
internal object ViewerTextDecoder {
    suspend fun decode(choice: EncodingChoice, read: suspend (ByteArray, Int, Int) -> Int,
        emit: suspend (ViewerTextChunk) -> Unit) {
        // Probe four bytes without assuming a provider fills a requested buffer.
        val prefix = ByteArray(4); var used = 0; var eof = false; var exhausted = false
        while (used < prefix.size) {
            val n = try { read(prefix, used, prefix.size - used) } catch (_: ViewerSourceLimit) { exhausted = true; break }
            if (n < 0) { eof = true; break }; used += n
        }
        val first = prefix.copyOf(used)
        // Budget exhaustion is not EOF. A proper BOM prefix cannot yet select a
        // charset (or establish conflicting/unsupported encoding), even for an
        // explicit choice. Withhold ambiguous prefix bytes instead of decoding
        // them as text or reporting a false encoding error.
        if (exhausted && byteOrderMarks.any { mark -> first.size < mark.size && first.indices.all { first[it] == mark[it] } })
            throw ViewerSourceLimit()
        if (used == 4 && ((first[0] == 0xFF.toByte() && first[1] == 0xFE.toByte() && first[2] == 0.toByte() && first[3] == 0.toByte()) ||
            (first[0] == 0.toByte() && first[1] == 0.toByte() && first[2] == 0xFE.toByte() && first[3] == 0xFF.toByte()))) fail(FailureCode.UNSUPPORTED, "UTF-32 viewing unsupported")
        val format = TextCodec.format(first, choice)
        val decoder = Charset.forName(format.charsetName).newDecoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT)
        val input = ByteBuffer.allocate(8192); val output = CharBuffer.allocate(4096)
        input.put(first, TextCodec.prefix(format.bom).size, first.size - TextCodec.prefix(format.bom).size)
        var offset = 0L; var line = 1L; var column = 0L; var previousCR = false
        suspend fun deliver() {
            output.flip()
            if (output.hasRemaining()) {
                val text = output.toString(); emit(ViewerTextChunk(text, offset, line, column)); offset += text.length
                for (c in text) when (c) {
                    '\r' -> { line++; column = 0; previousCR = true }
                    '\n' -> { if (!previousCR) line++; column = 0; previousCR = false }
                    else -> { column++; previousCR = false }
                }
            }
            output.clear()
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            input.flip()
            val decoded = decoder.decode(input, output, eof)
            if (decoded.isError) decoded.throwException()
            deliver(); input.compact()
            if (eof && decoded.isUnderflow) break
            if (decoded.isOverflow) continue // drain complete buffered codepoints BEFORE another read
            if (exhausted) throw ViewerSourceLimit() // no EOF flush of an incomplete codepoint
            if (input.position() == input.capacity()) fail(FailureCode.UNSUPPORTED, "Encoding requires more than the bounded decode buffer")
            try {
                val count = read(input.array(), input.position(), input.remaining())
                if (count < 0) eof = true else input.position(input.position() + count)
            } catch (_: ViewerSourceLimit) { exhausted = true }
        }
        while (true) { currentCoroutineContext().ensureActive(); val flushed = decoder.flush(output); if (flushed.isError) flushed.throwException(); deliver(); if (flushed.isUnderflow) break }
    }

    private val byteOrderMarks = listOf(
        byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()),
        byteArrayOf(0xff.toByte(), 0xfe.toByte()), byteArrayOf(0xfe.toByte(), 0xff.toByte()),
        byteArrayOf(0, 0, 0xfe.toByte(), 0xff.toByte()), byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, 0),
    )
}
