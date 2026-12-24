// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

/** Content kinds that can have a thumbnail. Anything else shows its type icon. */
enum class ThumbKind { IMAGE, VIDEO, PDF, APK, TEXT, AUDIO }

/**
 * Pure type classifier shared by the local, document and remote sources. The file-name
 * extension decides; the reported MIME type breaks ties for ambiguous extensions and
 * classifies names whose extension is missing or unknown. Never does I/O.
 */
object ThumbKinds {
    const val NO_THUMBNAIL = "No thumbnail for this type"

    private val byExtension: Map<String, ThumbKind> = buildMap {
        listOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif", "bmp").forEach { put(it, ThumbKind.IMAGE) }
        listOf("mp4", "m4v", "mkv", "webm", "mov", "3gp").forEach { put(it, ThumbKind.VIDEO) }
        put("pdf", ThumbKind.PDF)
        put("apk", ThumbKind.APK)
        listOf(
            "txt", "md", "log", "csv", "tsv", "json", "xml", "yaml", "yml", "toml", "ini", "conf", "kt", "kts",
            "java", "c", "h", "cpp", "py", "sh", "js", "ts", "html", "css", "sql", "gradle", "properties",
        ).forEach { put(it, ThumbKind.TEXT) }
        listOf("mp3", "flac", "m4a", "ogg", "opus", "wav").forEach { put(it, ThumbKind.AUDIO) }
    }

    /** Extensions that name more than one kind; the MIME type picks when it is specific. */
    private val ambiguous = setOf(
        "ts", // TypeScript or MPEG transport stream
        "ogg", // Vorbis audio or Theora video
        "3gp", // video or audio-only
    )

    /** Lower-case extension after the last dot, or null for none, dotfiles (".bashrc") and a trailing dot. */
    fun extensionOf(name: String): String? {
        val base = name.trimEnd('/').substringAfterLast('/')
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot == base.length - 1) return null
        return base.substring(dot + 1).lowercase()
    }

    /** Kind from a MIME type alone, or null when it names nothing previewable. */
    fun kindOfMime(mimeType: String?): ThumbKind? {
        val m = mimeType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            m == "image/svg+xml" -> null // vector; no platform decoder
            m.startsWith("image/") -> ThumbKind.IMAGE
            m.startsWith("video/") -> ThumbKind.VIDEO
            m.startsWith("audio/") -> ThumbKind.AUDIO
            m == "application/pdf" -> ThumbKind.PDF
            m == "application/vnd.android.package-archive" -> ThumbKind.APK
            m.startsWith("text/") -> ThumbKind.TEXT
            m == "application/json" || m == "application/xml" || m == "application/x-sh" ||
                m == "application/javascript" || m == "application/sql" || m == "application/toml" ||
                m == "application/yaml" || m == "application/x-yaml" -> ThumbKind.TEXT
            else -> null
        }
    }

    /** The thumbnail kind for [name], with [mimeType] as tiebreak, or null for "no thumbnail". */
    fun classify(name: String, mimeType: String? = null): ThumbKind? {
        val ext = extensionOf(name)
        val byExt = ext?.let { byExtension[it] }
        val byMime = kindOfMime(mimeType)
        return when {
            byExt == null -> byMime
            ext in ambiguous && byMime != null -> byMime
            else -> byExt
        }
    }
}
