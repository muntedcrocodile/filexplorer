// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Durable record of which remote connections may have thumbnails in the disk cache, and for
 * which endpoint identities (SHA-256 of the D-1 fingerprint, never the fingerprint itself).
 * Lets [RemoteThumbInvalidation] wipe scopes whose connection was deleted or re-pointed while
 * the process was not running, or before a wipe finished. One small private file in cacheDir;
 * written atomically, only when a new (connection, identity) pair appears.
 */
class RemoteThumbScopes(private val file: File) {
    private var loaded: MutableMap<String, MutableSet<String>>? = null

    /** Call before a fetch for [location] can populate the cache. Blocking (first time per pair). */
    @Synchronized fun record(location: Location.Remote) {
        val fingerprint = location.fingerprint ?: return
        val hashes = load().getOrPut(location.connectionId) { HashSet() }
        if (hashes.add(hash(fingerprint))) save()
    }

    /** Connection id -> identity hashes that may have cached thumbnails. */
    @Synchronized fun recorded(): Map<String, Set<String>> = load().mapValues { it.value.toSet() }

    /** After [connectionId]'s scope was wiped: forget the identities that were wiped (not ones recorded since). */
    @Synchronized fun wiped(connectionId: String, hashes: Set<String>) {
        val map = load()
        val left = map[connectionId] ?: return
        left.removeAll(hashes)
        if (left.isEmpty()) map.remove(connectionId)
        save()
    }

    private fun load(): MutableMap<String, MutableSet<String>> {
        loaded?.let { return it }
        val map = HashMap<String, MutableSet<String>>()
        runCatching {
            if (file.isFile) {
                val o = JSONObject(file.readText())
                for (id in o.keys()) {
                    val a = o.getJSONArray(id)
                    map[id] = (0 until a.length()).mapTo(HashSet()) { a.getString(it) }
                }
            }
        }
        loaded = map
        return map
    }

    private fun save() {
        val o = JSONObject()
        for ((id, hashes) in loaded.orEmpty()) o.put(id, JSONArray(hashes.sorted()))
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        const val FILE = "thumbs-remote-scopes.json"

        fun under(cacheDir: File) = RemoteThumbScopes(File(cacheDir, FILE))

        fun hash(fingerprint: String): String =
            MessageDigest.getInstance("SHA-256").digest(fingerprint.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
