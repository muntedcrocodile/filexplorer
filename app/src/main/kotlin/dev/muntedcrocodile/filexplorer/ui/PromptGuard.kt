// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalWindowInfo
import kotlinx.coroutines.delay

/**
 * Passes on answers to prompts, but not one given before the user can have read the prompt. One
 * prompt can follow another with its buttons in the same place, so the second half of a double tap
 * would otherwise answer a prompt nobody saw. Prompts are told apart by identity. Main thread.
 */
internal open class PromptGuard<T : Any> {
    private var read: T? = null

    /** Call when another prompt is shown, or something covers the dialog. */
    fun covered() { read = null }

    /**
     * Run this while [asked] is in front of the user, and cancel it when it no longer is.
     * No clocks are compared: a tap that waited behind a busy main thread is handled before the last
     * [nextFrame] returns, so it still finds the prompt unread, however late it is handled.
     */
    suspend fun show(asked: T, nextFrame: suspend () -> Unit, wait: suspend (Long) -> Unit) {
        covered()
        nextFrame() // It starts after the prompt was drawn.
        wait(READ_MILLIS)
        nextFrame()
        read = asked
    }

    open fun readable(asked: T): Boolean = read === asked

    /** Runs [give] if [asked] could be read. False if the answer was ignored. */
    fun answer(asked: T, give: () -> Unit): Boolean {
        if (!readable(asked)) return false
        give()
        return true
    }

    companion object {
        /** Longer than the time between the taps of a double tap. */
        const val READ_MILLIS = 500L
    }
}

/**
 * Lets [guard] pass on answers to [asked] once it has been in front of the user for long enough.
 * Call it inside one of the dialog's slots: outside them, the window is the activity's. A prompt or
 * another app in front takes the dialog's focus. A new prompt must not equal the one before it.
 * In a dialog that scrolls as a whole, a new prompt starts at its top.
 * Taps that miss the dialog because it just closed are held back too, see [TapShield].
 */
@Composable
internal fun <T : Any> ReadInFront(guard: PromptGuard<T>, asked: T) {
    ShieldTapsBehind()
    val dialog = LocalScrollingDialog.current
    LaunchedEffect(asked) { dialog?.toTop() }
    val inFront = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(guard, asked, inFront) { if (inFront) guard.show(asked, { withFrameNanos { } }, { delay(it) }) else guard.covered() }
}
