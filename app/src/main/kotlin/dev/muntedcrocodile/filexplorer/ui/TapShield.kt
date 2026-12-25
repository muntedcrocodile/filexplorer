// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.delay

/**
 * Keeps taps off the screen behind a question until a moment after the question closed. The next
 * question can take a moment to appear, and the second half of a double tap would otherwise land on
 * whatever is behind, for example open a file. Main thread.
 */
internal class TapShield {
    /** How many questions are open. They can lie on top of each other. */
    var questions by mutableIntStateOf(0)
        private set
    var up by mutableStateOf(false)
        private set

    fun opened() {
        questions++
        up = true
    }

    fun closed() { questions-- }

    /**
     * Run this when [questions] changes, and cancel it when it changes again. Like [PromptGuard.show], it
     * compares no clocks: a tap that waited behind a busy main thread still finds the shield up.
     */
    suspend fun lower(nextFrame: suspend () -> Unit, wait: suspend (Long) -> Unit) {
        if (questions > 0) return
        nextFrame()
        wait(PromptGuard.READ_MILLIS)
        nextFrame()
        if (questions == 0) up = false
    }
}

private val questionShield = TapShield()

/** Call in a dialog that another question can follow. [ReadInFront] does it already. */
@Composable
internal fun ShieldTapsBehind() = DisposableEffect(Unit) {
    questionShield.opened()
    onDispose { questionShield.closed() }
}

/** Place once at the app root, above everything that must not get a stray tap. */
@Composable
internal fun TapShieldHost() {
    if (!questionShield.up) return
    LaunchedEffect(questionShield.questions) { questionShield.lower({ withFrameNanos { } }, { delay(it) }) }
    // Only the topmost of overlapping siblings gets a touch, so this also covers the terminal and the editor.
    Box(Modifier.fillMaxSize().pointerInput(Unit) {
        awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
    })
}
