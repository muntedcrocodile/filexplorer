// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.sources.ThumbKind
import dev.muntedcrocodile.filexplorer.thumbs.sources.ThumbKinds

/** What one entry gets at one size, decided without I/O: a [ThumbState.Icon] at once, or a [ThumbLoad]. */
sealed interface ThumbPlan

/**
 * A regular file of a kind its location can preview. Only [thumbPlan] makes these, so a loader
 * never sees any other entry.
 */
class ThumbLoad internal constructor(
    val key: ThumbKey,
    val kind: ThumbKind,
    val location: Location,
) : ThumbPlan {
    val px get() = key.px
}

/** Reasons for an icon (shown to TalkBack and in details), and what the key and the remote cap depend on. */
object ThumbPlans {
    const val NO_PREVIEW = "No preview"
    const val FOLDER = "Folder"
    const val LINK = "Link"
    const val SPECIAL_FILE = "Special file"
    const val NO_THUMBNAIL = "No thumbnail for this type"
    const val APK_ON_PROVIDER = "No app icons for document-provider files"
    const val TOO_LARGE = "Larger than 25 MB: not fetched for a thumbnail"
    const val SIZE_UNKNOWN = "Size unknown"
    const val UNSUPPORTED = "No remote preview for this type"
    const val EMPTY = "Empty file"

    /** Remote files larger than this are skipped; also the per-thumbnail read budget. */
    const val REMOTE_MAX_BYTES: Long = 25L * 1024 * 1024

    /**
     * Part of the key of text thumbnails. Change it when they are drawn in another way, so that saved ones are not
     * used again. "2": a binary file has none.
     */
    const val TEXT_VERSION = "2"
}

fun thumbPlan(entry: Entry, px: Int): ThumbPlan {
    when (entry.type) {
        EntryType.FILE -> Unit
        EntryType.DIRECTORY -> return ThumbState.Icon(ThumbPlans.FOLDER)
        EntryType.SYMLINK -> return ThumbState.Icon(ThumbPlans.LINK)
        else -> return ThumbState.Icon(ThumbPlans.SPECIAL_FILE)
    }
    val kind = ThumbKinds.classify(entry.name, entry.mimeType)
    fun load(kind: ThumbKind, scope: String, identity: String, version: String?) =
        ThumbLoad(ThumbKey(scope, identity, entry.size, entry.modified, version, px), kind, entry.location)
    return when (val location = entry.location) {
        is Location.Local, is Location.Document -> when {
            kind == null -> ThumbState.Icon(ThumbPlans.NO_THUMBNAIL)
            // Package parsing needs a local path.
            kind == ThumbKind.APK && location is Location.Document -> ThumbState.Icon(ThumbPlans.APK_ON_PROVIDER)
            else -> load(
                kind, if (location is Location.Local) ThumbKey.SCOPE_LOCAL else ThumbKey.SCOPE_DOCUMENT, location.toJson().toString(),
                // Not without a time: a key with a version counts as one that shows changes, and its thumbnail is saved.
                ThumbPlans.TEXT_VERSION.takeIf { entry.modified != null && kind == ThumbKind.TEXT },
            )
        }
        is Location.Remote -> {
            val size = entry.size
            when {
                kind != ThumbKind.IMAGE && kind != ThumbKind.VIDEO && kind != ThumbKind.PDF -> ThumbState.Icon(ThumbPlans.UNSUPPORTED)
                size == null -> ThumbState.Icon(ThumbPlans.SIZE_UNKNOWN)
                size > ThumbPlans.REMOTE_MAX_BYTES -> ThumbState.Icon(ThumbPlans.TOO_LARGE)
                size <= 0 -> ThumbState.Icon(ThumbPlans.EMPTY)
                // A changed endpoint never hits the old endpoint's thumbnails, even before they are wiped. The label is display-only.
                else -> load(kind, location.connectionId,
                    "remote\u0000${location.connectionId}\u0000${location.fingerprint.orEmpty()}\u0000${location.path}", entry.etag)
            }
        }
        else -> ThumbState.Icon(ThumbPlans.NO_PREVIEW)
    }
}

/**
 * One loader per location kind. They never write to the location, never prompt, open only regular files and bound
 * every read. Each decodes a thumbnail whose shorter edge is at least the requested px (callers crop to fill) and
 * whose longer edge is bounded. Null means "no preview after all" (an icon), an exception a failure.
 *
 * Local and document files have separate permits, so a provider that ignores cancellation (an appfuse proxy blocking
 * in its read callback) holds up only its own tiles. [remote] bounds itself: a fetch waiting for its connection or
 * for a user job must hold no permit.
 */
class ThumbLoaders(
    private val local: suspend (ThumbLoad) -> Bitmap?,
    private val document: suspend (ThumbLoad) -> Bitmap?,
    private val remote: suspend (ThumbLoad) -> Bitmap?,
    localPermits: Int = LOCAL_PERMITS,
    /** The user pressed Refresh: failed loads are about to be retried. Must not block. */
    val onRefresh: () -> Unit = {},
) {
    private val localLimiter = LifoLimiter(localPermits)
    private val documentLimiter = LifoLimiter(DOCUMENT_PERMITS)

    suspend fun load(load: ThumbLoad): Bitmap? = when (load.location) {
        is Location.Local -> localLimiter.withPermit { local(load) }
        is Location.Document -> documentLimiter.withPermit { document(load) }
        else -> remote(load)
    }

    companion object {
        const val LOCAL_PERMITS = 3
        const val DOCUMENT_PERMITS = 2
    }
}
