// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.muntedcrocodile.filexplorer.archive.ArchiveAccess
import dev.muntedcrocodile.filexplorer.archive.ArchivePaths
import dev.muntedcrocodile.filexplorer.fs.DocumentFileSystem
import dev.muntedcrocodile.filexplorer.fs.DocumentTransfer
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.ReservedNames
import dev.muntedcrocodile.filexplorer.fs.THE_SERVER
import dev.muntedcrocodile.filexplorer.fs.errorText
import dev.muntedcrocodile.filexplorer.fs.joinPath
import dev.muntedcrocodile.filexplorer.fs.primaryStorage
import dev.muntedcrocodile.filexplorer.fs.sameFolderValidator
import dev.muntedcrocodile.filexplorer.fs.sameValidator
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConfirmableCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.RESUME_CONFIRMATION
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.Leftovers
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.LocalNetwork
import dev.muntedcrocodile.filexplorer.remote.LocalNetworkPause
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import dev.muntedcrocodile.filexplorer.remote.RemoteNotes
import dev.muntedcrocodile.filexplorer.remote.RemotePaths
import dev.muntedcrocodile.filexplorer.remote.SftpChecks
import dev.muntedcrocodile.filexplorer.remote.WebDavCollections
import dev.muntedcrocodile.filexplorer.remote.WebDavSession
import dev.muntedcrocodile.filexplorer.remote.lostConnection
import dev.muntedcrocodile.filexplorer.remote.signInGivenUp
import dev.muntedcrocodile.filexplorer.remote.waitsForUser
import dev.muntedcrocodile.filexplorer.remote.webDavDeletePrefix
import dev.muntedcrocodile.filexplorer.remote.webDavIsolationName
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Registers the core file-operation job kinds and offers helpers to submit them. */
object Operations {
    fun register() {
        JobManager.register(TransferJob)
        JobManager.register(DeleteJob)
        JobManager.register(ChecksumJob)
    }

    data class TransferOptions(val verify: Boolean = false, val preserveTime: Boolean = true, val preserveMode: Boolean = true)

    /** How a test without the app's queue submits a transfer: kind, title, spec and ID. */
    @Volatile internal var submit: suspend (String, String, JSONObject, String) -> String =
        { kind, title, spec, id -> JobManager.submit(kind, title, spec, id) }

    /** Here and below, [tabId] is the tab the items were chosen in. */
    suspend fun copy(sources: List<Location>, dest: Location, options: TransferOptions = TransferOptions(), tabId: String? = null) =
        submitTransfer(sources, dest, false, options, tabId)

    suspend fun move(sources: List<Location>, dest: Location, options: TransferOptions = TransferOptions(), tabId: String? = null) =
        submitTransfer(sources, dest, true, options, tabId)

    /** Copies exactly the versions in [accepted]. The job compares them again when it makes its plan. */
    internal suspend fun copy(accepted: Accepted, dest: Location, options: TransferOptions) =
        submitTransfer(accepted.entries.map { it.location }, dest, false, options, null, accepted)

    /** As [copy], but moves. */
    internal suspend fun move(accepted: Accepted, dest: Location, options: TransferOptions) =
        submitTransfer(accepted.entries.map { it.location }, dest, true, options, null, accepted)

    private suspend fun submitTransfer(
        sources: List<Location>, dest: Location, move: Boolean, o: TransferOptions, tabId: String?, accepted: Accepted? = null,
    ): String {
        val title = (if (move) "Move " else "Copy ") + describe(sources) + " → " + dest.display
        val spec = JSONObject()
            .put("sources", JSONArray(sources.map { it.toJson() })).put("dest", dest.toJson()).put("move", move)
            .put("verify", o.verify).put("preserveTime", o.preserveTime).put("preserveMode", o.preserveMode)
        if (accepted == null) return ArchiveAccess.start(tabId, sources, spec) { id -> submit(TransferJob.kind, title, spec, id) }
        spec.put(ACCEPTED, JSONArray(accepted.entries.map { it.snapshot() })).put(ACCEPTED_FOLDER, accepted.folder.snapshot())
        return ArchiveAccess.start(accepted.note, accepted.archives, sources, spec) { id ->
            accepted.submitting(id) { submit(TransferJob.kind, title, spec, id) }
        }
    }

    /** The scope is frozen before confirmation, even if admission to the worker is delayed. */
    suspend fun prepareDelete(items: List<Entry>): JSONObject {
        val targets = items.map { it.location }
        val spec = JSONObject().put("targets", JSONArray(targets.map { it.toJson() }))
        val plan = plan(targets, items) { currentCoroutineContext().ensureActive() }
        return spec.put("plan", plan)
    }

    internal fun deletePaths(confirmed: JSONObject) = confirmed.getJSONArray("plan").items().map {
        it.rel + if (it.source.type == EntryType.DIRECTORY) "/" else ""
    }

    suspend fun delete(confirmed: JSONObject) = JobManager.submit(DeleteJob.kind,
        "Delete " + describe(locations(confirmed.getJSONArray("targets"))), confirmed)

    suspend fun checksum(targets: List<Location>, algorithm: String, tabId: String? = null): String {
        val spec = JSONObject().put("targets", JSONArray(targets.map { it.toJson() })).put("algorithm", algorithm)
        return ArchiveAccess.start(tabId, targets, spec) { id ->
            JobManager.submit(ChecksumJob.kind, "$algorithm of " + describe(targets), spec, id)
        }
    }

    fun describe(items: List<Location>) = if (items.size == 1) "\"${items[0].name}\"" else "${items.size} items"

    internal fun locations(a: JSONArray) = (0 until a.length()).map { Location.fromJson(a.getJSONObject(it)) }

    /** With [newNames], items may already be in [dest]. They are then copied under a new name. */
    suspend fun checkDestination(
        items: List<Entry>, dest: Location, newNames: Boolean = false,
        checkpoint: suspend () -> Unit = { currentCoroutineContext().ensureActive() },
        fs: FileSystem = destinationFs(dest),
        pauseIfOffline: Boolean = false,
    ): Entry {
        val directory = fs.stat(dest)
        if (directory.type != EntryType.DIRECTORY) invalid("Choose a folder, not a link to a folder")
        val ancestors = mutableListOf(directory)
        var current = dest
        val folders = items.any { it.type == EntryType.DIRECTORY }
        while (folders) {
            checkpoint()
            val parent = fs.parent(current) ?: break
            if (ancestors.size > 512) invalid("Cannot verify destination path")
            ancestors.add(fs.stat(parent))
            current = parent
        }
        for (item in items) {
            checkpoint()
            if (ancestors.any { aliases(item, it) }) invalid("Cannot transfer a folder into itself")
            if (newNames) continue
            val parent = try {
                FileSystems.of(item.location).parent(item.location)?.let { FileSystems.of(it).stat(it) }
            } catch (e: FsException) {
                if (pauseIfOffline) item.location.checkSourceStorage(e)
                throw e
            }
            if (parent != null && aliases(parent, directory)) invalid(ALIAS)
            if (child(fs, dest, item.name)?.let { aliases(item, it) } == true) invalid(ALIAS)
        }
        return directory
    }
}

/** The versions of the items that the user pasted, in the spec of the job. Missing in jobs from before Paste. */
private const val ACCEPTED = "accepted"
/** The destination folder that was checked before the job. Also missing in jobs of the first versions with Paste. */
private const val ACCEPTED_FOLDER = "acceptedFolder"

private const val ALIAS = "Source and destination refer to the same item. Choose a different folder."
private fun invalid(message: String): Nothing = throw FsException(FsError.INVALID, message)

private fun destinationFs(dest: Location, check: () -> Unit = {}): FileSystem {
    val fs = FileSystems.of(dest)
    return if (dest is Location.Document) DocumentTransfer(fs, check) else fs
}

internal fun Location.Document.isExternalStorage() =
    treeUri.substringBefore("/tree/") == "content://com.android.externalstorage.documents"

// ExternalStorageProvider IDs are paths. Keep stronger local evidence in
// the confirmation when scoped-storage permissions permit a local stat.
internal fun Entry.bindExternalIdentity(): Entry {
    val doc = location as? Location.Document ?: return this
    val local = try {
        val file = doc.externalPath() ?: return this
        val path = Location.Local(file.path)
        FileSystems.of(path).stat(path)
    } catch (_: FsException) {
        return this
    } catch (_: SecurityException) {
        return this
    }
    if (type != local.type || local.device == null || local.inode == null) return this
    return copy(device = local.device, inode = local.inode)
}

// Resolve only Android's external storage provider. Other document IDs are opaque.
internal fun Location.Document.externalPath(): File? {
    if (!isExternalStorage()) return null
    val volume = documentId.substringBefore(':')
    val relative = documentId.substringAfter(':', "/")
    if (relative.startsWith('/') || relative.split('/').any { it == ".." }) return null
    val root = when {
        volume == "primary" -> primaryStorage()
        volume.matches(Regex("[a-fA-F0-9-]+")) -> File("/storage", volume)
        else -> return null
    }
    return canonical(File(root, relative))
}

private fun canonical(file: File): File = try {
    file.canonicalFile
} catch (failure: IOException) {
    throw FsException(FsError.IO, "Cannot confirm the destination path", failure)
}

internal fun remoteAliases(a: Location.Remote, b: Location.Remote, profile: (String) -> Connection?): Boolean {
    val samePath = RemotePaths.normalize(a.path) == RemotePaths.normalize(b.path)
    if (a.connectionId == b.connectionId) return samePath
    val x = profile(a.connectionId) ?: return false
    val y = profile(b.connectionId) ?: return false
    if (x.protocol != y.protocol) return false
    if (x.protocol == Protocol.WEBDAV) {
        return WebDavSession.resourceUrl(WebDavSession.baseUrl(x), a.path) ==
            WebDavSession.resourceUrl(WebDavSession.baseUrl(y), b.path)
    }
    if (!samePath || x.username != y.username) return false
    if (x.protocol == Protocol.SFTP && !x.hostKey?.fingerprint.isNullOrBlank() &&
        x.hostKey?.fingerprint == y.hostKey?.fingerprint) return true
    if (x.host != y.host || x.port != y.port) return false
    return x.protocol == Protocol.SFTP || (x.share == y.share && x.domain == y.domain)
}

internal fun indistinguishable(a: Entry, b: Entry): Boolean {
    fun opaque(loc: Location) = loc is Location.Document && loc.externalPath() == null
    val localOrDoc = { loc: Location -> loc is Location.Document || loc is Location.Local }
    return localOrDoc(a.location) && localOrDoc(b.location) && (opaque(a.location) || opaque(b.location)) &&
        a.name == b.name && a.size == b.size && a.modified == b.modified
}

private fun Entry.sameLocalIdentity(other: Entry) =
    inode != null && device != null && device == other.device && inode == other.inode

/** Identities are comparable only within local storage or within one saved connection. */
private fun Entry.provenDistinct(other: Entry): Boolean {
    val x = location
    val y = other.location
    if (inode == null || other.inode == null) return false
    if (x is Location.Local && y is Location.Local)
        return device != null && other.device != null && !sameLocalIdentity(other)
    return x is Location.Remote && y is Location.Remote && x.connectionId == y.connectionId && inode != other.inode
}

internal fun aliases(a: Entry, b: Entry): Boolean {
    val x = a.location
    val y = b.location
    if (x is Location.Document && y is Location.Local) return x.externalPath() == canonical(File(y.path))
    if (y is Location.Document && x is Location.Local) return y.externalPath() == canonical(File(x.path))
    return x == y ||
        a.sameLocalIdentity(b) ||
        (x is Location.Document && y is Location.Document && x.documentId == y.documentId &&
            x.treeUri.substringBefore("/tree/") == y.treeUri.substringBefore("/tree/")) ||
        (x is Location.Remote && y is Location.Remote && remoteAliases(x, y) { Remote.store.get(it) })
}

private inline fun <T> orMissing(block: () -> T): T? = try { block() } catch (e: FsException) {
    if (e.error != FsError.NOT_FOUND) throw e
    null
}

private fun child(fs: FileSystem, dir: Location, name: String): Entry? {
    validateName(name)
    return orMissing { fs.stat(fs.child(dir, name)) }
}

private fun Entry.snapshot() = JSONObject().put("location", location.toJson()).put("name", name)
    .put("type", type.name).put("size", size).put("modified", modified).put("mode", mode)
    .put("smbWriteTime", smbWriteTime).put("smbChangeTime", smbChangeTime)
    .put("device", device).put("inode", inode).put("changed", changed).put("etag", etag)
    .put("target", linkTarget).put("links", links).put("uid", uid).put("gid", gid)

/**
 * Android can give a volume another device number each time it mounts it, so the saved ones can mean nothing
 * now, or another volume. Gives every saved entry the number that its volume has now, before anything
 * compares them: two numbers for one file would make it look like two files. A volume is known by its
 * path. Everything else about an entry, first its inode, must still match (ADR-0013).
 */
private fun JSONObject.renumberVolumes(): Boolean = decode {
    val saved = LinkedHashMap<Pair<String, Long>, MutableList<Pair<JSONObject, Location.Local>>>()
    fun collect(value: Any?) {
        when (value) {
            is JSONArray -> for (i in 0 until value.length()) collect(value.opt(i))
            is JSONObject -> {
                if (value.has("location") && value.has("device")) {
                    val at = Location.fromJson(value.getJSONObject("location"))
                    val local = at as? Location.Local ?: (at as? Location.Document)?.externalPath()?.let { Location.Local(it.path) }
                    val volume = local?.let { FileSystems.of(it).volume(it) }
                    if (volume != null) saved.getOrPut(volume to value.getLong("device")) { ArrayList() }.add(value to local)
                }
                value.keys().forEach { collect(value.opt(it)) }
            }
        }
    }
    collect(opt("destination"))
    collect(this)
    var changed = false
    for ((key, entries) in saved) {
        val now = entries.firstNotNullOfOrNull { (_, at) ->
            try { FileSystems.of(at).stat(at).device } catch (_: FsException) { null }
        }
        if (now == null || now == key.second) continue
        for ((entry, _) in entries) entry.put("device", now)
        changed = true
    }
    changed
}

/** The parts of a [snapshot] that say where an entry is, without the version it had there. */
private fun JSONObject.place() = JSONObject().put("location", getJSONObject("location"))
    .put("name", getString("name")).put("type", getString("type"))

private fun JSONObject.entry(): Entry {
    fun number(k: String) = if (has(k)) getLong(k) else null
    return Entry(Location.fromJson(getJSONObject("location")), getString("name"), EntryType.valueOf(getString("type")),
        number("size"), number("modified"), number("mode")?.toInt(), links = number("links"),
        uid = number("uid")?.toInt(), gid = number("gid")?.toInt(), linkTarget = opt("target") as? String,
        smbWriteTime = number("smbWriteTime"), smbChangeTime = number("smbChangeTime"),
        device = number("device"), inode = number("inode"), changed = number("changed"), etag = opt("etag") as? String)
}

internal fun Entry.matches(observed: Entry, childrenChanged: Boolean = false): Boolean =
    matchesBound(if (location is Location.Document && inode != null) observed.bindExternalIdentity() else observed, childrenChanged)

/** As [matches], for an entry that already has the identity it is compared by. */
internal fun Entry.matchesBound(now: Entry, childrenChanged: Boolean = false): Boolean {
    if (type != now.type || location != now.location || name != now.name ||
        device != now.device || inode != now.inode) return false
    if (childrenChanged && type == EntryType.DIRECTORY) return true
    return size == now.size && modified == now.modified && changed == now.changed &&
        smbWriteTime == now.smbWriteTime && smbChangeTime == now.smbChangeTime &&
        (sameValidator(this, now) || sameFolderValidator(this, now)) && linkTarget == now.linkTarget && mode == now.mode
}

/**
 * Whether [now] is this file on this device with only another change time. That alone says nothing about
 * the contents: the system gives files a new one when it scans the storage after a start (ADR-0013).
 */
internal fun Entry.onlyTimeDiffers(now: Entry): Boolean = location is Location.Local && type == EntryType.FILE &&
    device != null && inode != null && changed != null && now.changed != null && changed != now.changed &&
    // A finished receipt no longer holds these three.
    (links == null || links == now.links) && (uid == null || uid == now.uid) && (gid == null || gid == now.gid) &&
    copy(changed = now.changed).matches(now)

// A visible copy changes size and timestamps while the backend writes it.
private fun Entry.samePublication(final: Entry) = location == final.location && name == final.name &&
    type == final.type && device == final.device && inode == final.inode

private fun Entry.recheck(childrenChanged: Boolean = false) {
    if (!matches(FileSystems.of(location).stat(location), childrenChanged)) invalid("Item changed. Kept $name")
}

private fun Entry.contents(): List<Entry> {
    if (type != EntryType.DIRECTORY) invalid("Expected a folder")
    val listing = FileSystems.of(location).list(location)
    if (!listing.complete) invalid(listOfNotNull("Incomplete listing. Kept $name", listing.note).joinToString(". "))
    return listing.entries
}

