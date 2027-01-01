// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.ArchiveAccess
import dev.muntedcrocodile.filexplorer.archive.ArchivePasswords
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.joinPath
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemotePaths
import dev.muntedcrocodile.filexplorer.workspace.TransferDefaults
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import dev.muntedcrocodile.filexplorer.workspace.remoteOrigin
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What Copy or Cut remembered for Paste (ADR-0028). */
data class Noted(
    /** New for every Copy and Cut. */
    val id: String,
    val cut: Boolean,
    /** As the listing described them. */
    val items: List<Entry>,
    /** The folder and tab on screen when they were noted. */
    val folder: Location,
    val tabId: String,
    /** For these items only. */
    val options: TransferDefaults,
    /** How many jobs have copied them. */
    val pastes: Int = 0,
    /** The versions of the archives the items are in. */
    internal val archives: Map<Location, String> = emptyMap(),
)

/** What Paste found. Ask the user once if [asks], then give it to [NotedItems.paste]. */
class PasteCheck internal constructor(
    internal val noted: Noted,
    val unchanged: List<Entry>,
    /** As they are now. */
    val changed: List<Entry>,
    /** As they were noted. */
    val gone: List<Entry>,
    /** Nobody could tell whether these still exist. They are left out, but never called gone. */
    val unreadable: List<Unreadable>,
    /** The unchanged and changed items in their noted order, as they are now. */
    internal val accepted: List<Entry>,
    internal val archives: Map<Location, String>,
) {
    data class Unreadable(val entry: Entry, val reason: String)

    val asks get() = changed.isNotEmpty() || gone.isNotEmpty() || unreadable.isNotEmpty()
}

/** The started job, and the items of the note that it did not get. After Cut they are no longer noted, so say so. */
data class Pasted(val jobId: String, val leftOut: List<PasteCheck.Unreadable>)

/** Exactly the versions a job may copy or move. */
internal class Accepted(
    val entries: List<Entry>,
    /** The owner name under which passwords and copies of archives are kept. */
    val note: String,
    val archives: Map<Location, String>,
    /** The destination as it was checked. */
    val folder: Entry,
    /** Wraps the submission of the job with the given ID. */
    val submitting: suspend (id: String, submit: suspend () -> String) -> String,
)

private const val UNAVAILABLE = "The connection was changed or deleted."
private fun refuse(message: String): Nothing = throw FsException(FsError.INVALID, message)

/**
 * Why Paste can't be used in [dest], or null. Never touches storage, so it can run while drawing.
 * The check of the destination before the job finds what only storage can tell, such as a second
 * address of the same folder.
 */
fun pasteProblem(
    noted: Noted?, dest: Location,
    /** Of [dest], if they are known. */
    capabilities: Capabilities? = null,
    matches: (Location.Remote) -> Boolean = Remote.store::matches,
): String? {
    if (noted == null) return "Nothing is waiting to be pasted. Use Copy or Cut first."
    if (dest is Location.Archive) return "The inside of an archive can't be changed."
    if (dest is Location.Remote && !matches(dest)) return UNAVAILABLE
    if (capabilities?.write == false) return capabilities.unreachable ?: "This folder is read-only."
    val available = noted.items.filter { item -> item.location.remoteOrigin()?.let(matches) != false }
    if (available.isEmpty()) return "The connection of the noted items was changed or deleted."
    available.firstOrNull { (it.type == EntryType.DIRECTORY || noted.cut) && dest.isIn(it.location) }
        ?.let { return "\"${it.name}\" can't go into itself." }
    if (noted.cut && available.all { noted.folder == dest || dest.holds(it) }) return "The cut items are already in this folder."
    return null
}

/** By address alone. Other document IDs than those of Android's own storage tell nothing about folders. */
private fun Location.isIn(folder: Location): Boolean {
    fun below(path: String, top: String) = path == top || path.startsWith(top.trimEnd('/') + "/")
    return when {
        this is Location.Local && folder is Location.Local -> below(path, folder.path)
        this is Location.Remote && folder is Location.Remote -> connectionId == folder.connectionId &&
            below(RemotePaths.normalize(path), RemotePaths.normalize(folder.path))
        this is Location.Document && folder is Location.Document -> this == folder ||
            (isExternalStorage() && folder.isExternalStorage() && below(documentId, folder.documentId))
        else -> false
    }
}

