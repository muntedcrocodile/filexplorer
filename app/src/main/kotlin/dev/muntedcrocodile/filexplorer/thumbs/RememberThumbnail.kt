// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import dev.muntedcrocodile.filexplorer.fs.Entry

/**
 * Thumbnail state for [entry] at [px] pixels. Requests when the caller enters composition and
 * releases when it leaves (or [entry]/[px] change), so scrolling away or leaving the folder
 * cancels loads nobody else is waiting for. Cached thumbnails show on the first frame.
 */
@Composable
fun rememberThumbnail(entry: Entry, px: Int): State<ThumbState> {
    val initial = remember(entry, px) { Thumbnails.peek(entry, px) ?: ThumbState.Loading }
    return produceState(initial, entry, px) {
        val request = Thumbnails.request(entry, px)
        try {
            request.state.collect { value = it }
        } finally {
            request.release()
        }
    }
}
