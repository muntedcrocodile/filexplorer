// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.ReservedNames
import dev.muntedcrocodile.filexplorer.fs.sameValidator
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.fs.visibleName
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import android.system.Os
import android.system.OsConstants
import java.nio.channels.FileChannel
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** The tab that opened this editor. Archive members read with its passwords and copies. */
internal val LocalArchiveTab = androidx.compose.runtime.staticCompositionLocalOf<String?> { null }

/** [location]'s filesystem, scoped to [tabId] for archive members. */
internal fun sourceFs(location: Location, tabId: String?): FileSystem {
    val fs = dev.muntedcrocodile.filexplorer.fs.FileSystems.of(location)
    return if (tabId == null || location !is Location.Archive) fs
    else dev.muntedcrocodile.filexplorer.archive.ArchivePasswords.scoped(fs, tabId)
}

internal fun FileSystem.statIfPresent(location: Location): Entry? = ifPresent { stat(location) }

private fun <T> ifPresent(action: () -> T): T? = try {
    action()
} catch (e: FsException) {
    if (e.error != FsError.NOT_FOUND) throw e
    null
}

internal fun Entry.version() = copy(accessed = null, blocks = null, owner = null, group = null,
    synthetic = emptySet(), mimeType = null, targetType = null)

/** Same [version], with ADR-0013's equivalence for a validator that only lost its W/ prefix. */
internal fun sameVersion(a: Entry?, b: Entry?): Boolean =
    if (a == null || b == null) a == b
    else a.version().copy(etag = null) == b.version().copy(etag = null) && sameValidator(a, b)

internal fun FileSystem.matches(entry: Entry, size: Long, hash: String): Boolean {
    if (entry.type != EntryType.FILE || entry.size != null && entry.size != size) return false
    if (!sameVersion(statIfPresent(entry.location), entry)) return false
    val digest = openInput(entry.location).use { TextCodec.sha256(it, size) }
    return digest.first == size && digest.second == hash && sameVersion(statIfPresent(entry.location), entry)
}

internal fun FileSystem.stage(
    parent: Location, size: Long, sha256: String, mode: Int? = null,
    createOnWrite: Boolean = this is RemoteFileSystem && parent is Location.Remote &&
        Remote.store.get(parent.connectionId)?.protocol == Protocol.WEBDAV,
    write: (OutputStream) -> Unit,
): Entry {
    val caps = capabilities(parent)
    if (!caps.publishNoReplace) throw FsException(FsError.UNSUPPORTED, "Safe publication unavailable here")
    val name = ".fx-edit-${UUID.randomUUID()}"
    val stage = if (createOnWrite) child(parent, name) else createFile(parent, name)
    try {
        if (mode != null && caps.chmod) setMode(stage, mode and 0x1ff)
        val receipt = writeWithReceipt(stage) { output ->
            write(output)
            if (output is FileOutputStream && stage is Location.Local) output.fd.sync()
        }
        val entry = stat(stage)
        if (entry.name != name || entry.location != stage || (receipt != null && entry.etag != receipt) ||
            !matches(entry, size, sha256)) throw IOException("Could not verify the staged file")
        return entry
    } catch (e: Exception) {
        // A failed remote PUT can be ambiguous. Never remove a name of uncertain ownership.
        throw IOException("Could not prepare the copy. Check $name. ${e.message}", e)
    }
}

internal fun FileSystem.publishCopy(
    parent: Location, name: String, size: Long, hash: String, write: (OutputStream) -> Unit,
): Location {
    validateName(name)
    // A provider child lookup can itself report absence. The final operation still
    // refuses any arrival between this early check and publication.
    val existing = ifPresent { stat(child(parent, name)) }
    if (existing != null) throw FsException(FsError.EXISTS, "Already exists: $name")
    ReservedNames.check(parent, name) // before anything is left in the folder
    val staged = stage(parent, size, hash, write = write)
    try {
        return publishNoReplace(staged.location, name)
    } catch (e: Exception) {
        val message = "Could not confirm publication. Check $name and ${staged.name}. ${e.message}"
        if (e is FsException) throw FsException(e.error, message, e)
        throw IOException(message, e)
    }
}

// Sync even on retry. A failed parent sync can leave the directory visible.
internal fun establishRecoveryDirectory(dir: File, syncParent: (File) -> Unit = ::syncRecoveryDirectory) {
    if (!dir.mkdirs() && !dir.isDirectory) throw IOException("Could not create recovery folder")
    syncParent(dir.absoluteFile.parentFile ?: throw IOException("Missing recovery parent"))
}

/** Writes a new file in [dir] and forces it to the disk before [use] moves it to its place. */
internal fun syncedFile(dir: File, write: (OutputStream) -> Unit, use: (File) -> Unit) {
    val part = File.createTempFile("new-", ".tmp", dir)
    try {
        FileOutputStream(part).use {
            write(it)
            it.fd.sync()
        }
        use(part)
    } finally { part.delete() }
}