/** Preorder, with each item anchored to a parent index and an immutable source observation. */
private suspend fun plan(
    roots: List<Location>, selected: List<Entry>? = null,
    /** Whether a selected folder may have other contents by now. */
    newContents: Boolean = false,
    /** Whether a selected file may have another change time. Its contents were never read, so it is planned as it is now. */
    newTime: Boolean = false, pauseIfOffline: Boolean = false, check: suspend () -> Unit,
): JSONArray {
    val result = JSONArray()
    val active = LinkedHashMap<Location, Entry>()
    suspend fun visit(location: Location, observed: Entry?, parent: Int, depth: Int) {
        check()
        if (depth > 512 || location in active) invalid("Folder cycle or path too deep")
        for (ancestor in active.values) ancestor.recheck()
        val entry = FileSystems.of(location).stat(location)
        if (observed != null && !observed.matches(entry, childrenChanged = newContents && parent < 0) &&
            !(newTime && observed.onlyTimeDiffers(entry))) invalid("Item changed. Kept ${observed.name}")
        val index = result.length()
        val planned = when {
            selected == null -> entry
            // The identity just compared. Looking it up again could find another file.
            observed?.inode != null -> entry.copy(device = observed.device, inode = observed.inode)
            else -> entry.bindExternalIdentity()
        }
        result.put(planned.snapshot().put("parent", parent))
        if (entry.type == EntryType.DIRECTORY) {
            check()
            if (active.values.any { aliases(it, entry) }) invalid("Folder cycle")
            active[location] = planned
            for (ancestor in active.values) ancestor.recheck()
            for (child in entry.contents()) visit(child.location, child, index, depth + 1)
        }
        active.remove(location)
    }
    roots.forEachIndexed { i, root ->
        try {
            visit(root, selected?.get(i), -1, 0)
        } catch (e: FsException) {
            // A deletion plan runs before submission. Only transfers have a job to resume here.
            if (pauseIfOffline) root.checkSourceStorage(e)
            throw e
        }
    }
    return result
}

private class Item(val index: Int, val source: Entry, val parent: Item?) {
    val key = index.toString() // index into the frozen plan, never a display name
    /** The ctime seen after this job removed or renamed another hard link to this file, or before it read this file. */
    var changed: Long? = null
    val expected get() = changed?.let { source.copy(changed = it) } ?: source
    fun matches(observed: Entry, childrenChanged: Boolean = false) = expected.matches(observed, childrenChanged)
    fun recheck() { if (!matches(fs.stat(source.location))) invalid("Item changed. Kept ${source.name}") }
    var hasChildren = false
        private set
    init { parent?.hasChildren = true }
    val rel: String = if (parent == null) source.name else "${parent.rel}/${source.name}"
    val fs get() = FileSystems.of(source.location)
    fun checkParents() {
        parent?.let {
            it.checkParents()
            it.source.recheck(childrenChanged = true)
            val dir = it.source.location
            val loc = source.location
            val backend = fs
            if (dir is Location.Document && loc is Location.Document && backend is DocumentFileSystem &&
                !backend.contains(dir, loc)) invalid("Cannot confirm document membership. Source kept.")
        }
    }
}

/**
 * Local hard links in one plan. Removing one changes the ctime of the others. The new ctime is
 * saved in [state] under the first link's key. Without it the others count as changed and are kept.
 */
private class HardLinks(items: List<Item>, private val state: JSONObject) {
    private fun Item.identity() = source.takeIf {
        it.location is Location.Local && it.type != EntryType.DIRECTORY && it.device != null && it.inode != null
    }?.let { it.device to it.inode }
    private val groups = items.filter { it.identity() != null }.groupBy { it.identity() }.filterValues { it.size > 1 }
    private val gone = HashSet<Item>()
    init {
        for (group in groups.values) if (state.has(key(group))) expect(group, state.getLong(key(group)))
    }
    private fun key(group: List<Item>) = LINK_CHANGED + group.first().key
    private fun expect(group: List<Item>, changed: Long) = group.forEach { it.changed = changed }
    fun gone(item: Item) { gone.add(item) }

    /**
     * Call at once after this job removed or renamed [item]. All links show the same file, so one
     * look is enough. Returns the state to save with the removal, or null if a link may have changed.
     */
    fun removed(item: Item): List<String>? {
        gone.add(item)
        val group = groups[item.identity()] ?: return null
        val left = group.lastOrNull { it !in gone } ?: return null
        val now = try { left.fs.stat(left.source.location) } catch (_: FsException) { return null }
        val changed = now.changed ?: return null
        val before = left.expected
        if (before.changed == null || !before.copy(changed = changed).matches(now) || before.uid != now.uid || before.gid != now.gid) return null
        state.put(key(group), changed)
        expect(group, changed)
        return listOf(key(group))
    }
}

private const val LINK_CHANGED = "linkChanged"

private fun JSONObject.validateLinkChanged(key: String, items: List<Item>) {
    val source = items[key.removePrefix(LINK_CHANGED).planIndex(items.size)].source
    valid(source.location is Location.Local && source.type != EntryType.DIRECTORY && source.changed != null &&
        (opt(key) is Long || opt(key) is Int))
}

private fun JSONArray.items(): List<Item> {
    val items = ArrayList<Item>(length())
    for (i in 0 until length()) {
        val obj = getJSONObject(i)
        items.add(Item(i, obj.entry(), obj.getInt("parent").takeIf { it >= 0 }?.let { items[it] }))
    }
    return items
}

private fun Item.checkRemoval(): Entry {
    checkParents()
    if (source.type == EntryType.DIRECTORY) {
        source.recheck(childrenChanged = hasChildren)
        if (source.contents().isNotEmpty()) invalid("Folder is no longer empty. Kept ${source.name}")
    }
    val observed = fs.stat(source.location)
    if (!matches(observed, childrenChanged = hasChildren)) invalid("Source changed. Original kept.")
    return observed
}

// A deleted SAF ID need no longer pass isChildDocument. Verify every
// surviving ancestor and require a complete listing of the direct parent.
// A provider with stable IDs still resolves a child moved to a sibling folder,
// so a live saved ID keeps the outcome uncertain. If the provider refuses
// the lookup or stops, the job cannot confirm the deletion either.
private fun Item.confirmedAbsent(): Boolean {
    if (source.location is Location.Document && parent != null) {
        parent.checkParents()
        parent.source.recheck(childrenChanged = true)
        if (parent.source.contents().any { it.location == source.location || it.name == source.name }) return false
        return orMissing { fs.stat(source.location) } == null
    }
    checkParents()
    if (orMissing { fs.stat(source.location) } != null) return false
    if (parent == null) checkStorage()
    return true
}

/**
 * A card that was taken out or a stopped provider also answers "not found". A selected item is
 * known to be gone only while the folder it was in, or its document tree, is still there.
 */
private fun Item.checkStorage() {
    if (!source.location.hasStorage(fs)) {
        val prompt = "Storage unavailable. Connect it again and choose Resume. If the folder is gone for good, " +
            "choose Cancel. It is not known whether ${source.name} was deleted."
        throw FsException(FsError.INVALID, prompt, InvalidCheckpoint(prompt))
    }
}

private fun Location.hasStorage(fs: FileSystem): Boolean {
    val holder = if (this is Location.Document) {
        val id = treeUri.substringAfter("/tree/").substringBefore('/')
        copy(documentId = URLDecoder.decode(id.replace("+", "%2B"), "UTF-8"))
    } else fs.parent(this)
    return holder != null && orMissing { fs.stat(holder) }?.isDirectory == true
}

private fun Location.checkSourceStorage(error: FsException) {
    if (error.cause is InvalidCheckpoint) throw error
    if (error.error == FsError.DISCONNECTED) throw FsException(FsError.INVALID, UNREACHABLE, Unreachable())
    if (error.error != FsError.NOT_FOUND && error.error != FsError.IO) return
    val available = try { hasStorage(FileSystems.of(this)) } catch (e: FsException) {
        if (e.cause is InvalidCheckpoint || !e.mayPass()) throw e
        false
    }
    if (!available) unusable("The storage for $name is unavailable. Connect it and choose Resume. " +
        "If the folder is gone for good, choose Cancel.")
}

private fun Item.webDavFolder(): WebDavCollections? {
    if (source.type != EntryType.DIRECTORY) return null
    val location = source.location as? Location.Remote ?: return null
    return (fs as? WebDavCollections)?.takeIf { it.isWebDav(location) }
}

/** Never adopt a prefix match. Only the exact job-owned sibling may be moved,
 * and only by a WebDAV MOVE with Overwrite: F, even after observing a free name. */
private fun Item.reconcileDelete(isolation: JSONObject?): ItemResult {
    val original = source.location
    if (isolation == null) {
        if (!confirmedAbsent()) invalid("Deletion was interrupted. Confirm again to delete this item.")
        if (original is Location.Remote && webDavFolder() != null) {
            // Older journals recorded no random suffix. Never take ownership by prefix.
            val parent = fs.parent(original) ?: invalid("Cannot reconcile the server root")
            val siblings = fs.list(parent)
            val candidates = siblings.entries.filter { it.name.startsWith(webDavDeletePrefix(source.name)) ||
                it.name.startsWith(".${source.name}.filexplorer-delete-") }
            if (!siblings.complete || candidates.isNotEmpty())
                invalid("Check ${original.path} and its hidden siblings: ${candidates.joinToString { it.name }}")
        }
        return ItemResult(rel, ItemOutcome.DONE)
    }
    original as Location.Remote
    val name = isolation.getString("hidden")
    val parent = RemotePaths.parent(original.path) ?: damaged()
    val hidden = original.copy(path = RemotePaths.join(parent, name))
    try {
        checkParents()
        val dav = webDavFolder() ?: invalid("WebDAV connection unavailable")
        val sibling = orMissing { fs.stat(hidden) }
        val current = orMissing { fs.stat(original) }
        if (sibling == null && current == null) invalid("Deletion uncertain. The isolation move may still be pending")
        if (sibling?.type != EntryType.DIRECTORY || current != null) invalid("Deletion was interrupted")
        dav.restoreCollection(original, name)
        return ItemResult(rel, ItemOutcome.FAILED, "Deletion interrupted. Restored ${original.path} from ${hidden.path}")
    } catch (e: FsException) {
        if (e.waitsForUser()) throw e
        return ItemResult(rel, ItemOutcome.FAILED, "${e.userMessage}. Check ${original.path} and ${hidden.path}")
    }
}

/** No fresh walk on recovery. An unacknowledged delete may already have succeeded. */
object DeleteJob : JobKind {
    override val kind = "ops.delete"

    override suspend fun run(spec: JSONObject, ctx: JobContext) = execute(spec, ctx)

    private suspend fun execute(spec: JSONObject, ctx: JobContext) {
        val items = (spec.optJSONArray("plan") ?: invalid("Confirm deletion again. No saved plan."))
            .checkedPlan(Operations.locations(spec.getJSONArray("targets")))
        ctx.state.validateDelete(items, ctx.previousResults)
        val missing = items.checkDocumentSources(ctx, deleting = true)
        val outcomes = ctx.state.optJSONObject("outcomes") ?: JSONObject().also {
            ctx.state.put("outcomes", it)
            ctx.saveState(listOf("outcomes"))
        }
        val blocked = HashSet<Item>()
        val links = HardLinks(items, ctx.state)
        fun progress(item: Item? = null) = ctx.progress(0, null, outcomes.length(), items.size, item?.rel)
        for (item in items.asReversed()) {
            ctx.checkpoint()
            val key = item.key
            if (!outcomes.has(key)) {
                progress(item)
                var linkChanged: List<String>? = null
                val unsure = ctx.state.optString("deleting") == key
                val result = try {
                    when {
                        item in missing && ctx.state.optString("deleting") != key ->
                            ItemResult(item.rel, ItemOutcome.FAILED, SOURCE_GONE)
                        item in blocked -> ItemResult(item.rel, ItemOutcome.SKIPPED, "Kept because a child could not be deleted")
                        ctx.state.optString("deleting") == key -> item.reconcileDelete(ctx.state.optJSONObject("isolation"))
                        else -> {
                            ctx.checkpoint()
                            val location = item.source.location
                            if (ctx.recovered && location is Location.Document && location.isExternalStorage() &&
                                (item.source.inode == null || item.source.device == null))
                                invalid("Cannot confirm this document after interruption. Select it and confirm deletion again.")
                            val expected = item.checkRemoval()
                            val dav = item.webDavFolder()
                            val hidden = dav?.let {
                                val original = expected.location as Location.Remote
                                val parent = RemotePaths.parent(original.path) ?: invalid("Cannot delete the server root")
                                val name = webDavIsolationName(expected.name)
                                val sibling = original.copy(path = RemotePaths.join(parent, name))
                                if (orMissing { item.fs.stat(sibling) } != null) invalid("Isolation name is already in use: $name")
                                name
                            }
                            ctx.checkpoint()
                            ctx.state.put("deleting", key)
                            if (hidden != null) ctx.state.put("isolation", JSONObject()
                                .put("original", (expected.location as Location.Remote).path)
                                .put("prefix", webDavDeletePrefix(expected.name)).put("hidden", hidden))
                            ctx.saveState(listOf("deleting"), listOf("isolation"))
                            val isolation = ctx.state.optJSONObject("isolation")
                            fun mark(on: Boolean) {
                                ctx.state.put("deleting", key.takeIf { on }).put("isolation", isolation.takeIf { on })
                                ctx.saveState(listOf("deleting"), listOf("isolation"))
                            }
                            RemoteCancellation.current?.unsent = RemoteCancellation.Unsent({ mark(false) }, { mark(true) })
                            item.checkParents()
                            // The observation just made holds no identity for a document, but the plan can.
                            if (location is Location.Document && !item.matches(item.fs.stat(location), childrenChanged = item.hasChildren))
                                invalid("Source changed. Original kept.")
                            if (hidden != null) item.fs.delete(expected.location, hidden, expected)
                            else item.fs.deleteObserved(expected)
                            linkChanged = links.removed(item)
                            ItemResult(item.rel, ItemOutcome.DONE)
                        }
                    }
                } catch (e: FsException) {
                    if (e.signInGivenUp() && !unsure) {
                        // The sign-in comes before the request, so nothing was deleted.
                        ctx.state.remove("deleting")
                        ctx.state.remove("isolation")
                        ctx.saveState(listOf("deleting"), listOf("isolation"))
                    }
                    if (e.cause is InvalidCheckpoint) throw e
                    LocalNetwork.pausing(e)?.let { throw it } // and [reconcileDelete] goes on after Resume
                    ItemResult(item.rel, ItemOutcome.FAILED, e.userMessage)
                } finally {
                    RemoteCancellation.current?.unsent = null
                }
                ctx.state.remove("deleting")
                ctx.state.remove("isolation")
                outcomes.put(key, result.outcome.name)
                progress(item)
                ctx.commit(result, *listOfNotNull(listOf("deleting"), listOf("isolation"), listOf("outcomes", key), linkChanged).toTypedArray())
            }
            if (outcomes.getString(key) == ItemOutcome.DONE.name) links.gone(item)
            else item.parent?.let { blocked.add(it) }
        }
        progress()
    }
}

object ChecksumJob : JobKind {
    override val kind = "ops.checksum"
    override val changesFiles get() = false

    override fun onEnded(id: String) = ArchiveAccess.release(id)

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        val targets = Operations.locations(spec.getJSONArray("targets"))
        ArchiveAccess.reading(spec, ctx, targets) { hash(targets, spec, ctx) }
    }

    private suspend fun hash(targets: List<Location>, spec: JSONObject, ctx: JobContext) {
        val algorithm = spec.getString("algorithm")
        // Actual bytes hashed per index. Legacy journals contain only display names.
        val lengths = ctx.state.optJSONObject("lengths") ?: JSONObject().also { saved ->
            val previous = ctx.previousResults
            for ((i, target) in targets.withIndex()) {
                ctx.checkpoint()
                if (previous.getOrNull(i)?.name != target.display) break
                saved.put(i.toString(), if (previous[i].outcome == ItemOutcome.DONE) -1L else 0L)
            }
            ctx.state.put("lengths", saved)
            ctx.saveState(listOf("lengths"))
        }
        ArchiveAccess.unlock(ctx, targets.filterIndexed { i, _ -> !lengths.has(i.toString()) })
        var base = 0L
        var unknown = false
        val sizes = targets.mapIndexed { i, target ->
            ctx.checkpoint()
            if (lengths.has(i.toString())) lengths.getLong(i.toString()).let {
                if (it < 0) unknown = true else base += it
                it.coerceAtLeast(0)
            }
            else try { FileSystems.of(target).stat(target).takeUnless { it.isDirectory }?.size ?: 0L }
            catch (e: FsException) { if (e.waitsForUser()) throw e else 0L }
        }
        var total = sizes.sum()
        fun progress(bytes: Long, current: String?) =
            ctx.progress(bytes, if (unknown) null else maxOf(total, bytes), lengths.length(), targets.size, current)
        for ((i, t) in targets.withIndex()) {
            ctx.checkpoint()
            if (lengths.has(i.toString())) continue
            var actual = 0L
            val result = try {
                val fs = FileSystems.of(t)
                if (fs.stat(t).isDirectory) ItemResult(t.display, ItemOutcome.SKIPPED, "Folder")
                else {
                    val hash = fs.openInput(t).use { input ->
                        Transfer.hash(input, algorithm, ctx) { bytes ->
                            actual = bytes
                            progress(base + bytes, t.name)
                        }
                    }
                    ItemResult(t.display, ItemOutcome.DONE, "$algorithm ${Transfer.hex(hash)}")
                }
            } catch (e: FsException) {
                if (e.waitsForUser()) throw e
                ItemResult(t.display, ItemOutcome.FAILED, e.userMessage)
            } catch (e: IOException) {
                ItemResult(t.display, ItemOutcome.FAILED, e.message)
            }
            total += actual - sizes[i]
            base += actual
            lengths.put(i.toString(), actual)
            progress(base, t.name)
            ctx.commit(result, listOf("lengths", i.toString()))
        }
        progress(base, null)
    }
}

