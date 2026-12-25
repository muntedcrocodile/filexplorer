// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

/** Status-line parts for the thumbnail pipeline's counts; null when there is nothing to say. */
internal object ThumbStatus {
    fun loading(count: Int): String? = part(count, "loading")
    fun failed(count: Int): String? = part(count, "failed")

    private fun part(count: Int, what: String): String? =
        if (count <= 0) null else "$count thumbnail${if (count == 1) "" else "s"} $what"
}