internal fun syncDestination(location: Location, sync: (File) -> Unit = ::syncRecoveryDirectory) {
    if (location !is Location.Local) return
    try {
        sync(File(location.path).parentFile ?: throw IOException("Missing save parent"))
    } catch (e: Exception) {
        throw DestinationSyncException(e)
    }
}

internal class DestinationSyncException(cause: Exception) :
    IOException("Could not sync the destination folder. Recovery data was kept", cause)

internal fun syncRecoveryDirectory(directory: File) {
    if (android.os.Build.VERSION.SDK_INT == 0) {
        FileChannel.open(directory.toPath()).use { it.force(true) }
        return
    }
    val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
    try { Os.fsync(fd) } finally { Os.close(fd) }
}

/** The editor persists an intent before moving the original. Read or restore only the
 * recorded generation. A newer destination always wins and is never overwritten. */
internal class SaveJournal(
    private val directory: File,
    val drafts: DraftStore = DraftStore(File(directory, "drafts")),
    private val sync: (File) -> Unit = ::syncRecoveryDirectory,
) {
    private fun record(location: Location) =
        File(directory, TextCodec.sha256(location.toJson().toString().toByteArray()) + ".json")

    private fun read(location: Location) = JSONObject(record(location).readText())

    fun pending(location: Location) = record(location).exists()

    // A callback marker alone cannot prove the publisher's final destination check passed.
    fun unsavedDraft(location: Location): Draft? = drafts.find(location)

    fun pendingLocations(): List<Location> = directory.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { file ->
            try {
                Location.fromJson(JSONObject(file.readText()).getJSONObject("destination")).takeIf { record(it) == file }
            } catch (_: Exception) { null }
        }

    data class Pending(val location: Location, val backup: String, val stage: String, val draft: Draft?)

    fun pendingRow(location: Location): Pending {
        val json = read(location)
        require(Location.fromJson(json.getJSONObject("destination")) == location)
        // Another editor may have set this save's draft aside and written its own.
        val draft = drafts.find(location, json.optString("generation")) ?: unsavedDraft(location)
        return Pending(location, json.getString("backup"), json.getString("stage"), draft)
    }

    data class Recovery(val pending: List<Pending>, val drafts: List<Draft>)

    /** Every interrupted save, and every draft that none of their rows already shows. */
    fun recovery(): Recovery {
        val rows = pendingLocations().mapNotNull { location ->
            try { pendingRow(location) } catch (_: Exception) { null }
        }
        val shown = rows.mapNotNullTo(hashSetOf()) { it.draft?.id }
        return Recovery(rows, drafts.list().filterNot { it.id in shown })
    }

    /** Called after confirmation. Never delete unverified siblings or a draft this save did not write. */
    fun discard(row: Pending) = exclusive(row.location) {
        if (pendingRow(row.location) != row) throw IOException("The interrupted save changed. Reopen unsaved changes.")
        val generation = read(row.location).optString("generation")
        if (row.draft?.generation == generation) drafts.retire(row.location, generation)
        finish(row.location)
    }

    /** Recheck the journal and the moved file after the user confirms restoration.
     * This path intentionally does not depend on being able to read the stage. */
    fun restoreBackup(fs: FileSystem, row: Pending) = exclusive(row.location) {
        val location = row.location
        if (pendingRow(location) != row) throw IOException("The interrupted save changed")
        val json = read(location)
        if (json.optBoolean("complete") || !json.has("original")) throw IOException("No uncommitted original")
        val original = Baseline.fromJson(json.getJSONObject("original"))
        val parent = fs.parent(location) ?: throw IOException("Missing save parent")
        validateName(row.backup)
        require(row.backup.startsWith(".fx-backup-"))
        if (fs.statIfPresent(location) != null) throw IOException("The destination is occupied")
        val backup = fs.stat(fs.child(parent, row.backup))
        if (!fs.matches(backup, original.size, original.sha256) ||
            // The number of its volume can be another one after a restart (ADR-0013).
            original.entry?.inode?.let { it != backup.inode } == true) {
            throw IOException("Cannot verify the original. Check ${row.backup}")
        }
        val restored = fs.publishNoReplace(backup.location, location.name)
        if (restored != location || !fs.matches(fs.stat(restored), original.size, original.sha256)) {
            throw IOException("Could not confirm restoration of ${location.name}")
        }
        syncDestination(location, sync)
        finish(location)
    }

    fun <T> exclusive(location: Location, action: () -> T): T {
        val file = record(location)
        if (!active.add(file)) throw IOException("Another save is in progress")
        try { return action() } finally { active.remove(file) }
    }

    fun begin(location: Location, original: Baseline?, staged: Entry, hash: String, size: Long, draft: Draft): String {
        val file = record(location)
        if (file.exists()) throw IOException("Reopen the file to reconcile the interrupted save")
        val backup = ".fx-backup-${UUID.randomUUID()}"
        val json = JSONObject().put("destination", location.toJson()).put("backup", backup)
            .put("original", original?.toJson()).put("stage", staged.name)
            .put("generation", requireNotNull(draft.generation))
            .put("incoming", Baseline(size, staged.modified, hash, staged).toJson())
        persist(file, json)
        return backup
    }

    private fun persist(file: File, json: JSONObject) {
        establishRecoveryDirectory(directory)
        syncedFile(directory, { it.write(json.toString().toByteArray()) }) { part ->
            if (!part.renameTo(file)) throw IOException("Could not record save for recovery")
            sync(directory)
        }
    }

    /** Keep the verified destination digest and draft ID durable until retirement.
     * Either side of each rename/delete can be replayed after process death. */
    fun recordCompletion(location: Location) {
        val json = read(location)
        if (json.optBoolean("complete")) return
        // The published name must be durable before its completion marker can
        // authorize backup cleanup or draft retirement, including on replay.
        syncDestination(location, sync)
        persist(record(location), json.put("complete", true))
    }

    fun retireCompleted(fs: FileSystem, location: Location) {
        val json = read(location)
        check(json.optBoolean("complete"))
        val incoming = Baseline.fromJson(json.getJSONObject("incoming"))
        val current = fs.statIfPresent(location)
        if (current == null || !fs.matches(current, incoming.size, incoming.sha256)) {
            throw IOException("The saved file changed. The recovery draft was kept.")
        }
        drafts.retire(location, json.getString("generation"))
        finish(location)
    }

    private fun finish(location: Location) {
        if (!record(location).delete()) throw IOException("Could not retire save record")
        sync(directory)
    }

    fun reconcile(fs: FileSystem, location: Location): String? = exclusive(location) {
        if (!pending(location)) return@exclusive null
        val json = read(location)
        require(Location.fromJson(json.getJSONObject("destination")) == location)
        // A crash may have occurred before the publisher's post-callback check.
        if (json.optBoolean("complete")) {
            retireCompleted(fs, location)
            return@exclusive "The interrupted save completed. If cleanup was interrupted, check ${json.getString("backup")}."
        }
        val parent = fs.parent(location) ?: throw IOException("Missing save parent")
        val original = json.optJSONObject("original")?.let { Baseline.fromJson(it) }
        val incoming = Baseline.fromJson(json.getJSONObject("incoming"))
        val backupName = json.getString("backup")
        val stageName = json.getString("stage")
        require(backupName.startsWith(".fx-backup-") && stageName.startsWith(".fx-edit-"))
        validateName(backupName)
        validateName(stageName)
        val backup = fs.statIfPresent(fs.child(parent, backupName))
        val staged = fs.statIfPresent(fs.child(parent, stageName))
        val destination = fs.statIfPresent(location)
        // The process may have died after publication but before recording completion.
        // A consumed stage and the exact incoming digest prove the edit is present.
        val committed = destination != null && staged == null &&
            fs.matches(destination, incoming.size, incoming.sha256)
        val message = when {
            committed -> "The interrupted save completed." +
                (backup?.let { " Backup kept at ${visibleName(it.location.display)}." } ?: "")
            original == null -> "The new file could not be confirmed."
            destination == null && backup == null -> "The original and backup are missing."
            destination == null && backup != null ->
                throw IOException("Use Unsaved changes to confirm restoration of $backupName. The draft and $stageName were kept.")
            backup != null -> "An interrupted save left a backup at ${visibleName(backup.location.display)}. Both files were kept."
            else -> null
        }
        // A staged file can still be the only copy of the edit. Keep it and name it.
        val leftover = staged?.let {
            val verified = it.version() == incoming.entry?.version() && fs.matches(it, incoming.size, incoming.sha256)
            if (verified) "Edited copy kept at ${visibleName(it.location.display)}." else "Check unverified file ${visibleName(it.location.display)}."
        }
        if (committed && json.has("generation")) {
            recordCompletion(location)
            retireCompleted(fs, location)
        } else if (backup == null) {
            // Replay a restore interrupted between its rename and directory sync.
            if (original != null && destination != null) syncDestination(location, sync)
            finish(location)
        }
        // An occupied destination can prevent restoration. Retain the recovery
        // actions until the user moves it aside, retries or discards the record.
        listOfNotNull(message, leftover).joinToString(" ").ifBlank { null }
    }

    companion object {
        private val active = ConcurrentHashMap.newKeySet<File>()
        fun of(context: android.content.Context) = SaveJournal(File(context.filesDir, "editor-saves"), DraftStore.of(context))
    }
}
