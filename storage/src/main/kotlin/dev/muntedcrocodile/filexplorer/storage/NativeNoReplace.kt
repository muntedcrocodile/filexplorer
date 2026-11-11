package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.FailureCode
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Private worker primitive. Call only with owned, held directory descriptors; never closes
 * them. NOREPLACE protects destination absence, not source identity/version. CHECKED only. */
internal object NativeNoReplace {
    private val available: Boolean by lazy {
        try { System.loadLibrary("filexplorer_storage_noreplace"); true }
        catch (_: LinkageError) { false }
        catch (_: SecurityException) { false }
    }
    external fun rename0(fromFd: Int, from: ByteArray, toFd: Int, to: ByteArray): Long
    private fun component(value: String): ByteArray {
        rawComponent(value)
        if (value.length > 65536) fail(FailureCode.INVALID_INPUT, "Rename name exceeds component budget")
        return try {
            val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
            if (encoded.remaining() > 65536) fail(FailureCode.INVALID_INPUT, "Rename name exceeds component budget")
            ByteArray(encoded.remaining()).also { encoded.get(it) }
        } catch (_: CharacterCodingException) { unsupported("Rename name cannot be represented losslessly as UTF8") }
    }
    fun rename(fromFd: Int, from: String, toFd: Int, to: String) {
        val oldName = component(from); val newName = component(to)
        if (!available) unsupported("Native no-replace rename unavailable")
        val result = try { rename0(fromFd, oldName, toFd, newName) }
        catch (_: UnsatisfiedLinkError) { unsupported("Native no-replace entrypoint unavailable") }
        catch (_: LinkageError) { fail(FailureCode.AMBIGUOUS_OUTCOME, "Unexpected native rename outcome; reconcile") }
        val error = (result and 0xffffffffL).toInt()
        val code = when ((result ushr 32).toInt()) {
            0 -> if (error == 0) return else FailureCode.AMBIGUOUS_OUTCOME
            1 -> FailureCode.CONFLICT
            2 -> FailureCode.UNSUPPORTED
            3 -> FailureCode.DENIED
            4 -> FailureCode.CHANGED
            5 -> FailureCode.INVALID_INPUT
            else -> FailureCode.AMBIGUOUS_OUTCOME
        }
        fail(code, "No-replace rename refused or uncertain (errno $error); no fallback attempted")
    }
}
