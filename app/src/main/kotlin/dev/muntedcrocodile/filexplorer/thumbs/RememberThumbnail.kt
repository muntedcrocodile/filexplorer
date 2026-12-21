// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import dev.muntedcrocodile.filexplorer.fs.Entry

/**
 * Thumbnail state for [entry] at [px] pixels. Requests when the caller enters composition and
 * releases when it leaves (or [entry]/[px] change), so scrolling away or leaving the folder
 * cancels loads nobody else is waiting for. The holder is keyed on [entry] and [px]: a changed
 * entry never shows the previous one's thumbnail, and cached thumbnails show on the first frame.
 */
@Composable
fun rememberThumbnail(entry: Entry, px: Int): State<ThumbState> {
    val state: MutableState<ThumbState> = remember(entry, px) {
        mutableStateOf(Thumbnails.peek(entry, px) ?: ThumbState.Loading)
    }
    LaunchedEffect(entry, px) {
        val request = Thumbnails.request(entry, px)
        try {
            request.state.collect { state.value = it }
        } finally {
            request.release()
        }
    }
    return state
}
