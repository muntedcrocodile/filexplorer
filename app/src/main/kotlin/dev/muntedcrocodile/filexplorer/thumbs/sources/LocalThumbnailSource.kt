// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.SourcePlan
import dev.muntedcrocodile.filexplorer.thumbs.ThumbKey
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** Skip reasons shared by the local and document sources (shown to TalkBack and in details). */
object SkipReasons {
    const val FOLDER = "Folder"
    const val SYMLINK = "Symbolic link"
    const val NOT_REGULAR = "Not a regular file"
    const val APK_ON_PROVIDER = "No app icons for document-provider files"
}

/** Shared entry-type gate: only plain files are worth a thumbnail. */
internal fun regularFilePlan(entry: Entry): SourcePlan.Skip? = when (entry.type) {
    EntryType.FILE -> null
    EntryType.DIRECTORY -> SourcePlan.Skip(SkipReasons.FOLDER)
    EntryType.SYMLINK -> SourcePlan.Skip(SkipReasons.SYMLINK)
    else -> SourcePlan.Skip(SkipReasons.NOT_REGULAR)
}

/**
 * Part of the key of text thumbnails. Change it when they are drawn in another way, so that saved ones are not used
 * again. "2": a binary file has none.
 */
private const val TEXT_VERSION = "2"

internal fun keyFor(scope: String, entry: Entry, px: Int) = ThumbKey(
    scope = scope,
    identity = entry.location.toJson().toString(),
    size = entry.size,
    modified = entry.modified,
    // Not without a time: a key with a version counts as one that shows changes, and its thumbnail is saved.
    version = TEXT_VERSION.takeIf { entry.modified != null && ThumbKinds.classify(entry.name, entry.mimeType) == ThumbKind.TEXT },
    px = px,
)

/**
 * Thumbnails for [Location.Local] entries: images, video frames, PDF first pages, APK icons,
 * text heads and embedded audio art. Each load re-checks the file at open time through
 * [files] (regular files only, no symlink follow, non-blocking open) and decodes from that
 * descriptor. Reads are bounded; nothing is written.
 */
class LocalThumbnailSource(
    private val decoders: ThumbDecoders,
    private val files: LocalFiles = FdIo.local,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ThumbnailSource {

    override fun plan(entry: Entry): SourcePlan {
        if (entry.location !is Location.Local) return SourcePlan.NotMine
        regularFilePlan(entry)?.let { return it }
        ThumbKinds.classify(entry.name, entry.mimeType) ?: return SourcePlan.Skip(ThumbKinds.NO_THUMBNAIL)
        return SourcePlan.Try
    }

    override fun keyOf(entry: Entry, px: Int): ThumbKey = keyFor(ThumbKey.SCOPE_LOCAL, entry, px)

    override suspend fun load(entry: Entry, px: Int): Bitmap? {
        require(px > 0) { "px must be positive" }
        if (plan(entry) != SourcePlan.Try) return null
        val path = (entry.location as Location.Local).path
        val kind = ThumbKinds.classify(entry.name, entry.mimeType) ?: return null
        return blockingCancellable(dispatcher) {
            files.openRegular(path)?.use { file ->
                if (kind == ThumbKind.TEXT) {
                    val lines = TextHead.lines(file.readHead(TextHead.MAX_BYTES))
                    if (lines.all { it.isBlank() }) null else decoders.textTile(lines, px)
                } else {
                    decoders.decode(kind, file.fd, px)
                }
            }
        }
    }
}
