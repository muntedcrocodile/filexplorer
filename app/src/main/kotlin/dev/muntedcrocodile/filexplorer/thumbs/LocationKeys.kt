// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import dev.muntedcrocodile.filexplorer.fs.Location

/**
 * Identity of a [Location] as a string, for lazy-item keys and thumbnail cache keys: equal exactly
 * when the locations are equal, stable across listings, sorts and restarts, and never "..",
 * "error" or "empty" (the explorer's own item keys).
 *
 * Lazy layouts build several hundred keys at once every few dozen rows, on the main thread, so
 * this does not go through JSON: a local path is its own key and costs nothing. Variable parts
 * are length-prefixed, so no two locations share a key.
 */
fun stableKey(location: Location): String = when (location) {
    is Location.Local -> location.path // always starts with '/', which no other kind does
    is Location.Document -> "d${location.treeUri.length}:${location.treeUri}${location.documentId}"
    is Location.Archive -> stableKey(location.container).let { "a${it.length}:$it${location.path}" }
    is Location.Remote -> {
        val fingerprint = location.fingerprint
        "r${location.connectionId.length}:${location.connectionId}${location.label.length}:${location.label}" +
            (if (fingerprint == null) "-" else "${fingerprint.length}:$fingerprint") + location.path
    }
}
