// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import android.net.Uri
import org.json.JSONObject

/**
 * An exact place a backend can list or operate on. Each kind keeps its native
 * identity: local paths stay paths, document-provider locations stay URIs and are
 * never turned into invented filesystem paths, archive members are addressed by
 * their container plus member path, remote paths are qualified by a saved connection.
 */
sealed interface Location {
    /** Exact address shown to the user (never contains credentials). */
    val display: String

    /** Last path component, or a short label at a root. */
    val name: String

    /** Absolute local filesystem path. */
    data class Local(val path: String) : Location {
        init { require(path.startsWith("/")) { "Local path must be absolute" } }
        override val display get() = path
        override val name get() = if (path == "/") "/" else path.trimEnd('/').substringAfterLast('/')
    }

    /** A document inside a persisted Storage Access Framework tree grant. */
    data class Document(val treeUri: String, val documentId: String) : Location {
        override val display: String get() = documentUri().toString()
        override val name: String get() = documentId.substringAfterLast('/').substringAfterLast(':').ifEmpty { documentId }
        fun tree(): Uri = Uri.parse(treeUri)
        fun documentUri(): Uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree(), documentId)
    }

    /** A member inside an archive file. [path] is "/"-separated without a leading slash; "" is the archive root. */
    data class Archive(val container: Location, val path: String) : Location {
        override val display get() = container.display + "!/" + path
        override val name get() = if (path.isEmpty()) container.name else path.trimEnd('/').substringAfterLast('/')
    }

    /** A path on a saved remote connection (SFTP, SMB share, WebDAV collection). [path] is absolute ("/" = connection root). */
    data class Remote(
        val connectionId: String,
        val path: String,
        val label: String = connectionId,
        /** Null for legacy records. These require explicit re-binding before use. */
        val fingerprint: String? = null,
    ) : Location {
        override val display get() = label.trimEnd('/') + path
        override val name get() = if (path == "/") label else path.trimEnd('/').substringAfterLast('/')
    }

    fun toJson(): JSONObject = when (this) {
        is Local -> JSONObject().put("k", "local").put("path", path)
        is Document -> JSONObject().put("k", "doc").put("tree", treeUri).put("id", documentId)
        is Archive -> JSONObject().put("k", "archive").put("container", container.toJson()).put("path", path)
        is Remote -> JSONObject().put("k", "remote").put("conn", connectionId).put("path", path).put("label", label).put("fingerprint", fingerprint)
    }

    companion object {
        fun fromJson(o: JSONObject): Location = when (o.getString("k")) {
            "local" -> Local(o.getString("path"))
            "doc" -> Document(o.getString("tree"), o.getString("id"))
            "archive" -> Archive(fromJson(o.getJSONObject("container")), o.getString("path"))
            "remote" -> Remote(o.getString("conn"), o.getString("path"), o.optString("label", o.getString("conn")),
                o.optString("fingerprint", "").ifEmpty { null })
            else -> throw IllegalArgumentException("Unknown location kind")
        }
    }
}

/** Joins a "/"-separated parent path and a single child name. */
fun joinPath(parent: String, name: String): String = when {
    parent.isEmpty() -> name
    parent.endsWith("/") -> parent + name
    else -> "$parent/$name"
}

/** Parent of an absolute "/"-separated path, or null at "/". */
fun parentPath(path: String): String? {
    if (path == "/" || path.isEmpty()) return null
    val trimmed = path.trimEnd('/')
    val i = trimmed.lastIndexOf('/')
    return if (i <= 0) "/" else trimmed.substring(0, i)
}

/** Rejects names that would not stay a single entry in the parent directory. */
fun validateName(name: String) {
    if (name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\u0000')) {
        throw FsException(FsError.INVALID, "Invalid name: \"${visibleName(name)}\"")
    }
}

/**
 * Display form of a name: control characters and characters that change text direction are shown as
 * escapes, the original stays untouched for operations.
 */
fun visibleName(name: String): String {
    if (name.none(::isHidden)) return name
    val sb = StringBuilder()
    for (ch in name) {
        when {
            ch == '\n' -> sb.append("\\n")
            ch == '\t' -> sb.append("\\t")
            ch == '\r' -> sb.append("\\r")
            isHidden(ch) -> sb.append("\\u%04x".format(ch.code))
            else -> sb.append(ch)
        }
    }
    return sb.toString()
}

/** [visibleName] for a message that can hold names, for example an error. Its line breaks stay. */
fun visibleText(text: String): String = text.split('\n').joinToString("\n", transform = ::visibleName)

/** Not joiners: Persian and emoji names need them, and they do not reorder text. */
private fun isHidden(ch: Char) = ch.isISOControl() || ch == '\u2028' || ch == '\u2029' ||
    ch in '\u202a'..'\u202e' || ch in '\u2066'..'\u2069' || ch == '\u200e' || ch == '\u200f' || ch == '\u061c'