private fun Location.holds(item: Entry): Boolean {
    val at = item.location
    return when {
        this is Location.Local && at is Location.Local -> joinPath(path, item.name) == at.path
        this is Location.Remote && at is Location.Remote -> connectionId == at.connectionId &&
            RemotePaths.join(path, item.name) == RemotePaths.normalize(at.path)
        else -> false
    }
}

/**
 * The one list of items waiting to be pasted. It lives in memory only, so an old Cut can't move
 * files after a restart.
 */
object NotedItems {
    /** Passwords and archive copies kept for a note, until it is dropped and no paste uses it. */
    private class Hold(var users: Int = 0, var dropped: Boolean = false)

    /** A move that was started from a Cut. */
    private class Flight(var back: Noted) {
        /** The value of [turn] when the queue took the job, or null before that. */
        var turn: Int? = null
        var changedNothing: Boolean? = null
    }

    private val state = MutableStateFlow<Noted?>(null)
    val noted: StateFlow<Noted?> = state.asStateFlow()

    // All below is guarded by this object's lock, which is never held during IO.
    private val holds = HashMap<String, Hold>()
    private val flights = HashMap<String, Flight>()
    /** Cuts that are being pasted. One whose destination doesn't answer must not hold up the next. */
    private val cutting = HashSet<String>()
    /** Counts the notes and drops, so that a failed move can tell whether something newer came. */
    private var turn = 0
    private var taps = 0
    /** Copies and Cuts that are still being noted. */
    private var noting = 0

    private val cleanup = CoroutineScope(Dispatchers.IO)

    /** Host tests use connections that aren't saved. */
    @Volatile internal var matches: (Location.Remote) -> Boolean = { Remote.store.matches(it) }

    /**
     * Notes [items], which are listed in [folder] in the tab [tabId]. Replaces what was noted. Only
     * items in an archive take time: their password and copy are kept, also after the tab is closed.
     */
    suspend fun note(cut: Boolean, items: List<Entry>, folder: Location, tabId: String): Noted {
        require(items.isNotEmpty())
        if (cut && items.any { it.location is Location.Archive }) refuse("Items in an archive can't be cut. Use Copy.")
        val id = ArchiveAccess.NOTE + UUID.randomUUID()
        val tap = synchronized(this) {
            holds[id] = Hold()
            noting++
            ++taps
        }
        var done = false
        try {
            val next = withContext(Dispatchers.IO) {
                val archives = ArchiveAccess.hold(tabId, id, items.map { it.location })
                Noted(id, cut, items.map { it.bindExternalIdentity() }, folder, tabId, Workspace.state.value.transfer, archives = archives)
            }
            synchronized(this) {
                if (tap == taps) { // else a later Copy or Cut was faster
                    replace(next)
                    turn++
                    done = true
                }
            }
            return next
        } finally {
            synchronized(this) {
                if (!done) letGo(id)
                noting--
                // A cut that failed meanwhile comes back only if nothing newer was noted.
                for ((job, flight) in flights.toList()) settle(job, flight)
            }
        }
    }

    /** Forgets the noted items. Jobs that were already started go on. */
    @Synchronized fun drop() {
        taps++
        turn++
        replace(null)
    }

    /** Forgets the note [id] that the user saw. A newer one stays, also while it is still being noted. */
    @Synchronized fun drop(id: String) {
        if (state.value?.id != id) return
        turn++
        replace(null)
    }

    /** Changes the options for the note [id], if it still waits, not the saved defaults. */
    @Synchronized fun setOptions(id: String, options: TransferDefaults) {
        state.value = state.value?.let { if (it.id == id) it.copy(options = options) else it }
    }

    private fun replace(next: Noted?) {
        val old = state.value
        state.value = next
        if (old != null && old.id != next?.id) letGo(old.id)
    }

    private fun letGo(id: String) {
        val hold = holds[id] ?: return
        hold.dropped = true
        releaseUnused(id, hold)
    }

    private fun releaseUnused(id: String, hold: Hold) {
        if (!hold.dropped || hold.users > 0) return
        holds.remove(id)
        cleanup.launch { ArchiveAccess.release(id) }
    }

