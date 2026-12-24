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
 */
@Composable
internal fun <T : Any> rememberSavedFor(subject: String, initial: () -> T): MutableState<T> =
    rememberSaveable(subject, saver = savedFor(subject)) { mutableStateOf(initial()) }

internal fun <T : Any> savedFor(subject: String): Saver<MutableState<T>, ArrayList<Any>> = Saver(
    save = { arrayListOf(subject, it.value) },
    restore = { saved ->
        @Suppress("UNCHECKED_CAST")
        if (saved[0] == subject) mutableStateOf(saved[1] as T) else null
    },
)