object TransferJob : JobKind {
    override val kind = "ops.transfer"

    // The DONE receipt proves the copy was published. A retained file means the move was incomplete.
    // A retained folder holds nothing of its own. What else is still in it has its own result.
    override fun hasIncompleteItems(state: JSONObject): Boolean = state.keys().asSequence().any {
        val receipt = if (it.startsWith("item")) state.optJSONObject(it) else null
        receipt?.optString("phase") == "retained" &&
            receipt.optJSONObject("final")?.optString("type") != EntryType.DIRECTORY.name
    }

    override fun onEnded(id: String) = ArchiveAccess.release(id)

    override fun onEnded(job: JobSnapshot, state: JSONObject) = NotedItems.jobEnded(job.id, changedNothing(job, state))

    override suspend fun run(spec: JSONObject, ctx: JobContext) =
        ArchiveAccess.reading(spec, ctx, Operations.locations(spec.getJSONArray("sources"))) {
            val notes = mutableListOf<String>()
            RemoteNotes.to({ notes += it }) {
                SftpChecks.forJob { runWithSync(spec, ctx, notes) { target, parent -> syncLocalDestination(target, parent) } }
            }
        }

    internal suspend fun runWithSync(
        spec: JSONObject, ctx: JobContext, notes: MutableList<String> = mutableListOf(), sync: (Entry, Location) -> Unit,
    ) {
        val sources = Operations.locations(spec.getJSONArray("sources"))
        val dest = Location.fromJson(spec.getJSONObject("dest"))
        val state = ctx.state
        val worker = currentCoroutineContext()[kotlinx.coroutines.Job]
        val targetFs = destinationFs(dest) {
            runBlocking(worker ?: kotlin.coroutines.EmptyCoroutineContext) { ctx.checkpoint() }
        }
        state.validateLegacy()
        val replay = state.has("plan")
        if (!replay) {
            val done = state.optJSONArray("done") ?: JSONArray()
            val oldKeys = (0 until done.length()).mapTo(HashSet()) { done.getString(it) }
            val oldOutcomes = state.optJSONObject("outcomes") ?: JSONObject()
            ctx.previousResults.forEach {
                // No phase record means a result cannot identify a destination branch.
                // Exclude the entire branch, including any descendants added since then.
                if (it.outcome == ItemOutcome.DONE && it.name !in oldKeys && !oldOutcomes.has(it.name))
                    oldOutcomes.put(it.name, Outcome.SKIPPED.name)
                done.put(it.name)
            }
            if (done.length() > 0) state.put("done", done)
            ArchiveAccess.unlock(ctx, sources)
            // The device can have restarted since the user chose these, also while the job waited in the queue.
            val chosen = JSONObject(spec.toString()).apply { renumberVolumes() }
            val accepted = chosen.accepted(sources)
            val folder = chosen.acceptedFolder(dest)
            folder?.checkSavedFolder(targetFs)
            val plan = plan(sources, accepted, newContents = !spec.getBoolean("move"), newTime = true,
                pauseIfOffline = true, check = ctx::checkpoint)
            ctx.checkpoint()
            val items = plan.items()
            // Again, because planning many items takes time. A lost folder or server pauses the job, as with a saved plan.
            folder?.checkSavedFolder(targetFs)
            val directory = Operations.checkDestination(items.filter { it.parent == null }.map { it.source },
                dest, spec.newNames(), ctx::checkpoint, targetFs, pauseIfOffline = true)
            if (folder?.matches(directory, childrenChanged = true) == false) folder.otherFolder()
            if (items.any { aliases(it.source, directory) }) invalid("Cannot transfer a folder into itself")
            // Outcomes and done lists from the oldest journals lack identity. Carry them as exclusions only.
            if (oldOutcomes.length() != 0) state.put("legacyOutcomes", oldOutcomes)
            state.put("plan", plan).put("destination", directory.snapshot())
            state.put("outcomes", JSONObject())
            ctx.saveState()
        } else if (state.renumberVolumes()) ctx.saveState()
        // One-shot: folders are "given" only by the user's Resume after a confirmable pause.
        val flagged = state.has(RESUME_CONFIRMATION)
        val confirmation = state.remove(RESUME_CONFIRMATION)
        val items = (state.optJSONArray("plan") ?: damaged()).checkedPlan(sources)
        val confirmed = (confirmation as? JSONObject)?.confirmedFolders(items.size).orEmpty()
        val destination = state.validateTransfer(items, dest, spec.getBoolean("move"), ctx.previousResults)
        val rebound = if (replay) items.validateLiveFolders(ctx, destination, targetFs, spec.getBoolean("move"), confirmed)
            else emptyList()
        if (flagged) ctx.saveState(listOf(RESUME_CONFIRMATION), *rebound.toTypedArray())
        val missing = items.checkDocumentSources(ctx, deleting = false)
        items.checkDocumentDestinations(ctx, dest, targetFs)
        TransferRun(spec, ctx, destination, targetFs, items, sync, replay, missing, notes).run()
    }
}

private fun JSONObject.accepted(sources: List<Location>): List<Entry>? {
    if (!has(ACCEPTED)) return null
    return decode {
        val saved = getJSONArray(ACCEPTED)
        (0 until saved.length()).map { saved.getJSONObject(it).checkedEntry() }.also { valid(it.map(Entry::location) == sources) }
    }
}

private fun JSONObject.acceptedFolder(dest: Location): Entry? = if (!has(ACCEPTED_FOLDER)) null
    else decode { getJSONObject(ACCEPTED_FOLDER).checkedEntry().also { valid(it.location == dest) } }

/** Whether a copy into the folder its items are in makes new names, instead of being refused. */
private fun JSONObject.newNames() = has(ACCEPTED) && !getBoolean("move")

private enum class Outcome(val result: ItemOutcome) {
    DONE(ItemOutcome.DONE), SKIPPED(ItemOutcome.SKIPPED), FAILED(ItemOutcome.FAILED), CHANGED(ItemOutcome.FAILED)
}

/** Reject JSON coercions (e.g. "0" as an index), extra fields, and inconsistent
 * receipts before the first call which could change either filesystem. */
private fun damaged(): Nothing = throw FsException(FsError.INVALID,
    "Damaged job checkpoint. Check what the job has already done.", InvalidCheckpoint())
private fun valid(ok: Boolean) { if (!ok) damaged() }

private inline fun <T> decode(block: () -> T): T = try {
    block()
} catch (_: org.json.JSONException) {
    damaged()
} catch (_: IllegalArgumentException) {
    damaged()
} catch (_: IndexOutOfBoundsException) {
    damaged()
}

private fun sameJson(value: Any?, expected: Any?): Boolean = when {
    value is JSONObject && expected is JSONObject -> value.length() == expected.length() &&
        value.keys().asSequence().all { sameJson(value.opt(it), expected.opt(it)) }
    value is Number && expected is Number -> value.toString() == expected.toString()
    else -> value == expected
}

private fun JSONObject.checkedEntry(parent: Int? = null): Entry {
    val entry = entry()
    val canonical = entry.snapshot()
    if (parent != null) canonical.put("parent", parent)
    valid(sameJson(this, canonical))
    return entry
}

private fun below(dir: Location, entry: Entry): Boolean {
    val loc = entry.location
    validateName(entry.name)
    return when (dir) {
        is Location.Local -> loc == Location.Local(dev.muntedcrocodile.filexplorer.fs.joinPath(dir.path, entry.name))
        is Location.Document -> loc is Location.Document && loc.treeUri == dir.treeUri && loc != dir
        is Location.Remote -> loc is Location.Remote && loc.connectionId == dir.connectionId &&
            loc.path == RemotePaths.join(dir.path, entry.name)
        is Location.Archive -> loc is Location.Archive && loc.container == dir.container &&
            loc.path == listOf(dir.path, entry.name).filter(String::isNotEmpty).joinToString("/")
    }
}

private fun JSONArray.checkedPlan(roots: List<Location>): List<Item> = decode {
    val result = ArrayList<Item>()
    var nextRoot = 0
    for (i in 0 until length()) {
        val obj = getJSONObject(i)
        val index = obj.opt("parent") as? Int ?: damaged()
        val entry = obj.checkedEntry(index)
        val parent = if (index == -1) {
            valid(entry.location == roots.getOrNull(nextRoot++))
            null
        } else {
            val previous = result.getOrNull(index) ?: damaged()
            valid(previous.source.type == EntryType.DIRECTORY && below(previous.source.location, entry))
            previous
        }
        result.add(Item(i, entry, parent))
    }
    valid(nextRoot == roots.size)
    result
}

/** A persisted document ID identifies an object in a grant, not its parent.
 * Check all active edges against fresh, complete provider listings before any mutation.
 * Entries already removed by this job need not still be listed. Returns the items whose
 * source is plainly gone, with their descendants: neither the saved ID nor the name is
 * listed and the provider no longer resolves the ID. Callers fail only those items.
 * Any other disagreement with the listing is inconsistent and pauses the job. */
private suspend fun List<Item>.checkDocumentSources(ctx: JobContext, deleting: Boolean): Set<Item> {
    val members = HashMap<Location, Set<Pair<Location, String>>>()
    val outcomes = ctx.state.optJSONObject("outcomes")
    val missing = HashSet<Item>()
    for (item in this) {
        if (item.parent != null && item.parent in missing) {
            missing.add(item)
            continue
        }
        val parent = item.parent?.source ?: continue
        if (parent.location !is Location.Document) continue
        val outcome = outcomes?.opt(item.key)
        if (deleting && (outcome != null || ctx.state.opt("deleting") == item.key)) continue
        val phase = ctx.state.optJSONObject("item${item.key}")?.opt("phase")
        // An earlier run may have found this folder gone and then paused before it reached the
        // descendants, which can still have originals to put back.
        val reported = !deleting && outcome == "FAILED" && phase == "published" && item.source.type == EntryType.DIRECTORY
        if (!deleting && !reported && (outcome != null && outcome != "DONE" ||
                phase in setOf("deleted", "deleting", "retained"))) continue
        ctx.checkpoint()
        val children = members.getOrPut(parent.location) {
            parent.contents().mapTo(HashSet()) { it.location to it.name }
        }
        if ((item.source.location to item.source.name) in children) continue
        if (reported) {
            if (children.none { it.first == item.source.location || it.second == item.source.name } && !item.resolves())
                missing.add(item)
            continue
        }
        // Renamed, replaced or moved elsewhere in the grant is not a plain absence.
        valid(children.none { it.first == item.source.location || it.second == item.source.name })
        valid(!item.resolves())
        missing.add(item)
    }
    return missing
}

/** A deleted document ID can fail the provider's tree check instead of reporting NOT_FOUND. */
private fun Item.resolves(): Boolean = try {
    fs.stat(source.location)
    true
} catch (e: FsException) {
    if (e.error != FsError.NOT_FOUND && e.error != FsError.ACCESS_DENIED) throw e
    false
}

private const val SOURCE_KEPT = "Replaced. Source kept, because it may be the same file under another address"
private const val NAME_UNSURE = "Copied. Source kept, because FileXplorer could not confirm that the server refuses to replace a file"
private const val SOURCE_GONE = "Source no longer exists"

private const val UNREACHABLE = "The server can't be reached. Choose Resume when it can be reached again."

/** The checkpoint is fine, but nobody can look at the folder now. */
private class Unreachable : InvalidCheckpoint(UNREACHABLE)

/**
 * Seconds before each new look at a replacement that a lost connection interrupted. The first look
 * comes at once. After the last one the job pauses.
 */
private val PUT_BACK_WAITS = listOf(0, 2, 5, 10, 20, 30, 30, 30)
private const val MAX_RESTORES = 3
/** For a request that was on its way when the connection was lost. */
private const val LATE_REQUEST_MS = 5_000L

private fun FsException.mayPass() = error == FsError.DISCONNECTED || error == FsError.IO || cause is Unreachable

private fun Entry.checkSavedFolder(fs: FileSystem) {
    val actual = try { fs.stat(location) } catch (e: FsException) {
        if (e.waitsForUser()) throw e
        if (e.error == FsError.DISCONNECTED) throw FsException(FsError.INVALID, UNREACHABLE, Unreachable())
        if (e.error != FsError.NOT_FOUND) damaged()
        missingFolder()
    }
    if (!matches(actual, childrenChanged = true)) otherFolder()
}

private fun Entry.missingFolder(): Nothing = unusable("The folder $name can't be found. If it is on a card or drive, " +
    "connect it and choose Resume. Otherwise cancel this job and start it again.")

private fun Entry.otherFolder(): Nothing =
    unusable("The folder $name is not the one this job used before. Nothing more was changed. Cancel this job and start it again.")

private fun unusable(prompt: String): Nothing = throw FsException(FsError.INVALID, prompt, InvalidCheckpoint(prompt))

// Adding a child changes a folder's own size, timestamps and ETag, so after the
// first commit only an identity independent of its contents can confirm it.
// Local storage has a device and inode, SMB a file index and SAF a document ID.
// WebDAV and SFTP address folders by path alone and cannot tell a folder
// replaced at the same path from the one this job created or merged into.
private fun Entry.hasFolderIdentity() = inode != null || location is Location.Document

private const val NAMED_FOLDERS = 5

// Name exactly what Resume will accept. Unnamed folders pause again with their own prompt.
private fun uncertainFolders(names: List<String>): String {
    val shown = names.take(NAMED_FOLDERS)
    if (names.size == 1) return "Folder ${shown[0]} can't be confirmed on this server. Resume uses the folder now at this path."
    val more = names.size - shown.size
    val list = if (more > 0) shown.joinToString(", ") + " and $more more"
        else shown.dropLast(1).joinToString(", ") + " and " + shown.last()
    val scope = if (more > 0) "the ${shown.size} named folders" else "these folders"
    return "Folders $list can't be confirmed on this server. Resume uses $scope as they are now at these paths."
}

/** Destination path of a planned folder relative to the destination root, as the user sees it. */
private fun Item.destinationPath(state: JSONObject): String {
    val name = state.optJSONObject("item$key")?.optString("name")?.ifEmpty { null } ?: source.name
    return parent?.let { it.destinationPath(state) + "/" + name } ?: name
}

/** Plan keys the user confirmed by Resume. Only the queue moves keys from "requested" to "given". */
private fun JSONObject.confirmedFolders(size: Int): Set<String> = decode {
    val given = optJSONArray("given") ?: return@decode emptySet()
    (0 until given.length()).mapTo(LinkedHashSet()) { i ->
        (given.opt(i) as? String ?: damaged()).also { it.planIndex(size) }
    }
}

// A saved folder choice anchors an entire branch. Resolve all such choices
// before any root can mutate storage, including roots earlier in plan order.
// The destination root is the path the user chose and publication into it never
// overwrites. A folder chosen during the job that still anchors work needs a
// positive identity, or the job pauses as recovery uncertain and names those
// folders. The user's Resume confirms exactly the named folders ([confirmed]).
// Only when every such folder is confirmed are they re-bound to their current
// observation for this run. Publication still refuses occupied names, and source
// removal still requires verified publication, so a replaced folder can at worst
// receive new uniquely named entries. Returns the receipts that were re-bound.
private suspend fun List<Item>.validateLiveFolders(
    ctx: JobContext, destination: Entry, fs: FileSystem, move: Boolean, confirmed: Set<String>,
): List<List<String>> {
    destination.checkSavedFolder(fs)
    val outcomes = ctx.state.optJSONObject("outcomes")
    val accepted = ArrayList<Pair<Item, Entry>>()
    val unconfirmed = ArrayList<Item>()
    for (item in this) {
        if (item.source.type != EntryType.DIRECTORY) continue
        val receipt = ctx.state.optJSONObject("item${item.key}") ?: continue
        ctx.checkpoint()
        val folder = receipt.optJSONObject("final") ?: receipt.optJSONObject("replace") ?: continue
        if (folder.optString("type") != EntryType.DIRECTORY.name) continue
        val saved = folder.entry()
        saved.checkSavedFolder(fs)
        val pending = outcomes?.has(item.key) != true ||
            (move && receipt.optString("phase") !in setOf("deleted", "retained"))
        if (!pending || saved.hasFolderIdentity()) continue
        if (item.key in confirmed) accepted.add(item to saved) else unconfirmed.add(item)
    }
    if (unconfirmed.isNotEmpty()) {
        val prompt = uncertainFolders(unconfirmed.map { it.destinationPath(ctx.state) })
        // Keep earlier confirmations so prompts capped at NAMED_FOLDERS still make progress.
        throw FsException(FsError.INVALID, prompt, ConfirmableCheckpoint(prompt,
            requested = unconfirmed.take(NAMED_FOLDERS).map { it.key },
            given = accepted.map { it.first.key }))
    }
    val rebound = ArrayList<List<String>>()
    for ((item, saved) in accepted) {
        val receipt = ctx.state.getJSONObject("item${item.key}")
        val current = fs.stat(saved.location)
        if (current.type != EntryType.DIRECTORY) damaged()
        for (key in listOf("final", "replace")) {
            if (receipt.optJSONObject(key)?.entry()?.location == saved.location) receipt.put(key, current.snapshot())
        }
        rebound.add(listOf("item${item.key}"))
    }
    return rebound
}

