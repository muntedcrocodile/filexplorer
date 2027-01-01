// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.thumbs.DiskThumbCache.Companion.sha256
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Durable record of which remote connections may have thumbnails in the disk cache, and for
 * which endpoint identities (SHA-256 of the endpoint fingerprint, never the fingerprint itself).
 * Lets [RemoteThumbInvalidation] wipe scopes whose connection was deleted or re-pointed while
 * the process was not running, or before a wipe finished. One small private file in cacheDir,
 * written only when a new (connection, identity) pair appears or a wipe finishes. What is in
 * memory was always written first, so a failed write is tried again.
 */
class RemoteThumbScopes(private val file: File) {
    private class Record(val scopes: Map<String, Set<String>>, val complete: Boolean)

    private var loaded: Record? = null

    /** Connection id -> identity hashes that may have cached thumbnails. */
    val recorded: Map<String, Set<String>> get() = load().scopes

    /**
     * Whether the record covers everything that may be cached. False when the file was missing or
     * unreadable, until [wipeIfUntrusted]: thumbnails cached before the record was lost would
     * otherwise survive a delete or re-point.
     */
    val complete: Boolean get() = load().complete

    /** Call before a fetch for [location] can populate the cache. Blocking (first time per pair). */
    @Synchronized fun record(location: Location.Remote) {
        val identity = sha256(location.fingerprint ?: return)
        val known = recorded[location.connectionId].orEmpty()
        if (identity !in known) save(recorded + (location.connectionId to known + identity), complete)
    }

    /** Ids with thumbnails of an identity that is not the one in [current]. */
    fun outdated(current: Map<String, Connection>): Set<String> =
        recorded.filter { (id, identities) -> (identities - setOfNotNull(current[id]?.let { sha256(it.fingerprint) })).isNotEmpty() }.keys

    /**
     * Wipes connection [id] with [delete], then forgets the identities recorded before that, except
     * that of [current]. When [delete] throws they stay, so the next start wipes again.
     */
    fun wipe(id: String, current: Connection?, delete: () -> Unit) {
        val stale = recorded[id].orEmpty() - setOfNotNull(current?.let { sha256(it.fingerprint) })
        delete()
        synchronized(this) {
            val left = (recorded[id] ?: return) - stale
            save(if (left.isEmpty()) recorded - id else recorded + (id to left), complete)
        }
    }

    /** Wipes every remote scope with [delete] unless the record is [complete]; then it is, with the entries made since. */
    fun wipeIfUntrusted(delete: () -> Unit) {
        if (complete) return
        delete()
        synchronized(this) { save(recorded, true) }
    }

    @Synchronized private fun load(): Record = loaded ?: try {
        val o = JSONObject(file.readText())
        val ids = o.getJSONObject(SCOPES)
        Record(ids.keys().asSequence().associateWith { id ->
            ids.getJSONArray(id).let { a -> (0 until a.length()).mapTo(HashSet(), a::getString) }
        }, o.optBoolean(COMPLETE, false))
    } catch (e: Exception) {
        Record(emptyMap(), false)
    }.also { loaded = it }

    /** Writes the record durably (fsync) and atomically, then uses it. */
    private fun save(scopes: Map<String, Set<String>>, complete: Boolean) {
        val o = JSONObject().put(COMPLETE, complete).put(SCOPES, JSONObject(scopes.mapValues { JSONArray(it.value.sorted()) }))
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(o.toString().toByteArray())
            out.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        loaded = Record(scopes, complete)
    }

    companion object {
        const val FILE = "thumbs-remote-scopes.json"
        private const val COMPLETE = "complete"
        private const val SCOPES = "scopes"

        fun under(cacheDir: File) = RemoteThumbScopes(File(cacheDir, FILE))
    }
}
