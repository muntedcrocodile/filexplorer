// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.isExternalStorage
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import org.json.JSONArray
import org.json.JSONObject

/**
 * Names the files that a job may have left behind when it was cancelled or could not be saved
 * (ADR-0025). It reads only the names that workers journal before they touch storage: transfer
 * receipts ("item<n>"), a delete's WebDAV isolation name and an archive's "pending" publication.
 * It never changes storage.
 * It lives here because the queue must also do this after a crash or while the worker is
 * stuck, when no worker can answer.
 */
internal object Leftovers {
    /** True or false when [name] in [dir] was looked up, null when nobody could tell. */
    fun interface Lookup {
        fun exists(dir: Location, name: String): Boolean?
        /** Only a known nonempty file can be ruled out as an SFTP name reservation. */
        fun mayBeEmpty(dir: Location.Remote, name: String): Boolean = true
        /** False when another folder now has the address of [saved], the job's own snapshot of its folder. */
        fun sameFolder(saved: JSONObject): Boolean = true
    }

    /** For the owner thread, which must never wait for storage or a server. */
    val UNKNOWN = Lookup { _, _ -> null }

    /** For the unwinding worker only. A failed lookup never counts as absence. */
    val STORAGE: Lookup = object : Lookup {
        override fun exists(dir: Location, name: String): Boolean? = try {
            val fs = FileSystems.of(dir)
            try {
                fs.stat(fs.child(dir, name))
                true
            } catch (e: FsException) {
                // In a folder that was renamed or unmounted every name is "not found", but the files still exist.
                if (e.error == FsError.NOT_FOUND && fs.stat(dir).isDirectory) false else null
            }
        } catch (_: Exception) {
            null
        }

        override fun mayBeEmpty(dir: Location.Remote, name: String): Boolean = try {
            val fs = FileSystems.of(dir)
            val entry = fs.stat(fs.child(dir, name))
            !entry.isDirectory && (entry.size == null || entry.size == 0L)
        } catch (_: Exception) {
            true
        }

        override fun sameFolder(saved: JSONObject): Boolean {
            if (!saved.has("device") || !saved.has("inode")) return true
            return try {
                val location = Location.fromJson(saved.getJSONObject("location"))
                val now = FileSystems.of(location).stat(location)
                now.device == saved.getLong("device") && now.inode == saved.getLong("inode")
            } catch (_: Exception) {
                false
            }
        }
    }

    /** How every message for an item starts. */
    const val STOPPED = "Stopped before it finished. "

    private val ITEM = Regex("item([0-9]+)")

    /**
     * Where to look for a hidden file. A folder that can't be shown must not hide the file's name.
     * A document's address is unreadable, and only its provider knows its path, except on Android's
     * own storage. Never ask the provider here. [name] is the folder's saved name.
     */
    fun place(dir: Location?, name: String?): String = try {
        val path = if (dir is Location.Document && dir.isExternalStorage()) dir.documentId.substringAfter(':') else ""
        val readable = path.ifEmpty { name.orEmpty() }
        when {
            dir == null -> ""
            dir is Location.Document && readable.isNotEmpty() -> " in the folder $readable"
            else -> " in ${dir.display}"
        }
    } catch (_: Exception) {
        ""
    }

    private const val SHOW = "turn on Show hidden entries in Settings"

    /**
     * What to do when a replacement stopped with the [old] file moved aside. The [new] one is null
     * when it is no longer under its hidden name. [name] is null when the new file is in place.
     * A request to a server may still take effect, so this says "may" and doesn't claim that a
     * file is there or complete.
     */
    fun aside(name: String?, old: String, new: String?): String =
        if (new == null) "The old file may still be $old. It is hidden. To see it, $SHOW." +
            if (name == null) "" else " If $name is missing, rename it to $name."
        else "The old file may be $old, the new one $new. Both are hidden. To see them, $SHOW." +
            if (name == null) "" else " If $name is missing, rename one of them to $name."

    /** For a new file that was never published, so the old one still has its own name. */
    fun unpublished(name: String): String =
        "It may be unfinished and is hidden. To see it, $SHOW. $name was not replaced."