private suspend fun List<Item>.checkDocumentDestinations(ctx: JobContext, dest: Location, fs: FileSystem) {
    if (dest !is Location.Document) return
    for (item in this) {
        val receipt = ctx.state.optJSONObject("item${item.key}") ?: continue
        val phase = receipt.optString("phase")
        if (phase in setOf("deleted", "retained")) continue
        ctx.checkpoint()
        val dir = item.parent?.let {
            ctx.state.optJSONObject("item${it.key}")?.optJSONObject("final")?.entry()?.location
        } ?: if (item.parent == null) dest else continue
        // Only live receipts can authorize operations. A consumed stage is historical.
        val keys = when (phase) {
            "copied", "verified", "publishing" -> listOf("stage", "created")
            else -> listOf("final", "replace")
        }
        for (key in keys) {
            val entry = receipt.optJSONObject(key)?.entry() ?: continue
            if (orMissing { fs.stat(entry.location) } != null)
                valid(child(fs, dir, entry.name)?.location == entry.location)
        }
    }
}

private fun String.planIndex(size: Int): Int {
    val index = toIntOrNull() ?: damaged()
    valid(index in 0 until size && index.toString() == this)
    return index
}

private fun JSONObject.validateDelete(items: List<Item>, results: List<ItemResult>) = decode {
    keys().forEach {
        if (it.startsWith(LINK_CHANGED)) validateLinkChanged(it, items)
        else valid(it == "outcomes" || it == "deleting" || it == "isolation")
    }
    val outcomes = if (has("outcomes")) getJSONObject("outcomes") else JSONObject()
    outcomes.keys().forEach { key ->
        key.planIndex(items.size)
        valid(ItemOutcome.entries.any { it.name == outcomes.opt(key) })
    }
    val next = items.lastIndex - outcomes.length()
    valid(outcomes.length() == results.size)
    for ((offset, result) in results.withIndex()) {
        val item = items[items.lastIndex - offset]
        valid(result.name == item.rel && outcomes.opt(item.key) == result.outcome.name)
    }
    if (has("deleting")) {
        valid(next >= 0 && opt("deleting") == next.toString())
        for (i in next + 1..items.lastIndex) {
            if (items[i].parent === items[next]) valid(outcomes.opt(items[i].key) == ItemOutcome.DONE.name)
        }
    }
    if (has("isolation")) {
        valid(has("deleting"))
        val source = items[next].source
        val original = source.location as? Location.Remote ?: damaged()
        valid(source.type == EntryType.DIRECTORY && original.name == source.name && RemotePaths.parent(original.path) != null)
        val intent = getJSONObject("isolation")
        val prefix = webDavDeletePrefix(source.name)
        valid(intent.length() == 3 && intent.opt("original") == original.path && intent.opt("prefix") == prefix &&
            intent.opt("hidden") is String && intent.ownedName("hidden", prefix))
        validateName(intent.getString("hidden"))
    }
}

private fun JSONObject.validateLegacy() = decode {
    if (has("done")) {
        val old = getJSONArray("done")
        for (i in 0 until old.length()) valid(old.opt(i) is String)
    }
    if (has("renamed")) {
        val renamed = getJSONObject("renamed")
        renamed.keys().forEach { validateName(renamed.opt(it) as? String ?: damaged()) }
    }
    for (field in listOf("outcomes", "legacyOutcomes")) if (has(field)) {
        val values = getJSONObject(field)
        values.keys().forEach { key -> valid(Outcome.entries.any { it.name == values.opt(key) }) }
    }
    if (!has("plan")) keys().forEach { valid(it in setOf("done", "renamed", "outcomes")) }
}

private fun JSONObject.validateTransfer(
    items: List<Item>, dest: Location, move: Boolean, results: List<ItemResult>,
): Entry = decode {
    val destination = getJSONObject("destination").checkedEntry()
    valid(destination.location == dest && destination.type == EntryType.DIRECTORY)
    val outcomes = getJSONObject("outcomes")
    outcomes.keys().forEach { it.planIndex(items.size) }
    keys().forEach { key ->
        when {
            key.startsWith("item") -> {
                key.removePrefix("item").planIndex(items.size)
                valid(opt(key) is JSONObject)
            }
            key.startsWith("reported") -> {
                key.removePrefix("reported").planIndex(items.size)
                valid(opt(key) == true)
            }
            key.startsWith(LINK_CHANGED) -> validateLinkChanged(key, items)
            else -> valid(key in setOf("plan", "destination", "outcomes", "done", "renamed", "legacyOutcomes"))
        }
    }
    val legacy = buildSet<String> {
        optJSONArray("done")?.let { for (i in 0 until it.length()) add(it.getString(i)) }
        optJSONObject("legacyOutcomes")?.keys()?.forEach { add(it) }
    }
    // Names are never authorization. An unmatched durable result vetoes replay,
    // including when two plan entries share a relative name. A copied item may
    // have both DONE and a later removal failure, so count each outcome separately.
    if (results.isNotEmpty() || outcomes.length() != 0) {
        val required = HashMap<Pair<String, ItemOutcome>, Int>()
        val decided = HashMap<Pair<String, ItemOutcome>, Int>()
        fun account(item: Item, outcome: ItemOutcome) {
            val key = item.rel to outcome
            decided[key] = (decided[key] ?: 0) + 1
        }
        for (item in items) {
            val outcome = outcomes.opt(item.key) as? String ?: continue
            val terminal = Outcome.valueOf(outcome).result
            account(item, terminal)
            val key = item.rel to terminal
            required[key] = (required[key] ?: 0) + 1
            val phase = optJSONObject("item${item.key}")?.optString("phase")
            if (outcome == "FAILED" && phase in setOf("published", "deleting")) account(item, ItemOutcome.DONE)
            if (phase == "retained") account(item, ItemOutcome.DONE) // pre-retention DONE on upgrade
        }
        for (result in results) {
            val key = result.name to result.outcome
            val remaining = decided[key] ?: 0
            if (remaining == 0 && result.name in legacy) continue
            valid(remaining > 0)
            decided[key] = remaining - 1
            required[key]?.let { required[key] = it - 1 }
        }
        valid(required.values.none { it > 0 })
    }
    for (item in items) {
        val result = outcomes.opt(item.key)
        val receipt = optJSONObject("item${item.key}")
        if (receipt == null) {
            valid(result != "DONE")
            continue
        }
        val parent = item.parent?.let { optJSONObject("item${it.key}")?.optJSONObject("final")?.entry()?.location }
        if (item.parent != null && parent == null) valid(item.parent.rel in legacy)
        if (item.rel in legacy) valid(result != "DONE")
        receipt.validateReceipt(item, if (item.parent == null) dest else parent, result, move)
    }
    destination
}

private val SHA256 = Regex("[a-f0-9]{64}")

private fun JSONObject.ownedName(key: String, prefix: String): Boolean {
    val value = getString(key)
    return value.startsWith(prefix) && value == prefix + UUID.fromString(value.removePrefix(prefix)) &&
        value != opt("name")
}

private fun JSONObject.validateReceipt(item: Item, dir: Location?, outcome: Any?, move: Boolean) {
    keys().forEach {
        valid(it in setOf("name", "replace", "phase", "stageName", "backup", "stage", "hash", "created", "final", "distinct", "nameUnsure", "copies"))
    }
    for (key in listOf("phase", "name", "stageName", "backup", "hash")) if (has(key)) valid(opt(key) is String)
    for (key in listOf("name", "stageName", "backup")) if (has(key)) validateName(getString(key))
    val phase = optString("phase")
    val name = optString("name")
    val type = item.source.type
    val folder = type == EntryType.DIRECTORY
    val native = phase == "moving" || (phase == "deleted" && !has("final"))
    // A finished file's receipt keeps only what a later step reads, see [TransferRun.trimReceipt].
    // Earlier versions kept every field, and one with only some of them left is damaged. After
    // DONE only a failed source removal changes the outcome.
    val trimmed = !folder && !native && phase in setOf("published", "deleting", "deleted", "retained") &&
        (outcome == "DONE" || (move && outcome == "FAILED")) &&
        listOf("stage", "stageName", "backup", "created").none { has(it) }
    if (has("phase")) valid(phase.isNotEmpty() && name.isNotEmpty())
    else valid(!has("stage") && !has("stageName") && !has("backup") && !has("hash") && !has("final"))
    for (key in listOf("replace", "stage", "created", "final")) if (has(key)) {
        val e = getJSONObject(key).checkedEntry()
        valid(e.name == if (key == "stage") getString("stageName") else name)
        valid(dir == null || below(dir, e))
        if (key != "replace") valid(type == e.type)
    }
    if (has("created")) {
        valid(!folder && has("stage") && phase in setOf("publishing", "published", "deleting", "deleted", "retained"))
        if (has("final")) valid(getJSONObject("created").entry().samePublication(getJSONObject("final").entry()))
    } else if (dir is Location.Local && !folder && has("final") && !trimmed) {
        valid(getJSONObject("stage").entry().sameLocalIdentity(getJSONObject("final").entry()))
    }
    if (has("backup")) valid(has("replace") && ownedName("backup", ".fx-backup-"))
    // Written for a while by earlier versions, and no longer used.
    if (has("distinct")) valid(opt("distinct") == true && has("replace") && has("created"))
    if (has("copies")) valid(opt("copies") == true && type == EntryType.FILE && !has("replace") && dir !is Location.Remote)
    if (has("nameUnsure")) valid(opt("nameUnsure") == true && phase == "retained" && !has("replace"))
    if (has("stageName")) {
        valid(!folder && ownedName("stageName", ".fx-stage-"))
        valid(has("replace") == has("backup"))
    }
    if (has("hash")) valid(type == EntryType.FILE && (has("stage") || trimmed) && SHA256.matches(getString("hash")))
    when (phase) {
        "" -> valid(outcome != null && outcome != "DONE")
        "moving" -> valid(move)
        "creating" -> valid(folder && !has("replace"))
        "writing" -> valid(has("stageName") && !has("stage"))
        "copied", "verified", "publishing" -> valid(has("stage"))
        "restoring" -> valid(has("stage") && has("backup") && !has("created"))
        // Only a move or a document destination is looked at again after a file is done.
        "published" -> valid(has("final") || (trimmed && !move && dir !is Location.Document))
        "retained" -> valid(move && has("final") && outcome == "DONE" &&
            (folder || (item.source.location !is Location.Local && (has("replace") || has("nameUnsure")))))
        "deleting", "deleted" -> valid(move && (native || has("final")))
        else -> damaged()
    }
    if (native) valid(item.parent == null && item.source.location is Location.Local && dir is Location.Local &&
        !has("replace") && !has("stageName"))
    if (has("final")) valid(phase in setOf("published", "deleting", "deleted", "retained"))
    if (has("stage") || (has("final") && !folder)) {
        valid(type in setOf(EntryType.FILE, EntryType.SYMLINK))
        if (!trimmed) valid(has("stage") && has("stageName"))
        // Source removal compares both sides with this hash.
        if (type == EntryType.FILE && (move || !trimmed)) valid(has("hash"))
    }
    if (outcome == "DONE") valid(phase in setOf("published", "deleting", "deleted", "retained"))
    if (phase == "deleted") valid(outcome == "DONE")
    if (phase == "deleting") valid(outcome == "DONE" || outcome == "FAILED")
    if (outcome == "SKIPPED") valid(phase.isEmpty())
}

/**
 * Whether an ended transfer left every place as it was, judged by what it saved before each step.
 * Anything doubtful counts as a change. A stage that may remain is always named in a result.
 */
internal fun changedNothing(job: JobSnapshot, state: JSONObject): Boolean {
    if (job.results.any { it.outcome == ItemOutcome.DONE }) return false
    val outcomes = state.optJSONObject("outcomes")
    return state.keys().asSequence().filter { it.startsWith("item") }.all { key ->
        val receipt = state.optJSONObject(key) ?: return false
        when (receipt.optString("phase")) {
            "" -> true
            // Removed with the stage, or named, before the item got its result or the worker cancelled.
            "writing", "copied", "verified" -> {
                val stage = receipt.optString("stageName")
                (outcomes?.has(key.removePrefix("item")) == true || job.status == JobStatus.CANCELLED) &&
                    stage.isNotEmpty() && job.results.none { it.message?.contains(stage) == true }
            }
            else -> false
        }
    }
}

