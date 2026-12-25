// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Durable record of which remote connections may have thumbnails in the disk cache, and for
 * which endpoint identities (SHA-256 of the endpoint fingerprint, never the fingerprint itself).
 * Lets [RemoteThumbInvalidation] wipe scopes whose connection was deleted or re-pointed while
 * the process was not running, or before a wipe finished. One small private file in cacheDir;
 * written durably and atomically, only when a new (connection, identity) pair appears or a wipe
 * finishes. A missing or unreadable record is not trusted ([complete]).
 */
class RemoteThumbScopes(private val file: File) {
    private var loaded: MutableMap<String, MutableSet<String>>? = null
    private var complete = false

    /** Call before a fetch for [location] can populate the cache. Blocking (first time per pair). */
    @Synchronized fun record(location: Location.Remote) {
        val fingerprint = location.fingerprint ?: return
        val hashes = load().getOrPut(location.connectionId) { HashSet() }
        if (hashes.add(hash(fingerprint))) save()
    }

    /** Connection id -> identity hashes that may have cached thumbnails. */
    @Synchronized fun recorded(): Map<String, Set<String>> = load().mapValues { it.value.toSet() }

    /**
     * Whether the record covers everything that may be cached. False when the file was missing or
     * unreadable at load, until [markComplete]: then every remote scope must be wiped, since
     * thumbnails cached before the record was lost would otherwise survive a delete or re-point.
     */
    @Synchronized fun complete(): Boolean {
        load()
        return complete
    }

    /** After every remote scope on disk was wiped: the record (with entries made since) is complete. */
    @Synchronized fun markComplete() {
        load()
        complete = true
        save()
    }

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
        complete = try {
            val o = JSONObject(file.readText())
            val ids = o.getJSONObject(SCOPES)
            for (id in ids.keys()) {
                val a = ids.getJSONArray(id)
                map[id] = (0 until a.length()).mapTo(HashSet()) { a.getString(it) }
            }
            o.optBoolean(COMPLETE, false)
        } catch (e: Exception) {
            map.clear() // missing or unreadable: the next start-up wipes every remote scope
            false
        }
        loaded = map
        return map
    }

    /** Writes the record durably (fsync) and atomically; an incomplete record stays marked incomplete. */
    private fun save() {
        val scopes = JSONObject()
        for ((id, hashes) in loaded.orEmpty()) scopes.put(id, JSONArray(hashes.sorted()))
        val o = JSONObject().put(COMPLETE, complete).put(SCOPES, scopes)
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(o.toString().toByteArray())
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        const val FILE = "thumbs-remote-scopes.json"
        private const val COMPLETE = "complete"
        private const val SCOPES = "scopes"

        fun under(cacheDir: File) = RemoteThumbScopes(File(cacheDir, FILE))

        fun hash(fingerprint: String): String =
            MessageDigest.getInstance("SHA-256").digest(fingerprint.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
