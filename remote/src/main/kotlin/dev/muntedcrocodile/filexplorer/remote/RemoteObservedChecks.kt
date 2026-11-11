package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

internal fun observedCheck(entry: DirectoryEntry, source: ObservedPathSource, afterRead: Boolean = false) {
    observedPathMismatch(entry, source, afterRead)?.let { throw SftpIoException(it) }
}
internal fun observedKind(source: ObservedPathSource, expected: ObservedPathInterpretation) {
    if (source.interpretation != expected || !expected.accepts(source.location)) unsupported("Explicit protocol interpretation required; no strict fallback")
}
internal fun observedPath(loc: Location.Remote, limits: ObservedRemoteLimits, directory: Boolean = false) {
    val path = loc.path.value
    val bytes = try { Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT).encode(CharBuffer.wrap(path)).remaining() }
        catch (_: Exception) { reject(FailureCode.INVALID_INPUT, "Unencodable observed path") }
    if (bytes > 16384 || path.contains('\u0000') || path.contains("//") || (!directory && path.endsWith('/')) ||
        path.split('/').drop(1).filter { it.isNotEmpty() }.let { it.size > limits.maxComponents || it.any { part -> part in setOf(".", "..") || part.toByteArray(Charsets.UTF_8).size > 4096 } })
        reject(FailureCode.INVALID_INPUT, "Unsupported observed path spelling/limit; never normalized")
}
internal fun observedParent(source: Location.Remote, parent: Location.Remote) {
    if (source.endpoint != parent.endpoint || source.path.value.substringBeforeLast('/').ifEmpty { "/" } != parent.path.value.trimEnd('/').ifEmpty { "/" })
        reject(FailureCode.INVALID_INPUT, "Observed parent is not exact direct parent")
}
