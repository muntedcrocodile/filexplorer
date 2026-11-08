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
    suspend fun bytes(chunkBytes: Int = 64 * 1024, emit: suspend (ByteArray) -> Unit): Outcome<Unit> = withContext(Dispatchers.IO) { result {
        require(chunkBytes in 1..64 * 1024)
        workspace.openRead(source.location, source.evidence, 0).get().use { reader ->
            val buffer = ByteArray(chunkBytes)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = reader.read(buffer); if (n < 0) break
                if (n == 0) fail(FailureCode.IO, "Reader made no progress")
                emit(buffer.copyOf(n))
            }
        }
        recheck()
    } }
    private suspend fun recheck() {
        val actual = workspace.inspect(source.location).get().evidence
        if (source.evidence.objectToken != null && source.evidence.revisionToken != null) checkEvidence(actual, source.evidence)
        else if (actual != source.evidence) fail(FailureCode.CHANGED, "Viewer source metadata changed; stable revision unavailable")
    }
    suspend fun text(choice: EncodingChoice = EncodingChoice.AutoUnicode, emit: suspend (ViewerTextChunk) -> Unit): Outcome<Unit> = withContext(Dispatchers.IO) { result {
        workspace.openRead(source.location, source.evidence, 0).get().use { reader ->
            // Probe four bytes without assuming a provider fills a requested buffer.
            val prefix = ByteArray(4); var used = 0; var eof = false
            while (used < prefix.size) { currentCoroutineContext().ensureActive(); val n = reader.read(prefix, used, prefix.size - used); if (n < 0) { eof = true; break }; if (n == 0) fail(FailureCode.IO, "Reader made no progress"); used += n }
            val first = prefix.copyOf(used)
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
                if (!eof && input.hasRemaining()) {
                    val count = reader.read(input.array(), input.position(), input.remaining())
                    if (count < 0) eof = true else if (count == 0) fail(FailureCode.IO, "Reader made no progress") else input.position(input.position() + count)
                }
                input.flip()
                val decoded = decoder.decode(input, output, eof)
                if (decoded.isError) decoded.throwException()
                deliver(); input.compact()
                if (eof && decoded.isUnderflow) break
                if (!eof && input.position() == input.capacity()) fail(FailureCode.UNSUPPORTED, "Encoding requires more than the bounded decode buffer")
            }
            while (true) { currentCoroutineContext().ensureActive(); val flushed = decoder.flush(output); if (flushed.isError) flushed.throwException(); deliver(); if (flushed.isUnderflow) break }
        }
        recheck()
    } }
}
