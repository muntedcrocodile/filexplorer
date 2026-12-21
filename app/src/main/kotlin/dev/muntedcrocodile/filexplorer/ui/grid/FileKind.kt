// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import java.util.Locale

/** Display-only file kind for type icons (mock v1 Thumb.tsx); not used to choose decoders. */
internal enum class FileKind { DIRECTORY, SYMLINK, IMAGE, VIDEO, AUDIO, PDF, APK, ARCHIVE, TEXT, OTHER }

internal object FileKinds {
    private val image = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "dng", "avif", "svg", "tif", "tiff")
    private val video = setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v", "wmv")
    private val audio = setOf("mp3", "flac", "ogg", "opus", "m4a", "wav", "aac", "wma", "mid", "midi")
    private val archive = setOf("zip", "tar", "gz", "tgz", "bz2", "tbz2", "xz", "txz", "7z", "rar", "zst", "lz4", "jar", "cpio")
    private val text = setOf(
        "txt", "md", "json", "xml", "csv", "log", "kt", "kts", "java", "py", "js", "ts", "sh", "yml", "yaml", "toml",
        "ini", "conf", "cfg", "html", "htm", "css", "c", "h", "cpp", "hpp", "rs", "go", "rb", "pl", "lua", "sql", "gradle", "properties",
    )

    /** Lower-case text after the last dot, or "" for none and for dotfiles without another dot. */
    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot <= 0 || dot == name.length - 1) "" else name.substring(dot + 1).lowercase(Locale.ROOT)
    }

    fun of(entry: Entry): FileKind {
        if (entry.type == EntryType.SYMLINK) return FileKind.SYMLINK
        if (entry.isDirectory) return FileKind.DIRECTORY
        val mime = entry.mimeType?.lowercase(Locale.ROOT).orEmpty()
        val ext = extension(entry.name)
        return when {
            ext == "apk" || mime == "application/vnd.android.package-archive" -> FileKind.APK
            ext == "pdf" || mime == "application/pdf" -> FileKind.PDF
            ext in image || mime.startsWith("image/") -> FileKind.IMAGE
            ext in video || mime.startsWith("video/") -> FileKind.VIDEO
            ext in audio || mime.startsWith("audio/") -> FileKind.AUDIO
            ext in archive -> FileKind.ARCHIVE
            ext in text || mime.startsWith("text/") -> FileKind.TEXT
            else -> FileKind.OTHER
        }
    }

    /** Label under a type icon: the extension (max 5 chars), "link" for symlinks, none for folders. */
    fun label(entry: Entry, kind: FileKind): String = when (kind) {
        FileKind.DIRECTORY -> ""
        FileKind.SYMLINK -> "link"
        else -> extension(entry.name).take(5)
    }
}
