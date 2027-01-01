// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.thumbs.DiskThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.ThumbKey
import java.io.File
import java.io.IOException

/**
 * Deletes remote thumbnail scopes from the disk cache and the running pipeline, and checks that the
 * files are gone. Layout: `<root>/<sha256(scope)>/…` ([DiskThumbCache]). Blocking disk I/O.
 */
class RemoteThumbDiskScopes(
    private val root: File,
    /** Drops the scope from a running pipeline (memory, index, epochs). */
    private val clearPipeline: (scope: String) -> Unit,
) {
    /** Wipes [connectionId]'s thumbnails. Throws when files are left, so the record is kept. */
    fun wipe(connectionId: String) {
        clearPipeline(connectionId)
        delete(File(root, DiskThumbCache.sha256(connectionId)))
    }

    /**
     * Wipes every scope that is not local or document, including ones whose connection id is not
     * known any more. [live] (saved connection ids) are also dropped from a running pipeline.
     */
    fun wipeAll(live: Set<String>) {
        live.forEach(clearPipeline)
        root.listFiles()?.filter { it.isDirectory && it.name !in KEEP }?.forEach(::delete)
    }

    private fun delete(dir: File) {
        dir.deleteRecursively()
        if (dir.exists()) throw IOException("Thumbnail cache scope could not be deleted")
    }

    companion object {
        private val KEEP = setOf(ThumbKey.SCOPE_LOCAL, ThumbKey.SCOPE_DOCUMENT).map(DiskThumbCache::sha256).toSet()
    }
}
