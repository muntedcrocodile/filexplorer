package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction.REPORT

/** UTF-16 needs an explicit byte order or a BOM; legacy encodings are always caller-selected. */
sealed interface EncodingChoice {
    data object AutoUnicode : EncodingChoice
    data object Utf8 : EncodingChoice
    data object Utf16LE : EncodingChoice
    data object Utf16BE : EncodingChoice
    data class Legacy(val charsetName: String) : EncodingChoice
}
enum class ByteOrderMark { NONE, UTF8, UTF16_LE, UTF16_BE }
data class TextFormat(val charsetName: String, val bom: ByteOrderMark) {
    init {
        val name = Charset.forName(charsetName).name()
        require(name != "UTF-16" && !name.startsWith("UTF-32"))
        val expected = when (bom) { ByteOrderMark.NONE -> null; ByteOrderMark.UTF8 -> "UTF-8"; ByteOrderMark.UTF16_LE -> "UTF-16LE"; ByteOrderMark.UTF16_BE -> "UTF-16BE" }
        require(expected == null || Charset.forName(name) == Charset.forName(expected))
    }
}
data class DecodedText(val text: String, val format: TextFormat) { override fun toString() = "DecodedText(length=${text.length}, format=$format)" }
data class EditorLimits(val editingBytes: Int = 16 * 1024 * 1024, val historyBytes: Int = 8 * 1024 * 1024) {
    init { require(editingBytes in 1..64 * 1024 * 1024); require(historyBytes in 0..64 * 1024 * 1024) }
}
internal class EditorFailure(val failure: Failure) : Exception()
internal fun fail(code: FailureCode, message: String): Nothing = throw EditorFailure(Failure(code, message))
internal suspend fun <T> result(action: suspend () -> T): Outcome<T> = try {
    currentCoroutineContext().ensureActive(); Outcome.Success(action())
} catch (e: kotlinx.coroutines.CancellationException) { throw e
} catch (e: EditorFailure) { Outcome.Failed(e.failure)
} catch (e: java.nio.charset.CharacterCodingException) { Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid or unrepresentable text encoding"))
} catch (e: java.io.IOException) { Outcome.Failed(Failure(FailureCode.IO, "Editor private state or content IO failed"))
} catch (e: IllegalArgumentException) { Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid editor argument")) }
internal fun <T> Outcome<T>.get(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw EditorFailure(failure) }
internal fun checkEvidence(actual: ObjectEvidence, expected: ObjectEvidence) {
    if (actual.objectToken == null || actual.revisionToken == null || expected.objectToken == null || expected.revisionToken == null)
        fail(FailureCode.UNSUPPORTED, "Stable object identity and revision are required for this operation")
    if (actual.objectToken != expected.objectToken || actual.revisionToken != expected.revisionToken)
        fail(FailureCode.CHANGED, "External object identity or revision changed")
}

object TextCodec {
    internal fun prefix(bom: ByteOrderMark): ByteArray = when (bom) {
        ByteOrderMark.NONE -> byteArrayOf(); ByteOrderMark.UTF8 -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        ByteOrderMark.UTF16_LE -> byteArrayOf(0xFF.toByte(), 0xFE.toByte()); ByteOrderMark.UTF16_BE -> byteArrayOf(0xFE.toByte(), 0xFF.toByte())
    }
    internal fun detect(bytes: ByteArray): ByteOrderMark = when {
        bytes.size >= 3 && bytes.take(3) == prefix(ByteOrderMark.UTF8).toList() -> ByteOrderMark.UTF8
        bytes.size >= 2 && bytes.take(2) == prefix(ByteOrderMark.UTF16_LE).toList() -> ByteOrderMark.UTF16_LE
        bytes.size >= 2 && bytes.take(2) == prefix(ByteOrderMark.UTF16_BE).toList() -> ByteOrderMark.UTF16_BE
        else -> ByteOrderMark.NONE
    }
    internal fun format(firstBytes: ByteArray, choice: EncodingChoice): TextFormat {
        val bom = detect(firstBytes)
        val expected = when (bom) {
            ByteOrderMark.UTF8 -> "UTF-8"; ByteOrderMark.UTF16_LE -> "UTF-16LE"; ByteOrderMark.UTF16_BE -> "UTF-16BE"; ByteOrderMark.NONE -> null
        }
        val charset = when (choice) {
            EncodingChoice.AutoUnicode -> expected ?: "UTF-8"
            EncodingChoice.Utf8 -> "UTF-8"; EncodingChoice.Utf16LE -> "UTF-16LE"; EncodingChoice.Utf16BE -> "UTF-16BE"
            is EncodingChoice.Legacy -> Charset.forName(choice.charsetName).name().also {
                if (it.startsWith("UTF-16", true) || it.startsWith("UTF-32", true)) fail(FailureCode.INVALID_INPUT, "Use explicit Unicode byte order instead of a legacy Unicode alias")
            }
        }
        if (expected != null && Charset.forName(charset) != Charset.forName(expected))
            fail(FailureCode.INVALID_INPUT, "Selected encoding conflicts with the byte-order mark")
        return TextFormat(charset, bom)
    }
    fun decode(bytes: ByteArray, choice: EncodingChoice = EncodingChoice.AutoUnicode): DecodedText {
        // UTF-32 must not be mistaken for UTF-16 and edited with a changed representation.
        if (bytes.size >= 4 && ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() && bytes[2] == 0.toByte() && bytes[3] == 0.toByte()) ||
            (bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 0xFE.toByte() && bytes[3] == 0xFF.toByte())))
            fail(FailureCode.UNSUPPORTED, "UTF-32 editing is not supported")
        val format = format(bytes.take(4).toByteArray(), choice)
        val offset = prefix(format.bom).size
        val text = Charset.forName(format.charsetName).newDecoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        // Some legacy mappings are not bijective. Round-trip equality is required, not assumed.
        if (!encode(text, format).contentEquals(bytes)) fail(FailureCode.UNSUPPORTED, "Encoding does not round-trip these bytes exactly")
        return DecodedText(text, format)
    }
    fun encode(text: String, format: TextFormat): ByteArray {
        val payload = Charset.forName(format.charsetName).newEncoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT).encode(CharBuffer.wrap(text))
        val prefix = prefix(format.bom)
        return ByteArray(prefix.size + payload.remaining()).also { bytes -> prefix.copyInto(bytes); payload.get(bytes, prefix.size, payload.remaining()) }
    }
    fun looksBinary(text: String): Boolean = text.any { it == '\u0000' || (it.code < 32 && it !in "\t\r\n\u000c") }
    fun hasBinarySignature(bytes: ByteArray): Boolean = listOf("%PDF-", "GIF87a", "GIF89a", "PK\u0003\u0004", "\u007fELF", "SQLite format 3\u0000").any { magic ->
        val prefix = magic.toByteArray(Charsets.US_ASCII)
        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }
    }
}