    fun find(spec: JSONObject, state: JSONObject, results: List<ItemResult>, lookup: Lookup): List<ItemResult> {
        val told = results.filter { it.outcome == ItemOutcome.FAILED }
        fun reported(name: String) = told.any { it.name == name || it.message?.contains(name) == true }
        val found = ArrayList<ItemResult>()
        // Unfamiliar or damaged state must not stop a cancellation. Skip only that part of it.
        fun add(read: () -> Remains?) {
            val remains = try { read() } catch (_: Exception) { null } ?: return
            val named = remains.check(lookup) ?: return
            // A direct move or a new folder has only its final name, which another item's result can have too.
            // A result with all names was written before anyone looked whether the original is back.
            val known = if (remains.ownNames().isEmpty() || remains.restored(lookup)) named in told else remains.ownNames().all { reported(it) }
            if (!known) found.add(named)
        }
        val indexes = state.keys().asSequence().mapNotNull { ITEM.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
        for (i in indexes.toList().sorted()) add { transfer(state, i) }
        add { archive(state) }
        val deletion = try { isolation(spec, state, lookup) } catch (_: Exception) { null }
        if (deletion != null && told.none { it.message?.contains(state.getJSONObject("isolation").getString("hidden")) == true })
            found.add(deletion)
        return found
    }

    private class Remains(
        val label: String, val dir: Location?, dirName: String?, val name: String, val stage: String?, val backup: String?,
        /** Publication had started, so the final name and the backup may exist too. */
        val publishing: Boolean,
        /** The final name may be this job's own incomplete copy. */
        val partial: Boolean, val restoring: Boolean,
        /** The final name may be an empty placeholder, or the moved item itself. */
        val moving: Boolean = false,
        /** Already has a FAILED result. Add only a name that is certainly still there. */
        val decided: Boolean = false,
        /** The final name may be a new, empty folder. */
        val creating: Boolean = false,
        /** The job's snapshot of [dir]. */
        val folder: JSONObject? = null,
        /** There was a file with the final name, to be replaced. */
        val replacing: Boolean = false,
    ) {
        /** Random job-owned names. The final name alone could match any message. */
        fun ownNames() = listOfNotNull(stage, backup)

        private fun exists(name: String?, lookup: Lookup): Boolean? =
            if (name == null) false else (if (dir == null) null else lookUp(dir, name, lookup)) ?: if (decided) false else null

        /** In another folder under the old address, a missing name proves nothing. */
        private fun lookUp(dir: Location, name: String, lookup: Lookup): Boolean? =
            lookup.exists(dir, name).takeUnless { it == false && folder != null && !lookup.sameFolder(folder) }

        /** The original is certainly back under its own name. */
        fun restored(lookup: Lookup) = restoring && exists(backup, lookup) == false && exists(name, lookup) == true

        fun check(lookup: Lookup): ItemResult? {
            // An empty item can be the placeholder, or an empty original that was already moved.
            if (moving) return if (exists(name, lookup) == false) null else result("Check $name$place. " +
                "If it is empty, check that the original is still in its old place before you delete it.")
            if (creating) return if (exists(name, lookup) == false) null else result("Check $name$place. " +
                "If this folder is empty, the job may have made it.")
            if (!publishing) {
                // An aborted remote write can still become visible after a lookup misses it (ADR-0013).
                if (stage == null || (exists(stage, lookup) == false && dir !is Location.Remote)) return null
                return result("Check stage $stage$place." + if (replacing) " ${unpublished(name)}" else "")
            }
            val staged = exists(stage, lookup)
            val saved = exists(backup, lookup)
            val final = exists(name, lookup)
            val names = ArrayList<String>()
            // Without a backup, the final name of a replacement is either the restored original
            // or the complete new file. Without a stage, a new file is complete.
            // Some SFTP servers reserve the final name with an empty file before renaming.
            // After a crash the saved connection can be gone, so its protocol may be unknown.
            val claimed = !replacing && staged != false && final != false && dir is Location.Remote &&
                dir.mayClaimName() && lookup.mayBeEmpty(dir, name)
            if (saved != false || claimed || (partial && staged != false && final != false)) names.add(name)
            if (staged != false) names.add("stage $stage")
            if (saved != false) names.add("backup $backup")
            if (names.isEmpty()) return null
            val original = when {
                saved != false -> " " + aside(name, "the backup", if (staged != false) "the stage" else null)
                restoring && final == true -> " The original is back in place."
                else -> ""
            }
            return result("Check ${names.joinToString()}$place.$original")
        }

        private val place = place(dir, dirName)

        private fun result(message: String) = ItemResult(label, ItemOutcome.FAILED, STOPPED + message)
    }

    private fun Location.Remote.mayClaimName(): Boolean {
        val profile = runCatching { Remote.store.get(connectionId) }.getOrNull()
        return profile == null || profile.fingerprint != fingerprint || profile.protocol == Protocol.SFTP
    }

    private fun JSONObject.string(key: String) = (opt(key) as? String)?.takeIf { it.isNotEmpty() }
    private fun JSONObject.location(key: String) = optJSONObject(key)?.let(Location::fromJson)

    /** Path below the selected roots, as in the item's other results. */
    private fun label(plan: JSONArray, index: Int): String {
        val names = ArrayDeque<String>()
        var i = index
        while (i in 0 until plan.length() && names.size <= plan.length()) {
            val entry = plan.getJSONObject(i)
            names.addFirst(entry.getString("name"))
            i = entry.getInt("parent")
        }
        return names.joinToString("/")
    }

    /**
     * Without this receipt a file at the final name is someone else's, or a finished move. Where
     * publication has to copy ("copies"), and in a document folder, the file is created before the
     * app can record it, so there the receipt may be missing.
     */
    private fun JSONObject.createdIn(dir: Location?) = has("created") || optBoolean("copies") || dir is Location.Document

    private fun transfer(state: JSONObject, index: Int): Remains? {
        val receipt = state.optJSONObject("item$index") ?: return null
        val phase = receipt.optString("phase")
        val publishing = phase == "publishing" || phase == "restoring"
        // Without an exclusive rename, a direct move first reserves its name with an empty file or folder.
        val moving = phase == "moving"
        val creating = phase == "creating"
        if (!publishing && !moving && !creating && phase !in setOf("writing", "copied", "verified")) return null
        // A decided item reported or removed its stage, except once publication had started.
        val outcome = state.optJSONObject("outcomes")?.string(index.toString())
        if (outcome != null && !(publishing && outcome == ItemOutcome.FAILED.name)) return null
        val plan = state.getJSONArray("plan")
        val parent = plan.getJSONObject(index).getInt("parent")
        val folder = if (parent < 0) state.getJSONObject("destination")
            else state.optJSONObject("item$parent")?.optJSONObject("final")
        val dir = folder?.location("location")
        return Remains(label(plan, index), dir, folder?.string("name"), receipt.getString("name"), receipt.string("stageName"),
            receipt.string("backup").takeIf { publishing }, publishing,
            partial = !receipt.has("replace") && receipt.createdIn(dir), restoring = phase == "restoring",
            moving = moving, decided = outcome != null, creating = creating, folder = folder,
            replacing = receipt.has("replace"))
    }

    private fun archive(state: JSONObject): Remains? {
        val pending = state.optJSONObject("pending") ?: return null
        val stage = pending.string("temp") ?: return null
        val name = pending.getString("name")
        val publishing = pending.has("sealed")
        val dir = pending.location("directory")
        val backup = pending.string("backup")
        return Remains(name, dir, null, name, stage, backup.takeIf { publishing }, publishing,
            partial = backup == null && pending.createdIn(dir), restoring = false, replacing = backup != null)
    }

    private fun isolation(spec: JSONObject, state: JSONObject, lookup: Lookup): ItemResult? {
        val hidden = state.optJSONObject("isolation")?.string("hidden") ?: return null
        val index = state.getString("deleting").toInt()
        val plan = spec.getJSONArray("plan")
        val original = Location.fromJson(plan.getJSONObject(index).getJSONObject("location")) as Location.Remote
        val dir = original.copy(path = original.path.trimEnd('/').substringBeforeLast('/').ifEmpty { "/" })
        if (lookup.exists(dir, hidden) == false) return null
        return ItemResult(label(plan, index), ItemOutcome.FAILED,
            "Stopped during deletion. Check ${original.display} and $hidden.")
    }
}
