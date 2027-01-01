// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.ThumbLoad
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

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
    override fun owns(location: Location) = location is Location.Local

    override suspend fun load(load: ThumbLoad): Bitmap? = blockingCancellable(dispatcher) {
        files.openRegular((load.location as Location.Local).path)?.use { file ->
            if (load.kind == ThumbKind.TEXT) decoders.textHead(file.readHead(TextHead.MAX_BYTES), load.px)
            else decoders.decode(load.kind, file.fd, load.px)
        }
    }
}
