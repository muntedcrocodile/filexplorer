package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction.REPORT

internal class InvalidContentReadCount : Exception()
internal class ContentProblem(val issue: SearchIssueCode, val failureCode: FailureCode) : Exception()
internal fun strong(actual: ObjectEvidence, expected: ObjectEvidence) {
    if (actual.objectToken == null || actual.revisionToken == null || expected.objectToken == null || expected.revisionToken == null)
        throw ContentProblem(SearchIssueCode.WEAK_CONTENT_EVIDENCE, FailureCode.UNSUPPORTED)
    if (actual.objectToken != expected.objectToken || actual.revisionToken != expected.revisionToken)
        throw ContentProblem(SearchIssueCode.CHANGED_SOURCE, FailureCode.CHANGED)
}
/** Reads only through the facade with exact expected evidence. No line/file buffering or weak fallback. */
internal class ContentScanner(private val workspace: FileWorkspace) {
    suspend fun scan(entry: DirectoryEntry, query: LiteralContentQuery,
        read: suspend (ContentReader, ByteArray, Int, Int) -> Int): Pair<Long?, ObservedObject> {
        val before = workspace.inspect(entry.location).get()
        if (before.location != entry.location) throw ContentProblem(SearchIssueCode.CHANGED_SOURCE, FailureCode.CHANGED)
        strong(before.evidence, entry.evidence)
        if (before.metadata.type !is Metadata.Reported || before.metadata.type.valueOrNull() != EntryType.REGULAR_FILE)
            throw ContentProblem(SearchIssueCode.CONTENT_READ, FailureCode.UNSUPPORTED)
        val needle = query.literal; val prefix = IntArray(needle.length)
        for (i in 1 until needle.length) { var j = prefix[i - 1]; while (j > 0 && needle[i] != needle[j]) j = prefix[j - 1]; if (needle[i] == needle[j]) j++; prefix[i] = j }
        var found: Long? = null; var chars = 0L; var matched = 0
        workspace.openRead(entry.location, entry.evidence, 0).get().useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }) { reader ->
            suspend fun checked(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = read(reader, buffer, offset, length)
                if (count < -1 || count > length || count == 0) throw InvalidContentReadCount()
                return count
            }
            val first = ByteArray(4); var used = 0; var eof = false
            while (used < first.size) {
                currentCoroutineContext().ensureActive()
                val n = checked(first, used, first.size - used)
                if (n < 0) { eof = true; break }; if (n == 0) throw ContentProblem(SearchIssueCode.CONTENT_READ, FailureCode.IO); used += n
            }
            if (used == 4 && ((first[0] == 0xFF.toByte() && first[1] == 0xFE.toByte() && first[2] == 0.toByte() && first[3] == 0.toByte()) ||
                (first[0] == 0.toByte() && first[1] == 0.toByte() && first[2] == 0xFE.toByte() && first[3] == 0xFF.toByte())))
                throw ContentProblem(SearchIssueCode.CONTENT_ENCODING, FailureCode.UNSUPPORTED)
            val bom = when {
                used >= 3 && first[0] == 0xEF.toByte() && first[1] == 0xBB.toByte() && first[2] == 0xBF.toByte() -> "UTF-8" to 3
                used >= 2 && first[0] == 0xFF.toByte() && first[1] == 0xFE.toByte() -> "UTF-16LE" to 2
                used >= 2 && first[0] == 0xFE.toByte() && first[1] == 0xFF.toByte() -> "UTF-16BE" to 2
                else -> null
            }
            val selected = when (query.encoding) { ContentEncoding.AUTO_UNICODE -> bom?.first ?: "UTF-8"; ContentEncoding.UTF8 -> "UTF-8"; ContentEncoding.UTF16_LE -> "UTF-16LE"; ContentEncoding.UTF16_BE -> "UTF-16BE" }
            if (bom != null && bom.first != selected) throw ContentProblem(SearchIssueCode.CONTENT_ENCODING, FailureCode.INVALID_INPUT)
            val decoder = Charset.forName(selected).newDecoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT)
            val input = ByteBuffer.allocate(8192); val output = CharBuffer.allocate(4096)
            input.put(first, bom?.second ?: 0, used - (bom?.second ?: 0))
            suspend fun consume() {
                output.flip()
                while (output.hasRemaining()) {
                    if (chars % 2048 == 0L) { currentCoroutineContext().ensureActive(); yield() }
                    val c = output.get()
                    if (c == '\u0000' || (c.code < 32 && c !in "\t\r\n\u000c")) throw ContentProblem(SearchIssueCode.CONTENT_ENCODING, FailureCode.UNSUPPORTED)
                    while (matched > 0 && c != needle[matched]) matched = prefix[matched - 1]
                    if (c == needle[matched]) matched++
                    if (matched == needle.length) { found = chars + 1 - matched; break }
                    chars++
                }
                output.clear()
            }
            while (found == null) {
                currentCoroutineContext().ensureActive()
                input.flip(); val decoded = decoder.decode(input, output, eof)
                if (decoded.isError) decoded.throwException()
                consume(); input.compact()
                if (found != null || (eof && decoded.isUnderflow)) break
                if (decoded.isUnderflow && !eof) {
                    if (!input.hasRemaining()) throw ContentProblem(SearchIssueCode.CONTENT_ENCODING, FailureCode.UNSUPPORTED)
                    val count = checked(input.array(), input.position(), input.remaining())
                    if (count < 0) eof = true else if (count == 0) throw ContentProblem(SearchIssueCode.CONTENT_READ, FailureCode.IO) else input.position(input.position() + count)
                }
            }
            if (found == null) while (true) {
                currentCoroutineContext().ensureActive(); val flushed = decoder.flush(output); if (flushed.isError) flushed.throwException(); consume()
                if (found != null || flushed.isUnderflow) break
            }
        }
        val after = workspace.inspect(entry.location).get()
        if (after.location != entry.location) throw ContentProblem(SearchIssueCode.CHANGED_SOURCE, FailureCode.CHANGED)
        strong(after.evidence, entry.evidence)
        return found to ObservedObject(after.location, after.evidence)
    }
}