    /** Keeps the archives of [note] readable during [block], also if the note is dropped meanwhile. */
    private suspend fun <T> using(note: Noted, block: suspend () -> T): T {
        val hold = synchronized(this) {
            if (state.value?.id != note.id) refuse("These items are no longer waiting to be pasted.")
            holds.getValue(note.id).also { it.users++ }
        }
        try {
            return withContext(Dispatchers.IO) { block() }
        } finally {
            synchronized(this) {
                hold.users--
                releaseUnused(note.id, hold)
            }
        }
    }

    /** Reads every item of [note] again. Changes nothing, and the items stay noted. */
    suspend fun check(note: Noted): PasteCheck = using(note) {
        // An archive replaced during the check would give its items two versions.
        try { compare(note) } catch (_: ArchiveReplaced) {
            try { compare(note) } catch (e: ArchiveReplaced) { throw e.failure ?: FsException(FsError.INVALID, "${e.archive.name} changed. Choose Paste again.") }
        }
    }

    private class ArchiveReplaced(val archive: Location, val failure: FsException? = null) : Exception()

    private suspend fun compare(note: Noted): PasteCheck {
        val unchanged = ArrayList<Entry>()
        val changed = ArrayList<Entry>()
        val gone = ArrayList<Entry>()
        val unreadable = ArrayList<PasteCheck.Unreadable>()
        val accepted = ArrayList<Entry>()
        val archives = HashMap<Location, String>()
        fun oneVersion(versions: Map<Location, String>) {
            for ((at, version) in versions) if (archives.getOrPut(at) { version } != version) throw ArchiveReplaced(at)
        }
        // A server that doesn't answer is asked once, not once for each item.
        val silent = HashMap<String, String>()
        for (item in note.items) {
            currentCoroutineContext().ensureActive()
            val origin = item.location.remoteOrigin()
            val known = if (origin != null && !matches(origin)) UNAVAILABLE else origin?.let { silent[it.connectionId] }
            if (known != null) {
                unreadable.add(PasteCheck.Unreadable(item, known))
                continue
            }
            try {
                val versions = ArchiveAccess.versions(note.id, item.location)
                oneVersion(versions)
                val now = ArchivePasswords.withJob(note.id) { FileSystems.of(item.location).stat(item.location) }
                // Bound once. A second look could find another file.
                val bound = now.bindExternalIdentity()
                // A folder's own size and time change with its contents. That matters only before a move.
                val same = item.matchesBound(if (item.inode == null) now else bound, childrenChanged = !note.cut) && versions.all { (at, version) -> note.archives[at] == version }
                (if (same) unchanged else changed).add(bound)
                accepted.add(bound)
            } catch (e: FsException) {
                if (e.error == FsError.CANCELLED) throw e
                if (isGone(note, item, e)) gone.add(item) else {
                    unreadable.add(PasteCheck.Unreadable(item, e.userMessage))
                    if (origin != null && e.error == FsError.DISCONNECTED) silent[origin.connectionId] = e.userMessage
                }
            }
        }
        // The items were read after their archive's version was. Each archive is asked once more, not for each item.
        for (item in note.items.distinctBy { (it.location as? Location.Archive)?.container }) {
            val container = (item.location as? Location.Archive)?.container ?: continue
            if (container !in archives) continue
            try { oneVersion(ArchiveAccess.versions(note.id, item.location)) } catch (e: FsException) {
                throw if (e.error == FsError.CANCELLED) e else ArchiveReplaced(container, e)
            }
        }
        return PasteCheck(note, unchanged, changed, gone, unreadable, accepted, archives)
    }

    /** Only a readable folder without the item proves that it is gone. An unmounted card has neither. */
    private suspend fun isGone(note: Noted, item: Entry, failure: FsException): Boolean {
        val at = item.location
        return try {
            when {
                at is Location.Document -> {
                    if (failure.error != FsError.NOT_FOUND && failure.error != FsError.ACCESS_DENIED) return false
                    // A deleted document can fail its provider's access check instead.
                    val listing = FileSystems.of(note.folder).list(note.folder)
                    listing.complete && listing.entries.none { it.location == at }
                }
                failure.error != FsError.NOT_FOUND -> false
                at is Location.Archive -> ArchivePasswords.withJob(note.id) {
                    // The archive itself, or a member that a changed archive no longer has.
                    val fs = FileSystems.of(at.container)
                    val parent = fs.parent(at.container)
                    if (parent != null) FileSystems.of(parent).stat(parent)
                    true
                }
                else -> {
                    val fs = FileSystems.of(at)
                    fs.parent(at)?.let { fs.stat(it).isDirectory } ?: false
                }
            }
        } catch (_: FsException) {
            false
        }
    }

