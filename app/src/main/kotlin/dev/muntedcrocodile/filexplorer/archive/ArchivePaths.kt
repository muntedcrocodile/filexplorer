// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

/** Result of checking a member name stored in an archive. */
sealed interface MemberPath {
    /** Safe relative path: "/"-separated, no empty, "." or ".." segments, no leading slash. */
    data class Safe(val path: String) : MemberPath
    /** The archive's own top directory ("./", "/" or ""), which maps onto the destination itself. */
    data object Root : MemberPath
    /** A name that would land outside the destination; [reason] is shown to the user. */
    data class Unsafe(val reason: String) : MemberPath
}

/** Path rules shared by browsing and extraction, so both treat the same members as unsafe. */
object ArchivePaths {
    fun normalize(raw: String): MemberPath {
        if (raw.contains('\u0000')) return MemberPath.Unsafe("name contains a NUL character")
        if (raw.startsWith("/")) {
            return if (raw.all { it == '/' || it == '.' } && !raw.contains("..")) MemberPath.Root
            else MemberPath.Unsafe("absolute path")
        }
        val parts = ArrayList<String>()
        for (segment in raw.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> return MemberPath.Unsafe("path goes outside the archive (\"..\")")
                else -> parts.add(segment)
            }
        }
        return if (parts.isEmpty()) MemberPath.Root else MemberPath.Safe(parts.joinToString("/"))
    }

    /** Normalized path or null when unsafe/root. */
    fun safeOrNull(raw: String): String? = (normalize(raw) as? MemberPath.Safe)?.path

    /**
     * Checks a symbolic link stored at [linkPath] (safe, relative to the destination) pointing to [target].
     * Returns null when the target resolves inside the destination, otherwise the reason it is rejected.
     * The check is lexical; extraction additionally never writes through a link, so a link cannot be
     * used as a path component to reach outside.
     */
    fun linkEscape(linkPath: String, target: String): String? {
        if (target.isEmpty()) return "empty link target"
        if (target.contains('\u0000')) return "link target contains a NUL character"
        if (target.startsWith("/")) return "link points to an absolute path"
        val stack = ArrayList(parentOf(linkPath)?.split('/') ?: emptyList())
        for (segment in target.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isEmpty()) return "link points outside the destination"
                    stack.removeAt(stack.size - 1)
                }
                else -> stack.add(segment)
            }
        }
        return null
    }

    /** Resolves a link target inside the archive (for opening linked members). Null when it leaves the archive. */
    fun resolveInside(linkPath: String, target: String): String? {
        if (linkEscape(linkPath, target) != null) return null
        val stack = ArrayList(parentOf(linkPath)?.split('/') ?: emptyList())
        for (segment in target.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> stack.removeAt(stack.size - 1)
                else -> stack.add(segment)
            }
        }
        return stack.joinToString("/")
    }

    fun parentOf(path: String): String? = path.lastIndexOf('/').let { if (it < 0) null else path.substring(0, it) }

    fun nameOf(path: String): String = path.substringAfterLast('/')

    /** True when [path] is [ancestor] itself or lies below it. "" is the archive root. */
    fun isWithin(path: String, ancestor: String): Boolean =
        ancestor.isEmpty() || path == ancestor || path.startsWith("$ancestor/")
}
