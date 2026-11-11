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
    external fun unlinkAlias0(parentFd: Int, name: ByteArray): Long
    external fun rename0(fromFd: Int, from: ByteArray, toFd: Int, to: ByteArray): Long
    private fun component(value: String): ByteArray {
        rawComponent(value)
        if (value.length > 65536) fail(FailureCode.INVALID_INPUT, "Mutation name exceeds component budget")
        return try {
            val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
            if (encoded.remaining() > 65536) fail(FailureCode.INVALID_INPUT, "Mutation name exceeds component budget")
            ByteArray(encoded.remaining()).also { encoded.get(it) }
        } catch (_: CharacterCodingException) { unsupported("Mutation name cannot be represented losslessly as UTF8") }
    }
    fun rename(fromFd: Int, from: String, toFd: Int, to: String) {
        val oldName = component(from); val newName = component(to)
        if (!available) unsupported("Native no-replace rename unavailable")
        val result = try { rename0(fromFd, oldName, toFd, newName) }
        catch (_: UnsatisfiedLinkError) { unsupported("Native no-replace entrypoint unavailable") }
        catch (_: LinkageError) { fail(FailureCode.AMBIGUOUS_OUTCOME, "Unexpected native rename outcome; reconcile") }
        acceptResult(result)
    }
    fun unlinkAlias(parentFd: Int, name: String) {
        val encoded = component(name)
        if (!available) unsupported("Native file-only alias unlink unavailable")
        val result = try { unlinkAlias0(parentFd, encoded) }
        catch (_: UnsatisfiedLinkError) { unsupported("Native alias unlink entrypoint unavailable") }
        catch (_: LinkageError) { fail(FailureCode.AMBIGUOUS_OUTCOME, "Unexpected native unlink outcome; reconcile") }
        acceptResult(result)
    }
    private fun acceptResult(result: Long) {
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
        fail(code, "Native bound mutation refused or uncertain (errno $error); no fallback attempted")
    }
}
