// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable

/**
 * State that belongs to [subject] and starts over for another one. Plain `rememberSaveable(subject)`
 * does that only while it stays on screen: once saved, it comes back whatever the subject is by then.
 * A change of [subject] without one of [shown] starts it over only when it comes back to the screen.
 */
@Composable
internal fun <T : Any> rememberSavedFor(subject: String, shown: String = subject, initial: () -> T): MutableState<T> =
    rememberSaveable(shown, saver = savedFor(subject)) { mutableStateOf(initial()) }

@Suppress("UNCHECKED_CAST")
internal fun <T : Any> savedFor(subject: String): Saver<MutableState<T>, Any> = Saver(
    save = { arrayListOf(subject, it.value) },
    restore = { saved -> (saved as? List<*>)?.takeIf { it.size == 2 && it[0] == subject }?.let { mutableStateOf(it[1] as T) } },
)
