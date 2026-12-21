// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.SourcePlan

/** The only content kinds fetched for remote thumbnails (spec #15: images, video and PDF). */
enum class RemoteThumbKind { IMAGE, VIDEO, PDF }

/**
 * Which remote entries get a thumbnail. Remote thumbnails are "Always" (no Wi-Fi gating);
 * files over [MAX_BYTES] or of unknown size are skipped. Never does I/O.
 *
 * [kindOf] classifies an entry. TODO(GV-2 join): the lead replaces [RemoteThumbKinds.byName]
 * with GV-2's `ThumbKinds` from thumbs/sources, mapped onto [RemoteThumbKind].
 */
class RemoteThumbPolicy(val kindOf: (Entry) -> RemoteThumbKind? = RemoteThumbKinds::byName) {

    fun plan(entry: Entry): SourcePlan {
        if (entry.location !is Location.Remote) return SourcePlan.NotMine
        when (entry.type) {
            EntryType.FILE -> Unit
            EntryType.DIRECTORY -> return SourcePlan.Skip(FOLDER)
            EntryType.SYMLINK -> return SourcePlan.Skip(LINK)
            else -> return SourcePlan.Skip(NOT_REGULAR)
        }
        if (kindOf(entry) == null) return SourcePlan.Skip(UNSUPPORTED)
        val size = entry.size ?: return SourcePlan.Skip(SIZE_UNKNOWN)
        if (size > MAX_BYTES) return SourcePlan.Skip(TOO_LARGE)
        if (size <= 0) return SourcePlan.Skip(EMPTY)
        return SourcePlan.Try
    }

    companion object {
        /** Owner-approved "Skip remote files larger than: 25 MB"; also the per-thumbnail read budget. */
        const val MAX_BYTES: Long = 25L * 1024 * 1024
        /** Owner-approved "Remote fetches at once: 2 parallel". */
        const val MAX_PARALLEL = 2

        const val TOO_LARGE = "Larger than 25 MB: not fetched for a thumbnail"
        const val SIZE_UNKNOWN = "Size unknown"
        const val UNSUPPORTED = "No remote preview for this type"
        const val FOLDER = "Folder"
        const val LINK = "Link: not followed for a thumbnail"
        const val NOT_REGULAR = "Not a regular file"
        const val EMPTY = "Empty file"
    }
}

/** Stand-in classifier until GV-2's `ThumbKinds` is joined (see [RemoteThumbPolicy]). */
object RemoteThumbKinds {
    private val images = setOf("jpg", "jpeg", "jpe", "png", "webp", "gif", "bmp", "heic", "heif", "avif")
    private val videos = setOf("mp4", "m4v", "mov", "3gp", "3g2", "webm", "mkv")

    fun byName(entry: Entry): RemoteThumbKind? {
        val mime = entry.mimeType?.lowercase()
        when {
            mime == null -> Unit
            mime == "application/pdf" -> return RemoteThumbKind.PDF
            mime.startsWith("image/") -> return RemoteThumbKind.IMAGE
            mime.startsWith("video/") -> return RemoteThumbKind.VIDEO
        }
        val ext = entry.name.substringAfterLast('.', "").lowercase()
        return when {
            ext.isEmpty() || entry.name.startsWith(".") && entry.name.indexOf('.', 1) < 0 -> null
            ext == "pdf" -> RemoteThumbKind.PDF
            ext in images -> RemoteThumbKind.IMAGE
            ext in videos -> RemoteThumbKind.VIDEO
            else -> null
        }
    }
}