private class TransferRun(
    private val spec: JSONObject,
    private val job: JobContext,
    private val destination: Entry,
    private val fs: FileSystem,
    private val plan: List<Item>,
    private val sync: (Entry, Location) -> Unit,
    private val replay: Boolean,
    /** Items whose SAF source was plainly deleted outside the app. Each fails alone. */
    private val missing: Set<Item>,
    /** What the user must know about storage, until the next result tells it. */
    private val notes: MutableList<String>,
) {
    /** Not before the sources were last observed for the plan. */
    private val started = job.nanoTime()
    private val move = spec.getBoolean("move")
    private val verify = move || spec.optBoolean("verify")
    private val state = job.state
    private val outcomes = state.optJSONObject("outcomes") ?: JSONObject().also { state.put("outcomes", it) }
    private val links = HardLinks(plan, state).also { links ->
        plan.forEach { if (state.optJSONObject("item${it.key}")?.optString("phase") == "deleted") links.gone(it) }
    }
    private val directories = HashMap<Item, Entry>()
    private val skipped = HashSet<Item>()
    private val issues = HashSet<Item>()
    /** Source folders that still hold a kept item, so they are kept too. */
    private val holdsKept = HashSet<Item>()
    private val legacy = buildSet<String> {
        state.optJSONArray("done")?.let { for (i in 0 until it.length()) add(it.getString(i)) }
        state.optJSONObject("legacyOutcomes")?.keys()?.forEach { add(it) }
    }
    private val legacyIssues = if (legacy.isEmpty()) emptySet() else job.previousResults
        .filter { it.outcome != ItemOutcome.DONE }.mapTo(HashSet()) { it.name }

    /** A new job has asked for its archive passwords before it made the plan. */
    private var unlocked = !replay

    /**
     * Asks once for the passwords that the rest of the job needs. An item whose publication was
     * interrupted comes first in the plan and may have to be put back, so it never waits for this.
     */
    private suspend fun unlock(item: Item) {
        if (unlocked || state.optJSONObject("item${item.key}")?.optString("phase") in setOf("publishing", "restoring", "published")) return
        unlocked = true
        ArchiveAccess.unlock(job, plan.filter {
            it.source.type != EntryType.DIRECTORY && !outcomes.has(it.key) && it !in missing && it.rel !in legacy
        }.map { it.source.location })
    }

    private var itemOnly = false
    private fun Item.bytes() = if (source.type == EntryType.FILE) source.size ?: 0L else 0L
    private val total = plan.sumOf { it.bytes() }
    // Finished items by key. After a restart these are the ones with an outcome, and the folders that were made.
    private val finished = plan.filter { item ->
        outcomes.has(item.key) || item.rel in legacy || (item.source.type == EntryType.DIRECTORY &&
            state.optJSONObject("item${item.key}")?.optString("phase") in setOf("published", "deleting", "deleted", "retained"))
    }.mapTo(HashSet()) { it.key }
    /** Whether the copy is in place. A move can fail after that, when it removes the source. */
    private fun Item.hasCopy() = when (outcomes.optString(key)) {
        Outcome.DONE.name -> true
        Outcome.FAILED.name -> state.optJSONObject("item$key")?.optString("phase") in setOf("published", "deleting")
        else -> false
    }
    private var bytes = plan.sumOf { if (it.hasCopy()) it.bytes() else 0L }
    // What is copied of the item in progress. It is not in [bytes] before the item is finished.
    private var itemBytes = 0L
    private val count get() = finished.size
    private fun progress(item: Item? = null, label: String? = item?.rel) =
        job.progress(bytes + itemBytes, if (itemOnly) null else total, count, plan.size, label)

    // Every item is counted here once, before its result is saved.
    private fun count(item: Item) {
        if (!finished.add(item.key)) return
        itemBytes = 0
        if (item.hasCopy()) bytes += item.bytes()
        progress(item)
    }

    /** Names an earlier attempt may have left, so the user can reconcile them. */
    private fun Item.goneMessage(without: String? = null): String {
        val names = recordedNames().filter { it != without }
        return if (names.isEmpty()) SOURCE_GONE else "$SOURCE_GONE. Check ${names.joinToString()}"
    }

    /** The destination names this item's receipt records as possibly present. */
    private fun Item.recordedNames(): List<String> {
        val receipt = state.optJSONObject("item$key") ?: return emptyList()
        val phase = receipt.optString("phase")
        // A stage exists only until publication consumes it.
        val staged = phase in setOf("writing", "copied", "verified", "publishing", "restoring")
        return listOfNotNull(
            (receipt.opt("name") as? String)?.takeIf { phase in setOf("creating", "publishing", "restoring", "published") },
            (receipt.opt("stageName") as? String)?.takeIf { staged },
            (receipt.opt("backup") as? String)?.takeIf { staged },
        )
    }

    /**
     * [message] with the files that an interrupted item may have left and that it doesn't name yet.
     * The lookup that failed can be the only thing that could tell them.
     */
    private fun Item.withLeftFiles(message: String?, error: FsError? = null): String? {
        val receipt = state.optJSONObject("item$key") ?: return message
        val phase = receipt.optString("phase")
        val reason = message?.trimEnd('.')?.ifEmpty { null } ?: "Recovery failed"
        if (phase == "moving") {
            // The move may have finished just before the app ended. Then the original is only at the new place.
            val name = receipt.getString("name")
            return if (message?.startsWith("Interrupted move") == true || unobservedStage(this, name) == null) message
            else "$reason. The move is uncertain. Look for $name in both places before you delete anything."
        }
        val publishing = phase == "publishing" || phase == "restoring"
        val names = listOfNotNull(
            "name".takeIf { publishing || phase == "creating" },
            // [record] itself names an unfinished file on a server.
            "stageName".takeIf { publishing || phase in setOf("copied", "verified") || (phase == "writing" && destination.location !is Location.Remote) },
            "backup".takeIf { publishing },
        ).mapNotNull { receipt.opt(it) as? String }
        val kept = if ("kept" in reason) "" else " Source kept."
        val unnamed = names.filter { message?.contains(it) != true }
        if (destination.location is Location.Remote) {
            // A request can still take effect after a lookup found nothing (ADR-0013), so don't look.
            // A refusal that names some of the files was written after they were looked up. But the
            // backup can be the only original, so it is never left out.
            val left = if (error == FsError.INVALID && unnamed.size < names.size)
                unnamed.filter { publishing && it == receipt.opt("backup") } else unnamed
            if (left.isEmpty()) return message
            val backup = receipt.optString("backup")
            val stage = receipt.optString("stageName")
            if (backup in left && stage in left) return "$reason. ${Leftovers.aside(receipt.getString("name"), backup, stage)}$kept"
            return "$reason. These files may be left on the server: ${left.joinToString()}.$kept"
        }
        val left = unnamed.filter { unobservedStage(this, it) != null }
        return if (left.isEmpty()) message else "$reason. Check ${left.joinToString()}.$kept"
    }

    /** The item that was interrupted earlier, until [publish] looks after its files again. */
    private var interrupted: Item? = null
    private fun Item.failure(message: String?, error: FsError? = null) = if (interrupted === this) withLeftFiles(message, error) else message

    /**
     * Destination-only recovery for an item whose source was deleted outside the app.
     * An interrupted replacement restores the user's original from its backup, as
     * [transfer] would. A folder this job created or merged into is registered so its
     * descendants can reconcile their own names, then reported as possibly incomplete.
     */
    private suspend fun recoverMissing(item: Item) {
        // restoreBackup's own INVALID messages already name the original, backup and stage.
        var restoring = false
        try {
            recoverMissing(item) { restoring = true }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is FsException && e.cause is InvalidCheckpoint) throw e
            val message = (if (e is FsException) e.userMessage else e.message)?.takeIf { it.isNotEmpty() }
            if (restoring && e is FsException && e.error == FsError.INVALID && message != null)
                return item.record(Outcome.FAILED, message)
            val reason = message?.trimEnd('.')
            val names = item.recordedNames()
            item.record(Outcome.FAILED, listOfNotNull(reason ?: "Recovery failed", SOURCE_GONE,
                names.takeIf { it.isNotEmpty() }?.let { "Check ${it.joinToString()}" }).joinToString(". "))
        }
    }

    private suspend fun recoverMissing(item: Item, beforeRestore: () -> Unit) {
        val receipt = state.optJSONObject("item${item.key}")
        val phase = receipt?.optString("phase").orEmpty()
        val parentKnown = item.parent == null || item.parent in directories
        if (receipt == null || phase.isEmpty() || !parentKnown) return item.record(Outcome.FAILED, item.goneMessage())
        val name = receipt.getString("name")
        val dir = targetParent(item).location
        when (phase) {
            "publishing", "restoring" -> {
                val replace = receipt.optJSONObject("replace")?.entry()
                // The stage may hold the only copy of the deleted source, so it is kept and named.
                val stage = receipt.optString("stageName").takeIf { it.isNotEmpty() }
                val source = listOfNotNull(SOURCE_GONE, stage?.let { "Check $it" }).joinToString(". ")
                val (backup, final, new) = if (replace != null && dir is Location.Remote)
                    putBack(item, replace, beforeRestore = beforeRestore) { source } else look(item)
                if (replace != null && backup != null && final == null) {
                    beforeRestore()
                    restoreBackup(item, replace, backup, source, stage)
                }
                if (replace != null && backup == null && final != null) return item.record(Outcome.FAILED,
                    if (phase == "restoring") movedBackMessage(name, source) else item.goneMessage(without = receipt.getString("backup")))
                if (replace != null && backup != null) return item.record(Outcome.FAILED,
                    "$SOURCE_GONE. Check $name. ${aside(name, backup.name, new?.name, final)}")
            }
            "published" -> {
                if (item.source.type != EntryType.DIRECTORY) return item.record(Outcome.FAILED, "Copied. $SOURCE_GONE")
                val final = receipt.getJSONObject("final").entry()
                final.checkDestinationFolder()
                registerFolder(item, dir, final)
                return item.record(Outcome.FAILED, "$SOURCE_GONE. $name may be incomplete")
            }
        }
        item.record(Outcome.FAILED, item.goneMessage())
    }

    /** An earlier run reported this folder and then paused. Its descendants may still have originals to put back. */
    private fun registerMissingFolder(item: Item) {
        val receipt = state.optJSONObject("item${item.key}") ?: return
        if (item.source.type != EntryType.DIRECTORY || receipt.optString("phase") != "published") return
        if (item.parent != null && item.parent !in directories) return
        val dir = targetParent(item).location
        val final = receipt.getJSONObject("final").entry()
        final.checkDestinationFolder()
        registerFolder(item, dir, final)
    }

    private fun Item.record(outcome: Outcome, message: String? = null, linkChanged: List<String>? = null) {
        val saved = state.optJSONObject("item$key")
        val note = if (outcome == Outcome.FAILED && destination.location is Location.Remote &&
            saved?.optString("phase") == "writing") {
            // The reason can name another file that remains.
            listOfNotNull("Remote write unresolved. Check ${saved.getString("stageName")}. Source kept.",
                message?.ifEmpty { null }).joinToString(" ")
        } else {
            // A hidden backup may be the only copy of the original. Say where it is.
            val backup = saved?.optString("backup").orEmpty()
            val dir = if (parent == null) destination else directories[parent]
            val place = if (backup.isEmpty() || message?.contains(backup) != true) "" else Leftovers.place(dir?.location, dir?.name)
            if (place.isEmpty()) message else "${message?.trimEnd('.')}. Look$place."
        }?.let {
            val waiting = saved != null && saved.has("replace") && saved.optString("phase") in setOf("writing", "copied", "verified")
            val stage = saved?.optString("stageName").orEmpty()
            if (!waiting || stage.isEmpty() || stage !in it) it
            else "${it.trimEnd('.')}. ${Leftovers.unpublished(saved!!.getString("name"))}"
        }.let {
            val left = if (outcome == Outcome.DONE) 0 else leftOutWithIt()
            if (left == 0) it else listOfNotNull(it?.trimEnd('.')?.ifEmpty { null },
                if (left == 1) "1 item in it was left out too." else "$left items in it were left out too.").joinToString(". ")
        }
        outcomes.put(key, outcome.name)
        count(this)
        val told = if (notes.isEmpty()) note
            else (listOfNotNull(note?.trimEnd('.')?.ifEmpty { null }) + notes).joinToString(". ")
        notes.clear()
        job.commit(ItemResult(rel, outcome.result, told),
            *listOfNotNull(listOf("outcomes", key), listOf("item$key"), linkChanged).toTypedArray())
    }

    /**
     * How many items this folder keeps from being copied. They get no results of their own, because each
     * result is a write to the journal. An uncertain native move may have moved them.
     */
    private fun Item.leftOutWithIt(): Int {
        if (source.type != EntryType.DIRECTORY || this in directories || this in missing ||
            parent in skipped || state.optJSONObject("item$key")?.optString("phase") == "moving") return 0
        val inside = hashSetOf(this)
        // The plan lists a folder's contents right after it.
        for (i in index + 1 until plan.size) if (plan[i].parent in inside) inside.add(plan[i]) else break
        // A copy from before an app update has its result already.
        return inside.count { it !== this && it.rel !in legacy }
    }

    private fun Item.receipt(): JSONObject = state.optJSONObject("item$key")
        ?: JSONObject().also { state.put("item$key", it) }

    private fun Item.phase(value: String, linkChanged: List<String>? = null) {
        receipt().put("phase", value)
        if (value == "published" && source.type == EntryType.DIRECTORY) count(this)
        job.saveState(*listOfNotNull(listOf("item$key"), linkChanged).toTypedArray())
    }

    private fun Entry.checkDestinationFolder() {
        if (replay && type == EntryType.DIRECTORY) checkSavedFolder(fs)
        else recheck(childrenChanged = true)
    }

    private fun targetParent(item: Item): Entry {
        val parent = item.parent
        val entry = if (parent == null) destination else {
            targetParent(parent)
            directories[parent] ?: invalid("Destination folder is unavailable")
        }
        entry.checkDestinationFolder()
        return entry
    }

    suspend fun run() {
        for (item in plan) {
            job.checkpoint()
            itemBytes = 0
            progress(item)
            try {
                // Every missing item, including each descendant of a missing folder, gets a result.
                if (item in missing && item.rel !in legacy) {
                    if (!outcomes.has(item.key)) recoverMissing(item)
                    else registerMissingFolder(item)
                } else if (item.parent in skipped) {
                    skipped.add(item)
                    // Its folder failed after a restart, so nothing else would name what the item left.
                    if (!outcomes.has(item.key)) item.withLeftFiles(null)?.let { item.record(Outcome.FAILED, it) }
                }
                else if (item.rel in legacy) restoreLegacy(item)
                else if (!outcomes.has(item.key)) {
                    interrupted = item.takeIf { state.optJSONObject("item${item.key}")?.has("phase") == true }
                    unlock(item)
                    transfer(item)
                }
            } catch (e: FsException) {
                if (e.cause is InvalidCheckpoint) throw e
                item.record(Outcome.FAILED, item.failure(e.userMessage, e.error))
            } catch (e: IOException) {
                item.record(Outcome.FAILED, item.failure(e.message))
            }
            if (item.source.type == EntryType.DIRECTORY && item !in directories) {
                if (state.optJSONObject("item${item.key}")?.optString("phase") == "deleted") itemOnly = true
                skipped.add(item)
            }
            count(item)
        }
        progress()
        // Children first, including metadata. Never chmod a folder merged with an existing one.
        for (item in plan.asReversed()) {
            job.checkpoint()
            val published = move && item.source.type == EntryType.DIRECTORY && item.rel !in legacy &&
                state.optJSONObject("item${item.key}")?.optString("phase") == "published"
            var unconfirmed: String? = null
            val capabilities = if (published && item !in holdsKept) item.fs.capabilities(item.source.location) else null
            val removable = capabilities?.emptyOnlyDelete == true
            val ambiguous = removable && item !in issues && try {
                item.mayBeItsOwnDestination()
            } catch (e: FsException) {
                if (e.waitsForUser()) throw e
                unconfirmed = e.userMessage
                false
            }
            val retain = published && (ambiguous || !removable)
            // A disconnected server reports no capabilities and gives the reason in its note. Without that,
            // the folder might have been removed, unless something in it stays.
            val lost = capabilities?.takeIf {
                !removable && !it.write && item !in issues && item.source.location is Location.Remote
            }?.note
            val why = when {
                item in holdsKept -> "It contains an item that was kept."
                item in issues -> "Not every item in it was moved."
                ambiguous -> "It and the destination folder are both empty and may be the same folder."
                else -> "This storage cannot guarantee that only an empty folder will be deleted."
            }
            if (item in directories && item.rel !in legacy && !outcomes.has(item.key)) {
                try {
                    targetParent(item)
                    val dir = directories.getValue(item)
                    dir.checkDestinationFolder()
                    val note = when {
                        ambiguous -> null
                        item.receipt().has("replace") -> "Merged into existing folder. Its metadata was kept."
                        item in issues -> "Folder metadata left unchanged because some children were not copied"
                        else -> metadata(item, dir)
                    }
                    if (lost != null) item.record(Outcome.FAILED, keptFolder(lost, note))
                    else if (retain) item.retainFolder(why, note) else item.record(Outcome.DONE, note)
                } catch (e: FsException) {
                    if (e.cause is InvalidCheckpoint) throw e
                    item.record(Outcome.FAILED, e.userMessage)
                }
            }
            if (outcomes.optString(item.key) == Outcome.DONE.name) {
                if (retain && item.receipt().optString("phase") != "retained") {
                    if (lost != null) {
                        issues.add(item)
                        item.record(Outcome.FAILED, keptFolder(lost, null))
                    } else item.retainFolder(why, null)
                }
                // Only a receipt from an earlier version is still "published" here.
                if (item.keepsReplacedSource() && item.receipt().optString("phase") == "published") {
                    item.receipt().put("phase", "retained")
                    item.record(Outcome.DONE, "$SOURCE_KEPT.")
                }
                if (move && item !in issues && item.receipt().optString("phase") != "retained") removeSource(item, unconfirmed)
            } else issues.add(item)
            if (state.optJSONObject("item${item.key}")?.optString("phase") == "retained")
                item.parent?.let { holdsKept.add(it) }
            if (item in issues) item.parent?.let { issues.add(it) }
        }
        if (move) for (item in directories.keys) {
            if (item.rel in legacy && !state.has("reported${item.key}")) {
                val key = "reported${item.key}"
                state.put(key, true)
                job.commit(ItemResult(item.rel, ItemOutcome.DONE,
                    "Source folder kept: FileXplorer could not verify the copy made before an app update."), listOf(key))
            }
        }
    }

    /**
     * A source folder merged into an existing folder may be that same folder under another
     * name. Its files are protected when they are replaced. Empty-only removal protects a
     * folder with contents. If the source is empty but the destination is not, they differ.
     * Only when both are empty can removal destroy the destination itself.
     */
    private fun Item.mayBeItsOwnDestination(): Boolean {
        val receipt = receipt()
        if (!receipt.has("replace")) return false
        val final = receipt.getJSONObject("final").entry()
        if (source.provenDistinct(final)) return false
        return source.contents().isEmpty() && final.contents().isEmpty()
    }

    private fun keptFolder(why: String, note: String?) =
        listOfNotNull("Source folder kept. ${why.trimEnd('.')}.", note).joinToString(" ")

    private fun Item.retainFolder(why: String, note: String?) {
        receipt().put("phase", "retained")
        record(Outcome.DONE, keptFolder(why, note))
    }

    /**
     * After a Replace, only local storage can show that the source is a different file from the
     * copy. A server or document provider may answer from a cache or under another address.
     */
    private fun Item.keepsReplacedSource() = move && source.type != EntryType.DIRECTORY &&
        source.location !is Location.Local && receipt().has("replace")

    /** An unfinished source as last seen, and whether its identity already rules it out. */
    private class Pending(val item: Item, val seen: Entry, val distinct: Boolean)

    /** Identities that stay the same when a file is edited or renamed. */
    private fun Entry.identities(): List<Any> = listOfNotNull(
        if (device != null && inode != null) device to inode else null,
        (location as? Location.Document)?.let { "document" to it.documentId },
    )

    /** The files of the plan by folded name and by each identity. */
    private val sourcesByClue by lazy {
        val index = HashMap<Any, MutableList<Item>>()
        for (item in plan) if (item.source.type != EntryType.DIRECTORY)
            for (clue in item.source.identities() + ArchivePaths.folded(item.source.name))
                index.getOrPut(clue) { ArrayList() }.add(item)
        index
    }

    private fun unfinished(clue: Any, item: Item) = sourcesByClue[clue].orEmpty().asSequence().filter {
        it !== item && it !in missing && outcomes.optString(it.key) != Outcome.DONE.name
    }

    private val folderNames = HashMap<Item, String>()

    /** Null for the top of a connection or document tree, whose name need not be the folder's own. */
    private fun Item.folderName(): String? = folderNames.getOrPut(this) {
        if (parent == null && fs.parent(source.location) == null) "" else ArchivePaths.folded(source.name)
    }.ifEmpty { null }

    /**
     * Pairs of a source folder and a destination folder that are not the same folder. Two files
     * with one name showed it: they were separate files, and a folder holds a name only once.
     * So no other file of the source folder can be in the destination folder either, and the
     * result holds for the whole job. It is as current as the server's answer was, like every
     * lookup. Files whose names differ, even only in case, show nothing about their folders.
     */
    private val separateFolders = HashSet<Pair<Location, Location>>()

    private fun Item.folder(): Location? = parent?.source?.location
        ?: source.location.takeIf { it !is Location.Document }?.let { fs.parent(it) }

    private fun rememberSeparate(other: Item, replace: Entry, folder: Location) {
        if (other.source.name == replace.name) other.folder()?.let { separateFolders.add(it to folder) }
    }

    /**
     * Whether [other] can't be a file in [folder], the destination folder of [item]. This keeps a
     * job with thousands of files named index.html from looking up every one for each Replace.
     */
    private fun inAnotherFolder(other: Item, item: Item, folder: Entry): Boolean {
        if (other.folder()?.let { it to folder.location in separateFolders } == true) return true
        // Both trees hold real folders, not links. If two of them are one folder, they have the
        // same name and so do their parents. ADR-0013 lists where a server breaks this rule.
        var from = other.parent
        var to = item.parent
        while (from != null && to != null) {
            val name = from.folderName() ?: break
            if (name != ArchivePaths.folded(directories.getValue(to).name)) return true
            from = from.parent
            to = to.parent
        }
        // Another app may have replaced the source folder since the plan, so look at it now.
        val source = other.parent?.source?.location as? Location.Local ?: return false
        val now = orMissing { other.fs.stat(source) } ?: return false
        return now.type == EntryType.DIRECTORY && now.inode != null && folder.inode != null &&
            now.device != null && now.device == folder.device && now.inode != folder.inode
    }

    /** Without a local identity, equal type, size and time are reason enough to suspect one file. */
    private fun lookalike(source: Entry, replace: Entry): Boolean {
        fun same(a: Long?, b: Long?) = a == null || b == null || a == b
        return source.location !is Location.Local && source.type == replace.type && same(source.size, replace.size) &&
            same(source.modified?.div(1000), replace.modified?.div(1000))
    }

    /**
     * Storage can report times in steps of up to two seconds, so a file edited again within one step
     * looks unchanged. Waits until every further edit of [seen] shows in its time. That is
     * [TIME_STEP_MS] after [observed], or sooner for a file on this device that was last changed
     * before. The clock of a server can differ from ours, so there its time says nothing.
     */
    private suspend fun waitForNewTime(seen: Entry, observed: Long = started) {
        var left = TIME_STEP_MS - (job.nanoTime() - observed) / 1_000_000
        val location = seen.location
        val latest = listOfNotNull(seen.modified, seen.changed).maxOrNull()
        if (latest != null && (location is Location.Local || location is Location.Document && location.isExternalStorage()))
            left = minOf(left, latest + TIME_STEP_MS - job.currentTimeMillis())
        if (left <= 0) return
        job.checkpoint()
        job.waitFor(left)
        job.checkpoint()
    }

    private fun notMovedYet(other: Item): Nothing = invalid("The file to replace may be ${other.rel}, which this job " +
        "has not ${if (move) "moved" else "copied"} yet. Both files were kept.")

    /**
     * The file being replaced may be another source of this job, when the destination lies inside
     * the source. Refuses if one is or may be that file, unless the new copy has the same contents,
     * so nothing can be lost. Returns the other candidates, to look up while the original is away.
     */
    private suspend fun unfinishedSources(item: Item, stage: Entry, replace: Entry): List<Pending> {
        val folder = item.parent?.let(directories::getValue) ?: destination
        val pending = ArrayList<Pending>()
        var found = replace.identities().firstNotNullOfOrNull { identity ->
            unfinished(identity, item).firstOrNull { aliases(it.source, replace) }
        }
        if (found == null) for (other in unfinished(ArchivePaths.folded(replace.name), item)) {
            if (lookalike(other.source, replace)) {
                found = other
                break
            }
            if (inAnotherFolder(other, item, folder)) continue
            job.checkpoint()
            // The file may have been edited or put back under its name since the plan was made.
            val now = orMissing { other.fs.stat(other.source.location) } ?: continue
            if (aliases(now, replace) || lookalike(now, replace)) {
                found = other
                break
            }
            pending.add(Pending(other, now, now.inode != null && replace.inode != null &&
                now.device != null && now.device == replace.device))
        }
        if (found == null) return pending
        if (!sameContents(item, stage, replace, found)) notMovedYet(found)
        return emptyList()
    }

    /** Whether [replace], which may be [other], already holds what [stage] does. False if that can't be read. */
    private suspend fun sameContents(item: Item, stage: Entry, replace: Entry, other: Item): Boolean {
        if (stage.type != replace.type) return false
        if (stage.type == EntryType.SYMLINK) return stage.linkTarget != null && stage.linkTarget == replace.linkTarget
        if (stage.size != null && replace.size != null && stage.size != replace.size) return false
        // Edited since the plan was made, it was seen only now.
        waitForNewTime(replace, if (replace.modified == other.source.modified) started else job.nanoTime())
        return try {
            val actual = sha256(item) { fs.openInput(replace.location) }
            replace.recheck()
            actual == item.receipt().getString("hash")
        } catch (e: FsException) {
            (e.cause as? CancellationException)?.let { throw it }
            if (e.waitsForUser()) throw e
            false
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    private fun restoreLegacy(item: Item) {
        if (outcomes.has(item.key) || item.rel in legacyIssues) return
        if (item.source.type != EntryType.DIRECTORY) {
            if (move) item.record(Outcome.SKIPPED, "Source kept: FileXplorer could not verify the copy made before an app update.")
            return
        }
        val old = state.optJSONObject("legacyOutcomes")?.optString(item.rel)
        if (!old.isNullOrEmpty() && old != Outcome.DONE.name) {
            if (move) item.record(Outcome.SKIPPED, "Source folder kept. Its previous destination could not be confirmed.")
            return
        }
        val name = state.optJSONObject("renamed")?.optString(item.rel)?.takeIf { it.isNotEmpty() } ?: item.source.name
        val folder = child(fs, targetParent(item).location, name)
        if (folder?.type != EntryType.DIRECTORY) {
            item.record(Outcome.FAILED, "Recovery could not confirm this folder. Sources kept.")
        } else directories[item] = folder
    }

    private suspend fun available(dir: Location, name: String): String {
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        for (i in 1..9999) {
            job.checkpoint()
            val candidate = "${name.take(dot)} ($i)${name.drop(dot)}"
            if (child(fs, dir, candidate) == null) return candidate
        }
        invalid("No free name for $name")
    }

    private fun checkAlias(src: Location, dir: Location, name: String) {
        if (src is Location.Remote && dir is Location.Remote &&
            remoteAliases(src, dir.copy(path = RemotePaths.join(dir.path, name))) { Remote.store.get(it) })
            invalid(ALIAS)
    }

    /**
     * Whether the source can be copied. The job hasn't read it yet, so if only its change time differs,
     * it is copied as it is now, and this time is expected from then on.
     */
    private fun copyable(item: Item): Boolean {
        val now = item.fs.stat(item.source.location)
        if (item.expected.onlyTimeDiffers(now)) item.changed = now.changed
        return item.matches(now)
    }

    /** Whether the source still has the contents that the job copied. Reads it again if only its change time differs. */
    private suspend fun sameAsCopied(item: Item): Boolean {
        repeat(MAX_READS) {
            val now = item.fs.stat(item.source.location)
            if (item.matches(now)) return true
            if (!item.expected.onlyTimeDiffers(now)) return false
            if (sourceHash(item) != item.receipt().getString("hash")) return false
            item.changed = now.changed
        }
        return item.matches(item.fs.stat(item.source.location))
    }

    private suspend fun sourceHash(item: Item) = sha256(item) { item.openSource() }

    /** Why the last read of a source on a server failed. It tells a cancelled download from a failed destination. */
    private var failedRead: Exception? = null

    private fun Item.openSource(): InputStream {
        failedRead = null
        val from = source.location
        val files = this@openSource.fs
        if (from !is Location.Remote) return files.openInput(from)
        fun <T> noting(read: () -> T): T = try { read() } catch (e: Exception) { failedRead = e; throw e }
        val input = noting { files.openInput(from) }
        return object : FilterInputStream(input) {
            override fun read() = noting { input.read() }
            override fun read(b: ByteArray, off: Int, len: Int) = noting { input.read(b, off, len) }
        }
    }

    private suspend fun transfer(item: Item) {
        val src = item.source
        val receipt = item.receipt()
        if (destination.location is Location.Remote && receipt.optString("phase") == "writing")
            return item.record(Outcome.FAILED)
        val dir = targetParent(item).location
        if (!receipt.has("name")) {
            item.checkParents()
            if (!copyable(item))
                return item.record(Outcome.CHANGED, "Source changed before copying. Source kept.")
            var name = src.name
            val newName = item.parent == null && spec.newNames()
            if (!newName) checkAlias(src.location, dir, name)
            val existing = child(fs, dir, name)
            if (existing != null && newName && aliases(src, existing)) name = available(dir, name)
            else if (existing != null) {
                if (aliases(src, existing)) invalid(ALIAS)
                val decision = job.resolveConflict(existing, name, src)
                job.checkpoint()
                when (decision.choice) {
                    ConflictChoice.SKIP -> return item.record(Outcome.SKIPPED, "Already exists at destination")
                    ConflictChoice.KEEP_BOTH -> name = available(dir, name)
                    ConflictChoice.REPLACE -> receipt.put("replace", existing.snapshot())
                    ConflictChoice.CANCEL -> throw CancellationException("Cancelled at conflict")
                }
            }
            receipt.put("name", name)
        }
        val name = receipt.getString("name")
        val replace = receipt.optJSONObject("replace")?.entry()
        val phase = receipt.optString("phase")
        checkAlias(src.location, dir, name)
        if (replace != null && (aliases(src, replace) || indistinguishable(src, replace))) invalid(ALIAS)
        if (phase == "moving") {
            val moved = child(fs, dir, name)
            if (moved != null) {
                if (!aliases(src, moved) || orMissing { item.fs.stat(src.location) } != null)
                    invalid("Interrupted move. Check $name and the original.")
                receipt.put("phase", "deleted")
                links.gone(item)
                return item.record(Outcome.DONE, "Moved")
            }
        }
        if (phase == "restoring") {
            // The app stopped while it put the original back. The backup name is unique and a restore
            // never overwrites, so sending it again is harmless even if the first one still arrives.
            val (backup, final, stage) = if (replace != null && dir is Location.Remote) putBack(item, replace) else look(item)
            if (replace != null && backup != null && final == null) restoreBackup(item, replace, backup, sourceKept(stage), stage?.name)
            if (replace != null && backup == null && final != null && replace.etag == null && final.isOriginal(replace))
                restored(name, sourceKept(stage))
            if (movedBack(item, name, receipt.getString("backup"))) invalid(movedBackMessage(name, sourceKept(stage)))
            invalid("Restoration uncertain. Check $name. ${aside(name, receipt.getString("backup"), stage?.name, final)} Source kept.")
        }
        if (phase == "publishing") {
            val (backup, final, stage) = if (replace != null && dir is Location.Remote) putBack(item, replace) else look(item)
            if (backup != null && final == null && replace != null) {
                restoreBackup(item, replace, backup, sourceKept(stage), stage?.name)
            }
            val before = receipt.getJSONObject("stage").entry()
            if (replace == null) settleLink(item, dir, before)?.let { return finish(item, it, recovering = true) }
            val created = receipt.optJSONObject("created")?.entry()
            if (created != null && (final == null || !created.samePublication(final) ||
                    (dir is Location.Remote && !created.matches(final))))
                invalid("Destination changed during publication. Check $name and ${before.name}. Source kept.")
            // The untouched original is not the new file, even if the server shows no other name.
            if (stage == null && backup == null && final != null && replace?.let { it.matches(final) || it.onlyTimeDiffers(final) } != true) {
                if (created == null && (fs.capabilities(dir).publishByCopy ||
                        (dir is Location.Local && !before.sameLocalIdentity(final)) ||
                        (before.inode != null && before.inode != final.inode)))
                    invalid("Destination changed. Source kept.")
                return finish(item, final, recovering = true)
            }
            // Retry only when the complete pre-publication state is still present.
            // [publish] reads the stage again, and refuses if the file to replace has another change time.
            val unchanged = if (replace == null) final == null
                else final != null && (replace.matches(final) || replace.onlyTimeDiffers(final))
            if (backup != null || !unchanged || stage == null || !(before.matches(stage) || before.onlyTimeDiffers(stage))) {
                val names = if (dir is Location.Local) listOfNotNull(name, stage?.name, backup?.name)
                    else listOfNotNull(name, receipt.getString("stageName"), receipt.opt("backup") as? String)
                // A server can show a moved file late, so a missing backup doesn't mean that nothing is aside.
                val aside = if (replace == null) "" else if (backup != null) " ${aside(name, backup.name, stage?.name, final)}"
                    else if (dir is Location.Remote) " ${aside(name, receipt.getString("backup"), receipt.getString("stageName"), final)}" else ""
                invalid("Interrupted publication. Check ${names.joinToString()}.$aside Source kept.")
            }
        }
        if (phase == "published") {
            val final = receipt.getJSONObject("final").entry()
            if (src.type == EntryType.DIRECTORY) {
                final.checkDestinationFolder()
                registerFolder(item, dir, final)
            } else finish(item, final, recovering = true)
            return
        }

        job.checkpoint()
        targetParent(item)
        item.checkParents()
        val staged = receipt.optJSONObject("stage")?.entry()?.let { orMissing { fs.stat(it.location) } } != null
        if (!(if (staged && receipt.has("hash")) sameAsCopied(item) else copyable(item)))
            return item.record(Outcome.CHANGED, item.failure("Source changed before copying. Source kept."))
        // Local storage checks this again before each change.
        if (dir is Location.Local) ReservedNames.check(joinPath(dir.path, name))
        // Only the local backend offers exclusive native moves with a reconcilable inode.
        // A recovered folder may now contain descendants outside the frozen plan.
        if (!(replay && src.type == EntryType.DIRECTORY) && legacy.isEmpty() &&
            (phase.isEmpty() || phase == "moving") && move && item.parent == null && replace == null &&
            src.location is Location.Local && dir is Location.Local && src.inode != null && src.device != null &&
            fs === item.fs && fs.capabilities(dir).nativeMove) {
            item.phase("moving")
            job.checkpoint()
            targetParent(item)
            if (!copyable(item)) invalid("Item changed. Kept ${src.name}")
            if (fs.move(src.location, dir, name) != null) {
                receipt.put("phase", "deleted")
                return item.record(Outcome.DONE, "Moved", links.removed(item))
            }
        }
        when (src.type) {
            EntryType.DIRECTORY -> {
                if (phase == "creating" && child(fs, dir, name) != null)
                    invalid("Interrupted folder creation. Check $name before retrying.")
                val folder = if (replace != null) {
                    if (replace.type != EntryType.DIRECTORY) invalid("Cannot safely replace a file with a folder. Choose Keep both.")
                    replace.recheck()
                    replace
                } else {
                    item.phase("creating")
                    job.checkpoint()
                    targetParent(item)
                    fs.stat(fs.createDirectory(dir, name))
                }
                if (folder.type != EntryType.DIRECTORY || aliases(src, folder)) invalid(ALIAS)
                receipt.put("final", folder.snapshot())
                item.phase("published")
                registerFolder(item, dir, folder)
            }
            EntryType.FILE, EntryType.SYMLINK -> publish(item, dir, name, replace)
            else -> item.record(Outcome.FAILED, "Special file not copied")
        }
    }

    // Preorder ensures every newly created ancestor entry is durable before
    // a descendant can be copied or removed. Repeat after an interrupted mkdir.
    private fun registerFolder(item: Item, parent: Location, folder: Entry) {
        if (move && parent is Location.Local && !item.receipt().has("replace")) sync(folder, parent)
        directories[item] = folder
    }

    /** The replaced file at another name. A rename changes its ctime, and on WebDAV its validators too. */
    private fun Entry.isOriginal(expected: Entry) = type == expected.type && size == expected.size &&
        linkTarget == expected.linkTarget && device == expected.device && inode == expected.inode &&
        (expected.etag != null || (modified == expected.modified && smbWriteTime == expected.smbWriteTime &&
            mode == expected.mode))

    /** After a rollback the finished stage stays in the folder, so the result names it (ADR-0025). */
    private fun sourceKept(stage: Entry?) = listOfNotNull("Source kept", stage?.let { "Check ${it.name}" }).joinToString(". ")

    private fun restored(name: String, source: String): Nothing {
        interrupted = null // the original is back, and [source] names the stage
        invalid("Restored $name after interrupted publication. $source.")
    }

    /**
     * Whether only the original's own name is left. An earlier request may have arrived after all.
     * Looks for the backup first, so that a rename between the two looks is never read as a loss.
     */
    private fun movedBack(item: Item, name: String, backup: String): Boolean = try {
        val dir = targetParent(item).location
        child(fs, dir, backup) == null && child(fs, dir, name) != null
    } catch (e: Exception) {
        if (e.waitsForUser()) throw e
        false
    }

    /** Another program can have made the file at that name, so this doesn't call it the original. */
    private fun movedBackMessage(name: String, source: String) =
        "The original should be back under its own name. Check $name. $source."

    /** As [Leftovers.aside]. A lost connection can leave the empty file that claimed the name on some servers. */
    private fun aside(name: String, old: String, new: String?, final: Entry?) = Leftovers.aside(name, old, new) +
        if (final?.type == EntryType.FILE && final.size == 0L) " Keep $name and the hidden copies until you know which ones you need." else ""

    /** What a replacement has at its three names. */
    private data class Look(val backup: Entry?, val final: Entry?, val stage: Entry?)

    /** The backup first, see [movedBack]. */
    private fun look(item: Item): Look {
        val receipt = item.receipt()
        val dir = targetParent(item).location
        fun at(key: String) = receipt.optString(key).takeIf { it.isNotEmpty() }?.let { child(fs, dir, it) }
        return Look(at("backup"), at("name"), at("stageName"))
    }

    /**
     * Puts the original back on a server after a lost connection, if only its backup name is left.
     * Then this throws the item's result. Otherwise it changes nothing and returns what it saw. It
     * waits for a server that can't be reached, and at last pauses the job, which records no
     * result, so Resume or the next start comes here again (ADR-0013). [lost] says that a request
     * of this run may still be on its way.
     */
    private suspend fun putBack(
        item: Item, replace: Entry, lost: Boolean = false, beforeRestore: () -> Unit = {},
        source: (Entry?) -> String = ::sourceKept,
    ): Look {
        val scope = RemoteCancellation.current ?: return putBackOrPause(item, replace, lost, beforeRestore, source)
        return scope.withoutHold { putBackOrPause(item, replace, lost, beforeRestore, source) }
    }

    private suspend fun putBackOrPause(
        item: Item, replace: Entry, lost: Boolean, beforeRestore: () -> Unit, source: (Entry?) -> String,
    ): Look {
        val receipt = item.receipt()
        val name = receipt.getString("name")
        var late = lost
        var restores = 0
        var last: FsException? = null
        for (wait in PUT_BACK_WAITS) {
            if (wait > 0) {
                progress(item, "Connection lost. Trying to put the old $name back.")
                job.rest(wait * 1000L)
            }
            job.checkpoint()
            try {
                var now = look(item)
                if (late && now.backup == null && now.final != null) {
                    // The original may only now be moved aside.
                    job.rest(LATE_REQUEST_MS)
                    now = look(item)
                }
                late = false
                if (now.backup == null && now.final != null && item.receipt().optString("phase") == "restoring") {
                    // A restore whose answer was lost has arrived.
                    beforeRestore()
                    if (replace.etag == null && now.final.isOriginal(replace)) restored(name, source(now.stage))
                    interrupted = null // the backup is gone, and [source] names the stage
                    invalid(movedBackMessage(name, source(now.stage)))
                }
                if (now.backup == null || now.final != null) return now
                beforeRestore()
                restores++
                restoreBackup(item, replace, now.backup, source(now.stage), now.stage?.name, again = restores < MAX_RESTORES)
            } catch (e: FsException) {
                if (!e.mayPass()) throw e
                last = e
                // Waiting doesn't help here. Only the user can.
                if (restores == MAX_RESTORES || (e.cause as? LocalNetworkPause)?.certain == true) break
            }
        }
        val dir = if (item.parent == null) destination else directories[item.parent]
        val place = Leftovers.place(dir?.location, dir?.name)
        val blocked = last?.cause as? LocalNetworkPause
        val prompt = "$name may be missing on the server. " + when (blocked?.certain) {
            null -> "When the server can be reached, choose Resume to try to restore the old file."
            true -> "${blocked.reason} Choose Resume to allow it and try to restore the old file."
            false -> "FileXplorer can't reach it. It may also need your permission to connect to devices on your local network. " +
                "Choose Resume to try to restore the old file."
        } + " Check the job result." + (if (place.isEmpty()) "" else " Look$place.") + " " +
            Leftovers.aside(null, receipt.getString("backup"), receipt.getString("stageName"))
        throw FsException(FsError.INVALID, prompt, InvalidCheckpoint(prompt)).apply { last?.let(::addSuppressed) }
    }

    /** With [again], a failure that may pass is thrown as it is, so that the caller looks again. */
    private suspend fun restoreBackup(
        item: Item, expected: Entry, backup: Entry, source: String, stage: String?, again: Boolean = false,
    ): Nothing {
        val savedName = item.receipt().getString("backup")
        if (backup.name != savedName || !backup.isOriginal(expected))
            invalid("Cannot confirm the original, so it was not put back. " +
                "${Leftovers.aside(expected.name, savedName, stage)} ${source.removeSuffix(". Check $stage")}.")
        job.checkpoint()
        try {
            // The new file they describe is gone, and "restoring" with them would count as damaged.
            for (key in listOf("created", "distinct")) item.receipt().remove(key)
            item.phase("restoring")
            targetParent(item)
            backup.recheck()
            fs.restoreBackupExclusive(backup, expected.name)
        } catch (e: FsException) {
            if (e.cause is InvalidCheckpoint) throw e
            // Without a connection nobody can say more now. The job pauses at last.
            if (e.error == FsError.DISCONNECTED || (again && e.mayPass())) throw e
            if (e.error == FsError.UNSUPPORTED) invalid("${e.userMessage.trimEnd('.')}. " +
                "${Leftovers.aside(expected.name, savedName, stage)} ${source.removeSuffix(". Check $stage")}.")
            if (movedBack(item, expected.name, savedName)) invalid(movedBackMessage(expected.name, source))
            invalid("Restore unconfirmed. Check ${expected.name}. ${e.userMessage.trimEnd('.')}. " +
                "${Leftovers.aside(expected.name, savedName, stage)} ${source.removeSuffix(". Check $stage")}.")
        }
        restored(expected.name, source)
    }

    /**
     * An SFTP server that publishes by link can lose the connection before the stage name is
     * removed. Both names then lead to one file. Removing the stage is safe if the published
     * file has its time, mode and contents, even if they are two files. Returns that file.
     */
    private suspend fun settleLink(item: Item, dir: Location, stage: Entry): Entry? {
        if (dir !is Location.Remote) return null
        val receipt = item.receipt()
        val final = child(fs, dir, receipt.getString("name")) ?: return null
        val left = child(fs, dir, stage.name) ?: return null
        if (!stage.matches(left) || !stage.matches(final.copy(location = stage.location, name = stage.name))) return null
        if (final.type == EntryType.FILE) {
            job.checkpoint()
            val actual = fs.openInput(final.location).use { Transfer.hash(it, "SHA-256", job) }
            if (Transfer.hex(actual) != receipt.getString("hash")) return null
        }
        removeStage(item, stage)?.let { invalid("${final.name} is complete, but $it remains. Source kept.") }
        return final
    }

    /** A stream that died while the job was paused is an interruption, so that item starts again, once. */
    private suspend fun publish(item: Item, dir: Location, name: String, replace: Entry?) {
        val watch = PauseWatch(job)
        try {
            return publish(item, dir, name, replace, watch)
        } catch (failure: FsException) {
            if (!watch.clean || !watch.interrupted(failure)) throw failure
        } catch (failure: IOException) {
            if (!watch.clean || !watch.interrupted(failure)) throw failure
        }
        job.checkpoint()
        publish(item, dir, name, replace, PauseWatch(job))
    }

    /** Reading again is safe, so a read that died while the job was paused is repeated once. */
    private suspend fun sha256(item: Item, open: () -> InputStream): String {
        val watch = PauseWatch(job)
        // Only a copied item is checked, so its bytes stay in the total. After a restart the first check brings them
        // back. The file that is read can be longer than the one it is replaced by.
        val checking = { read: Long ->
            if (item.key !in finished) itemBytes = maxOf(itemBytes, minOf(read, item.source.size ?: read))
            progress(item, "Checking ${item.rel}")
        }
        try {
            return Transfer.hex(open().use { Transfer.hash(it, "SHA-256", watch, checking) })
        } catch (failure: FsException) {
            if (!watch.interrupted(failure)) throw failure
        } catch (failure: IOException) {
            if (!watch.interrupted(failure)) throw failure
        } finally {
            progress(item)
        }
        job.checkpoint()
        return Transfer.hex(open().use { Transfer.hash(it, "SHA-256", job, checking) }).also { progress(item) }
    }

    private suspend fun publish(item: Item, dir: Location, name: String, replace: Entry?, watch: PauseWatch) {
        val src = item.source
        val receipt = item.receipt()
        val caps = fs.capabilities(dir)
        if (!caps.publishNoReplace) invalid("This destination cannot publish safely")
        if (replace != null && (!caps.recoverableReplace || replace.type == EntryType.DIRECTORY))
            invalid("Cannot replace safely here. Choose Keep both.")
        if (src.type == EntryType.SYMLINK) {
            if (src.linkTarget == null) invalid("The link target could not be read")
            if (!caps.symlink) invalid("The destination cannot create symbolic links")
        }
        var owned: Entry? = null
        // The name this attempt asked the backend to create. Creation may succeed even when
        // its result or the following stat is lost, so the name is kept apart from [owned].
        var attempted: String? = null
        var verifying = false
        var publishing = false
        var cleaned = false
        var rejected: FsException? = null
        // Once publication starts, the backend may have consumed the stage or retained a backup.
        // Leave ambiguous names for reconciliation. Never unlink a replacement at the staging path.
        fun cleanup(): String? {
            if (publishing || cleaned) return null
            cleaned = true
            val stage = owned ?: return attempted?.let { unobservedStage(item, it) }
            // ADR-0013: after a SAF content mismatch even matching metadata cannot prove ownership.
            if (verifying && stage.location is Location.Document) return stage.name
            return removeStage(item, stage)
        }
        // Cancel closes a stalled read. That is no failure of the item, unless a file stays behind.
        fun checkDownloadCancelled(failure: Exception) {
            val read = failedRead ?: return
            if (publishing || RemoteCancellation.current?.unwinding != true ||
                generateSequence<Throwable>(failure) { it.cause }.none { it === read }) return
            val left = cleanup()
            if (left == null && notes.isEmpty()) throw CancellationException("Cancelled")
            throw FsException(FsError.CANCELLED, left?.let { withStage("Cancelled", it) } ?: "Cancelled", failure)
        }
        /** The complete stage, if publication failed and may have left it. Null if [message] names it already. */
        fun sent() { RemoteCancellation.current?.unsent = null }
        fun leftStage(message: String?): String? {
            if (!publishing || receipt.optString("phase") !in setOf("publishing", "restoring")) return null
            val stage = receipt.getString("stageName")
            return if (message?.contains(stage) == true) null else unobservedStage(item, stage)
        }
        // From here on, [cleanup] looks after a stage of an earlier run.
        attempted = receipt.opt("stageName") as? String
        interrupted = null
        try {
            val saved = receipt.optJSONObject("stage")?.entry()
            var stage = if (saved != null && orMissing { fs.stat(saved.location) } != null) {
                saved.current()
            } else {
                // A worker can die after a conditional PUT or create but before receiving
                // its identity. Never adopt, delete, or lose the name of that possible stage.
                val previous = receipt.opt("stageName") as? String
                val left = previous != null && child(fs, dir, previous) != null
                attempted = null
                if (left) invalid("Interrupted write. Check $previous. Source kept.")
                // Before the stage gets a name, so that a refusal is not reported as an unfinished write.
                if (src.type == EntryType.FILE && dir is Location.Remote) {
                    job.checkpoint()
                    targetParent(item)
                    try {
                        fs.checkNewFile(fs.child(dir, name))
                        // A Cancel during the check must not leave the name of a stage that never existed.
                        job.checkpoint()
                    } catch (e: CancellationException) {
                        if (notes.isEmpty()) throw e
                        throw FsException(FsError.CANCELLED, "Cancelled")
                    }
                }
                val temp = ".fx-stage-${UUID.randomUUID()}"
                // A receipt without a phase was never saved.
                val before = if (receipt.has("phase")) JSONObject(receipt.toString()) else null
                receipt.remove("stage")
                receipt.remove("hash")
                receipt.put("stageName", temp)
                if (replace != null) receipt.put("backup", ".fx-backup-${UUID.randomUUID()}")
                item.phase("writing")
                if (dir is Location.Remote) {
                    fun save(saved: JSONObject?) {
                        state.put("item${item.key}", saved)
                        job.saveState(listOf("item${item.key}"))
                    }
                    RemoteCancellation.current?.unsent = RemoteCancellation.Unsent(
                        takeBack = { attempted = null; save(before) }, restore = { attempted = temp; save(receipt) })
                }
                job.checkpoint()
                targetParent(item)
                item.checkParents()
                if (!copyable(item)) invalid("Item changed. Kept ${src.name}")
                attempted = temp
                val staged = if (src.type == EntryType.SYMLINK) {
                    fs.stat(fs.createSymlink(dir, temp, requireNotNull(src.linkTarget)).also { sent() })
                } else {
                    val dav = dir is Location.Remote && (fs as? WebDavCollections)?.isWebDav(dir) == true
                    val path = if (dav) fs.child(dir, temp) else fs.createFile(dir, temp).also { sent(); owned = fs.stat(it) }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var copied = 0L
                    val worker = currentCoroutineContext()[kotlinx.coroutines.Job]
                    job.checkpoint()
                    targetParent(item)
                    owned = owned?.current()
                    item.checkParents()
                    if (!copyable(item)) invalid("Item changed. Kept ${src.name}")
                    val etag = item.openSource().use { input ->
                        fs.writeWithReceipt(path) { output ->
                            sent()
                            // The backend's blocking writer calls us synchronously on the IO worker.
                            copied = runBlocking(worker ?: kotlin.coroutines.EmptyCoroutineContext) {
                                Transfer.copy(input, output, watch, digest) {
                                    itemBytes = it
                                    progress(item)
                                }
                            }
                        }
                    }
                    val result = fs.stat(path)
                    // A fresh write can list its own validator as W/ for about a second.
                    if (etag != null && !sameValidator(etag, result.size, result.modified, result.etag, result.size, result.modified))
                        invalid("Staged file changed")
                    if (result.type != EntryType.FILE || result.name != temp) invalid("Unexpected staging entry")
                    owned = result
                    if ((src.size != null && src.size != copied) || (result.size != null && result.size != copied))
                        invalid("Copied byte count does not match. Source kept.")
                    receipt.put("hash", Transfer.hex(digest.digest()))
                    result
                }
                owned = staged
                receipt.put("stage", staged.snapshot())
                item.phase("copied")
                staged
            }
            owned = stage
            job.checkpoint()
            val readBack = src.type == EntryType.FILE && (verify || saved != null || replace != null || dir !is Location.Local)
            if (readBack) {
                verifying = true
                stage = verifyBytes(item, stage)
                owned = stage
                verifying = false
            }
            if (src.type == EntryType.SYMLINK && stage.linkTarget != src.linkTarget) invalid("Link target changed")
            // Recovery treats "copied" and "verified" alike, so a fresh stage that was not read
            // back needs no save. A resumed "publishing" does: its retry has not begun to publish.
            if (readBack || receipt.getString("phase") != "copied") item.phase("verified")
            val unfinished = if (replace == null) emptyList() else unfinishedSources(item, stage, replace)
            job.checkpoint()
            item.checkParents()
            if (!(if (src.type == EntryType.FILE) sameAsCopied(item) else item.matches(item.fs.stat(src.location)))) {
                val note = "Source changed while copying. Source kept."
                return item.record(Outcome.CHANGED, cleanup()?.let { withStage(note, it) } ?: note)
            }
            job.checkpoint()
            targetParent(item)
            stage = confirm(item, stage)
            owned = stage
            // The job never read this file, so nothing can show that it is still the one the user agreed to replace.
            if (replace != null && orMissing { fs.stat(replace.location) }?.let(replace::onlyTimeDiffers) == true)
                invalid("$name may have changed since you chose Replace, so it was not replaced. Start this item again. Source kept.")
            checkAlias(src.location, dir, name)
            // Persist all names before the backend can expose a partial file. A crash or
            // cancellation during a publication callback requires reconciliation.
            // A local copy exists under its final name before recordCreation can save its receipt.
            if (replace == null && src.type == EntryType.FILE && dir is Location.Local && caps.publishByCopy) receipt.put("copies", true)
            item.phase("publishing")
            publishing = true
            fun recordCreation(created: Entry) {
                if (created.name != name || created.type != stage.type || !below(dir, created) ||
                    created.location == stage.location) invalid("Unexpected publication target. Source kept.")
                receipt.put("created", created.snapshot())
                job.saveState(listOf("item${item.key}"))
            }
            val location = when {
                replace != null -> {
                    val worker = currentCoroutineContext()[kotlinx.coroutines.Job]
                    fs.replaceRecoverably(stage.location, replace, receipt.getString("backup"),
                        expectedStage = stage,
                        // The original now has only its backup name. A source that is gone too
                        // was probably the same file, whatever the paths or accounts say.
                        verifyOriginal = { _, _ ->
                            try {
                                val current = orMissing { item.fs.stat(src.location) }
                                if (current == null || !(item.matches(current) || item.expected.onlyTimeDiffers(current))) invalid(ALIAS)
                                // An answer isn't enough: a renamed document keeps its ID.
                                unfinished.forEach { other ->
                                    val now = if (other.distinct) other.seen
                                        else orMissing { other.item.fs.stat(other.item.source.location) }
                                    if (now == null || !other.seen.matches(now)) notMovedYet(other.item)
                                    rememberSeparate(other.item, replace, dir)
                                }
                            } catch (e: FsException) {
                                rejected = e
                                throw e
                            }
                        },
                        beforeRollback = { item.phase("restoring") },
                        verifyPublished = { _, open ->
                            if (src.type == EntryType.FILE) {
                                val actual = runBlocking(worker ?: kotlin.coroutines.EmptyCoroutineContext) {
                                    open().use { Transfer.hash(it, "SHA-256", job) }
                                }
                                if (Transfer.hex(actual) != receipt.getString("hash")) invalid("Replacement read-back failed")
                            }
                        },
                        onCommitted = { published ->
                            sync(published, dir)
                            recordCreation(published)
                        })
                }
                caps.publishByCopy || dir is Location.Remote || fs is DocumentTransfer ->
                    fs.publishNoReplace(stage.location, name, ::recordCreation)
                else -> fs.publishNoReplace(stage.location, name)
            }
            val final = fs.stat(location)
            val created = receipt.optJSONObject("created")?.entry()
            if (created == null && (caps.publishByCopy || (dir is Location.Local && !stage.sameLocalIdentity(final))))
                invalid("Publication identity unavailable or changed. Source kept.")
            if (created != null && (!created.samePublication(final) || (dir is Location.Remote && !created.matches(final))))
                invalid("Destination changed during publication. Source kept.")
            receipt.put("final", final.snapshot())
            item.phase("published")
            finish(item, final)
        } catch (failure: FsException) {
            sent()
            if (failure.cause is InvalidCheckpoint) throw failure
            checkDownloadCancelled(failure)
            // The publisher rethrows the source check's own failure only after putting the
            // original back. An unconfirmed rollback arrives wrapped. The stage is still ours.
            if (failure === rejected) publishing = false
            (failure.cause as? CancellationException)?.let { throw it }
            if (publishing && replace != null && receipt.optString("phase") in setOf("publishing", "restoring")) {
                val backup = receipt.getString("backup")
                // Requests may still be on their way, so [putBack] looks before each new one, and the
                // server must refuse a taken name.
                var taken: Entry? = null
                if (dir is Location.Remote && !receipt.has("created")) {
                    interrupted = item
                    try {
                        val now = putBack(item, replace, lost = failure.lostConnection())
                        if (now.backup != null) taken = now.final
                    } catch (e: FsException) {
                        // Refused for good, for example the sign-in. A result of [restoreBackup] is complete.
                        if (e.error == FsError.INVALID || e.waitsForUser()) throw e
                        failure.addSuppressed(e)
                    }
                    interrupted = null
                }
                val left = leftStage(failure.userMessage)
                // Every failure after which the original may still be aside names the backup.
                if (backup !in failure.userMessage)
                    invalid("${failure.userMessage}. Check ${left?.let { "$name, $backup and $it" } ?: "$name and $backup"}. Source kept.")
                val reason = listOf(" Check $name and backup $backup", " Check backup $backup", " Check $name and $backup")
                    .fold(failure.userMessage) { text, names -> text.removeSuffix(names) }.trimEnd('.')
                // Once "created" is saved, the new file is in place and checked. Only the old one is left over.
                // But a failure that names the file too comes from a last look that didn't find it unchanged.
                val placed = receipt.has("created")
                val unsure = placed && failure.userMessage.endsWith(" Check $name and backup $backup")
                val check = if (unsure || taken != null) " Check $name." else ""
                val also = if (placed && left != null) " Check $left too." else ""
                val advice = if (placed) Leftovers.aside(name.takeIf { unsure }, backup, null) else aside(name, backup, left, taken)
                invalid("$reason.$check $advice$also Source kept.")
            }
            if (publishing && replace == null && receipt.optString("phase") == "publishing") {
                LocalNetwork.pausing(failure)?.let { throw it } // and [transfer] looks at the names after Resume
                val settled = try { settleLink(item, dir, receipt.getJSONObject("stage").entry()) }
                    catch (lookup: FsException) {
                        if (lookup.waitsForUser()) throw lookup
                        failure.addSuppressed(lookup)
                        null
                    }
                    catch (lookup: IOException) { failure.addSuppressed(lookup); null }
                if (settled != null) return finish(item, settled, recovering = true)
            }
            (cleanup() ?: leftStage(failure.userMessage))?.let { throw FsException(failure.error, withStage(failure.userMessage, it), failure) }
            // Not after a rollback either: that original has just been moved away and back.
            watch.clean = !publishing && rejected == null && dir !is Location.Remote
            throw failure
        } catch (failure: IOException) {
            sent()
            checkDownloadCancelled(failure)
            val problem = if (!publishing && (dir is Location.Remote || src.location is Location.Remote))
                IOException(errorText(failure, src.name, THE_SERVER.takeIf { dir is Location.Remote }), failure) else failure
            (cleanup() ?: leftStage(problem.message))?.let { throw IOException(withStage(problem.message, it), problem) }
            // A write to a server can still take effect after it was found missing (ADR-0013).
            watch.clean = !publishing && dir !is Location.Remote
            throw problem
        } finally {
            sent()
            cleanup()
        }
    }

    /** A stage this attempt may have created but never observed. Absence alone clears it. */
    private fun unobservedStage(item: Item, name: String): String? = try {
        child(fs, targetParent(item).location, name)?.let { name }
    } catch (_: Exception) {
        name
    }

    private fun withStage(message: String?, stage: String) =
        "${(message ?: "Copy failed").trimEnd('.')}. Check $stage."

    /**
     * Removes this attempt's stage only when its version or local identity proves ownership.
     * Returns the stage name when it may remain, so the item's result can report it.
     * A partly written SAF document has no inode and a changed size, so it is reported, not deleted.
     */
    private fun removeStage(item: Item, stage: Entry): String? = try {
        targetParent(item)
        val now = orMissing { fs.stat(stage.location) }
        when {
            now == null -> {
                targetParent(item) // in a folder renamed since then, the stage is only out of sight
                null
            }
            stage.matches(now) || (stage.sameLocalIdentity(now) && stage.type == now.type) -> {
                if (now.location is Location.Remote || now.etag != null) fs.deleteObserved(now) else fs.delete(stage.location)
                null
            }
            else -> stage.name
        }
    } catch (_: Exception) {
        stage.name
    }

    /** As saved, or with the change time it has now if nothing else differs. The caller must know or read the contents. */
    private fun Entry.current(): Entry {
        val now = FileSystems.of(location).stat(location)
        if (matches(now)) return this
        if (!onlyTimeDiffers(now)) invalid("Item changed. Kept $name")
        return copy(changed = now.changed)
    }

    /** Reads the stage or copy [entry], again if its change time differs afterwards. Returns it as it was while it was read. */
    private suspend fun verifyBytes(item: Item, entry: Entry): Entry {
        var seen = entry
        repeat(MAX_READS) {
            job.checkpoint()
            targetParent(item)
            seen = seen.current()
            val actual = sha256(item) { fs.openInput(entry.location) }
            if (actual != item.receipt().getString("hash")) invalid("SHA-256 read-back did not match. Source kept.")
            val now = fs.stat(entry.location)
            if (seen.matches(now)) return seen
            if (!seen.onlyTimeDiffers(now)) invalid("Item changed. Kept ${entry.name}")
        }
        invalid("${entry.name} keeps changing. Source kept.")
    }

    /** The stage or copy [entry] if it is unchanged. Reads it if only its change time differs. */
    private suspend fun confirm(item: Item, entry: Entry): Entry {
        val now = fs.stat(entry.location)
        if (entry.onlyTimeDiffers(now)) return verifyBytes(item, entry)
        if (!entry.matches(now)) invalid("Item changed. Kept ${entry.name}")
        return entry
    }

    private suspend fun finish(item: Item, published: Entry, recovering: Boolean = false) {
        var final = published
        val receipt = item.receipt()
        val src = item.source
        if (final.type != src.type || final.name != receipt.getString("name") || aliases(src, final))
            invalid("Could not confirm the published destination. Source kept.")
        job.checkpoint()
        targetParent(item)
        if (src.type != EntryType.FILE) final.recheck()
        val notes = mutableListOf<String>()
        if (src.type == EntryType.FILE) {
            if (src.size != null && final.size != null && src.size != final.size)
                invalid("Published byte count does not match. Source kept.")
            if (recovering) final = withOwnMetadata(item, final)
            if (verify || recovering) {
                final = verifyBytes(item, final)
                notes.add("SHA-256 verified")
            }
            targetParent(item)
            final = confirm(item, final)
            metadata(item, final)?.let(notes::add)
        } else {
            if (src.linkTarget != final.linkTarget) invalid("Link target changed")
            notes.add("Link copied as link → ${src.linkTarget}")
        }
        val confirmed = fs.stat(final.location)
        if (!final.samePublication(confirmed) || (src.type == EntryType.SYMLINK &&
                (!final.matches(confirmed) || confirmed.linkTarget != src.linkTarget)))
            invalid("Destination changed before recording publication. Source kept.")
        val kept = when {
            item.keepsReplacedSource() -> SOURCE_KEPT
            move && src.location !is Location.Local && fs.capabilities(final.location).mayOverwrite -> NAME_UNSURE
            else -> null
        }
        if (kept == NAME_UNSURE) receipt.put("nameUnsure", true) // why the source stays, for the next validation
        receipt.put("phase", if (kept != null) "retained" else "published").put("final", confirmed.snapshot())
        trimReceipt(receipt)
        item.record(Outcome.DONE, listOfNotNull(kept,
            notes.joinToString("; ").ifEmpty { null }).joinToString(". ").ifEmpty { null })
    }

    /**
     * Drops what nothing reads once a file is done, because a job keeps every receipt to its end.
     * The stage and backup are gone, and their identities have just been checked against "final".
     * A move still needs its proof to remove the source: "final" and "hash". Whether anything was
     * replaced decides if the source is kept. A document destination is looked up again on every restart.
     * The same commit records DONE, so a restart finds the full receipt or this one, never a mix.
     */
    private fun trimReceipt(receipt: JSONObject) {
        for (key in listOf("stage", "stageName", "backup", "created", "distinct", "copies")) receipt.remove(key)
        if (move) {
            val final = receipt.getJSONObject("final")
            for (key in listOf("links", "uid", "gid")) final.remove(key) // never compared
            receipt.optJSONObject("replace")?.let { receipt.put("replace", it.place()) }
            return
        }
        receipt.remove("hash")
        for (key in listOf("final", "replace")) {
            val entry = receipt.optJSONObject(key) ?: continue
            if (destination.location is Location.Document) receipt.put(key, entry.place()) else receipt.remove(key)
        }
    }

    /**
     * A job that stopped after [metadata], but before it saved the result, finds its copy on a server with the
     * time and mode of the source. The caller must read the contents, which alone prove the copy.
     */
    private fun withOwnMetadata(item: Item, final: Entry): Entry {
        if (final.location !is Location.Remote) return final
        val now = fs.stat(final.location)
        fun Long?.seconds() = this?.div(1000) // SFTP has no more
        val ownTime = now.modified == final.modified ||
            spec.optBoolean("preserveTime", true) && now.modified.seconds() == item.source.modified.seconds()
        val ownMode = now.mode == final.mode ||
            spec.optBoolean("preserveMode", true) && now.mode?.and(0xfff) == item.source.mode?.and(0xfff)
        val own = final.copy(modified = now.modified, mode = now.mode, smbWriteTime = now.smbWriteTime, smbChangeTime = now.smbChangeTime)
        return if (ownTime && ownMode && own.matches(now)) own else final
    }

    private fun metadata(item: Item, target: Entry): String? {
        val src = item.source
        val caps = fs.capabilities(target.location)
        val notes = mutableListOf<String>()
        if (spec.optBoolean("preserveTime", true) && src.modified != null) {
            val ok = try { caps.setModified && fs.setModified(target.location, src.modified) }
                catch (e: FsException) { if (e.waitsForUser()) throw e else false }
            if (!ok) notes.add("modification time not preserved")
        }
        if (spec.optBoolean("preserveMode", true) && src.mode != null) {
            if (caps.chmod) {
                try { fs.setMode(target.location, src.mode) }
                catch (e: FsException) { if (e.waitsForUser()) throw e else notes.add("mode not preserved") }
            } else if (item.fs.capabilities(src.location).chmod) notes.add("mode not preserved")
        }
        return notes.joinToString("; ").ifEmpty { null }
    }

    /**
     * Compares the contents of the source with what the job copied, just before it is removed. The time
     * noted before shows every edit after that, so from then on no other time is accepted unread.
     */
    private suspend fun readSource(item: Item) {
        var tries = 0
        do {
            item.checkParents()
            val now = item.fs.stat(item.source.location)
            if (item.expected.onlyTimeDiffers(now)) item.changed = now.changed
            // Some backends expose only coarse timestamps or no validators at all. The contents
            // show an edit before this check, and the time shows one after it. If the time is not the
            // planned one, the job may have accepted it only just now, however long it has been running.
            waitForNewTime(now, if (item.changed != null) job.nanoTime() else started)
            item.checkParents()
            val then = item.fs.stat(item.source.location)
        } while (item.expected.onlyTimeDiffers(then) && ++tries < MAX_READS)
        item.recheck()
        if (sourceHash(item) != item.receipt().getString("hash")) invalid("Source changed. Original kept.")
    }

    /** For a source that is already gone: why its copy can't be called complete, or null. Always reads a file. */
    private suspend fun copyProblem(item: Item): String? {
        val copy = item.receipt().getJSONObject("final").entry()
        fun unread(why: String?) = "The source is gone, but the copy of ${copy.name} could not be checked. $why"
        val own = try {
            val now = orMissing { fs.stat(copy.location) }
                ?: return "Neither the source nor the copy of ${copy.name} can be found."
            copy.type == now.type && when (now.type) {
                EntryType.FILE -> sha256(item) { fs.openInput(copy.location) } == item.receipt().getString("hash")
                EntryType.DIRECTORY -> copy.matches(now, childrenChanged = true)
                else -> copy.linkTarget == now.linkTarget
            }
        } catch (e: FsException) {
            if (e.cause is InvalidCheckpoint) throw e
            return unread(e.userMessage)
        } catch (e: IOException) {
            return unread(e.message)
        }
        return if (own) null else "The source is gone, but ${copy.name} is not the complete copy that this job made. Check it."
    }

    private suspend fun removeSource(item: Item, unconfirmed: String? = null) {
        val receipt = item.receipt()
        val phase = receipt.getString("phase")
        if (phase == "deleted") return
        if (item in missing) {
            issues.add(item)
            item.record(Outcome.FAILED, "Copied. $SOURCE_GONE")
            return
        }
        try {
            var linkChanged: List<String>? = null
            if (phase == "deleting") {
                if (!item.confirmedAbsent())
                    invalid("Interrupted deletion. The current source was kept.")
                copyProblem(item)?.let {
                    issues.add(item)
                    return item.record(Outcome.FAILED, it)
                }
            } else {
                unconfirmed?.let { invalid(it) }
                val src = item.source
                val isFile = src.type == EntryType.FILE
                var copy = receipt.getJSONObject("final").entry()
                targetParent(item)
                if (isFile) copy = verifyBytes(item, copy) else copy.checkDestinationFolder()
                suspend fun checkCopy() {
                    targetParent(item)
                    if (isFile) copy = confirm(item, copy) else copy.checkDestinationFolder()
                }
                var reads = 0
                while (true) {
                    reads++
                    fun newTime() = isFile && reads < MAX_READS && item.expected.onlyTimeDiffers(item.fs.stat(src.location))
                    try {
                        if (isFile) readSource(item)
                        job.checkpoint()
                        checkCopy()
                        sync(copy, targetParent(item).location)
                        job.checkpoint()
                        checkCopy()
                        val expected = item.checkRemoval()
                        item.phase("deleting")
                        RemoteCancellation.current?.unsent = RemoteCancellation.Unsent({ item.phase("published") }, { item.phase("deleting") })
                        item.checkParents()
                        // The observation just made holds no identity for a document, but the plan can.
                        if (src.location is Location.Document && !item.matches(item.fs.stat(src.location), childrenChanged = item.hasChildren))
                            invalid("Source changed. Original kept.")
                        item.fs.deleteObserved(expected)
                    } catch (e: FsException) {
                        // The sign-in comes before the request, so nothing was deleted.
                        if (e.signInGivenUp() && receipt.getString("phase") == "deleting") item.phase("published")
                        // INVALID says that it differed before anything was deleted. It is still there, so read it again.
                        if (e.error != FsError.INVALID || !newTime()) throw e
                        if (receipt.getString("phase") == "deleting") item.phase("published")
                        continue
                    } finally {
                        RemoteCancellation.current?.unsent = null
                    }
                    break
                }
                linkChanged = links.removed(item)
            }
            links.gone(item)
            item.phase("deleted", linkChanged)
        } catch (e: FsException) {
            if (e.cause is InvalidCheckpoint) throw e
            issues.add(item)
            item.record(Outcome.FAILED, "Copied but could not remove the source. ${e.userMessage}")
        } catch (e: IOException) {
            issues.add(item)
            item.record(Outcome.FAILED, "Copied but could not verify removal. ${e.message}")
        }
    }
}

/** Longer than any step in which storage reports times. FAT has the longest, two seconds. */
private const val TIME_STEP_MS = 3_000L

/** How often a file is read whose change time differs again after each reading. */
private const val MAX_READS = 3

/** Notices a pause long enough for a server to close an idle stream. */
private class PauseWatch(private val job: JobContext) : JobContext by job {
    private val holds = RemoteCancellation.current?.holds ?: 0
    var paused = false
        get() = field || (RemoteCancellation.current?.holds ?: 0) > holds
        private set
    /** The failed attempt left nothing at the destination, so it can start again. */
    var clean = false

    override suspend fun checkpoint() {
        // The monotonic clock can stop while the device sleeps, so ask both.
        val ticks = System.nanoTime()
        val clock = System.currentTimeMillis()
        job.checkpoint()
        if (System.nanoTime() - ticks >= PAUSE_MS * 1_000_000 || System.currentTimeMillis() - clock >= PAUSE_MS) paused = true
    }

    fun interrupted(failure: Exception) = paused && (failure is IOException ||
        failure is FsException && failure.error in setOf(FsError.IO, FsError.DISCONNECTED) && failure.cause !is InvalidCheckpoint)

    private companion object {
        const val PAUSE_MS = 1000L
    }
}

internal fun syncLocalDestination(
    target: Entry, parent: Location,
    sync: (String, Boolean) -> Unit = ::syncPath,
) {
    val dir = parent as? Location.Local ?: return
    val local = target.location as? Location.Local ?: invalid("Expected local destination")
    if (target.type == EntryType.FILE) sync(local.path, false)
    sync(dir.path, true)
}

private fun syncPath(path: String, directory: Boolean) {
    if (Build.VERSION.SDK_INT == 0) return // Host tests have no android.system.Os implementation.
    try {
        val flags = OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK
        val fd = Os.open(path, flags, 0)
        try {
            val mode = Os.fstat(fd).st_mode
            if (if (directory) !OsConstants.S_ISDIR(mode) else !OsConstants.S_ISREG(mode))
                invalid("Destination changed before sync. Source kept.")
            Os.fsync(fd)
        } finally { Os.close(fd) }
    } catch (e: ErrnoException) {
        throw FsException(FsError.IO, "Could not sync the destination. Source kept.", e)
    }
}