    /**
     * Starts one job for the items that [check] found. Cut items are used up when
     * the queue has taken the job. Throws with the reason if nothing was started. Then they stay noted.
     */
    suspend fun paste(check: PasteCheck, dest: Location): Pasted {
        val note = check.noted
        if (check.accepted.isEmpty()) refuse("There is nothing left to paste.")
        return using(note) {
            if (note.cut) synchronized(this) {
                if (!cutting.add(note.id)) refuse("These items are already being pasted.")
            }
            try {
                Pasted(start(check, dest), check.unreadable)
            } finally {
                if (note.cut) synchronized(this) { cutting.remove(note.id) }
            }
        }
    }

    private suspend fun start(check: PasteCheck, dest: Location): String {
        val note = check.noted
        pasteProblem(note, dest, FileSystems.of(dest).capabilities(dest), matches)?.let(::refuse)
        val folder = ArchivePasswords.withJob(note.id) { Operations.checkDestination(check.accepted, dest, newNames = !note.cut) }.bindExternalIdentity()
        val options = synchronized(this) {
            val now = state.value?.takeIf { it.id == note.id } ?: refuse("These items are no longer waiting to be pasted.")
            now.options.run { Operations.TransferOptions(verify, keepTimes, keepPermissions) }
        }
        val accepted = Accepted(check.accepted, note.id, check.archives, folder) { id, submit -> submitting(check, id, submit) }
        return if (note.cut) Operations.move(accepted, dest, options) else Operations.copy(accepted, dest, options)
    }

    /** The job can start, and even end, before the queue's answer arrives here. */
    private suspend fun submitting(check: PasteCheck, id: String, submit: suspend () -> String): String = withContext(NonCancellable) {
        val note = check.noted
        synchronized(this@NotedItems) {
            // A last look: once the job is submitted, dropping the items can't stop it.
            if (state.value?.id != note.id) refuse("These items are no longer waiting to be pasted.")
            if (note.cut) flights[id] = Flight(check.leftToPaste())
        }
        try {
            submit()
        } catch (e: Throwable) {
            synchronized(this@NotedItems) { flights.remove(id) }
            throw e
        }
        synchronized(this@NotedItems) {
            val now = state.value
            val flight = flights[id]
            if (flight == null) {
                if (now?.id == note.id) state.value = now.copy(pastes = now.pastes + 1)
            } else {
                // Something newer that was noted during the submission stays, also if the move fails.
                flight.turn = if (now?.id == note.id) turn else -1
                if (now?.id == note.id) {
                    flight.back = flight.back.copy(options = now.options)
                    replace(null)
                }
                settle(id, flight)
            }
        }
        id
    }

    /** Called by the queue when no worker of the job is left. */
    @Synchronized internal fun jobEnded(id: String, changedNothing: Boolean) {
        val flight = flights[id] ?: return
        flight.changedNothing = changedNothing
        settle(id, flight)
    }

    private fun settle(id: String, flight: Flight) {
        val since = flight.turn ?: return
        val changedNothing = flight.changedNothing ?: return
        if (noting > 0) return // decided when that has ended
        flights.remove(id)
        if (!changedNothing || since != turn || state.value != null) return
        // A new ID, so that an old check can't paste it.
        val back = flight.back.copy(id = ArchiveAccess.NOTE + UUID.randomUUID())
        holds[back.id] = Hold()
        state.value = back
    }

    /** What to note again after a move that changed nothing: all but the items that are gone. */
    private fun PasteCheck.leftToPaste(): Noted {
        val now = accepted.associateBy { it.location }
        val left = unreadable.mapTo(HashSet()) { it.entry.location }
        return noted.copy(items = noted.items.mapNotNull { now[it.location] ?: it.takeIf { item -> item.location in left } })
    }
}
