// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.LocalFileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.sameValidator
import dev.muntedcrocodile.filexplorer.fs.strongEntityTag
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.ProtocolSession
import dev.muntedcrocodile.filexplorer.remote.RemotePaths
import java.io.InputStream
import org.json.JSONObject

internal fun Entry.receipt(): JSONObject = JSONObject().put("location", location.toJson()).put("name", name)
    .put("type", type.name).put("device", device).put("inode", inode).put("etag", etag)
    .put("modified", modified).put("size", size).put("target", linkTarget)

internal fun JSONObject.location() = Location.fromJson(getJSONObject("location"))

private fun JSONObject.number(key: String) = (opt(key) as? Number)?.toLong()

/** ADR-0013 validator equivalence between a receipt and a later look. */
internal fun JSONObject.sameValidatorAs(e: Entry): Boolean =
    sameValidator(optString("etag").takeIf { has("etag") }, number("size"), number("modified"), e.etag, e.size, e.modified)

internal fun JSONObject.identifies(e: Entry, moved: Boolean = false, writing: Boolean = false): Boolean {
    if (getString("type") != e.type.name) return false
    if (!moved && (location() != e.location || getString("name") != e.name)) return false
    return when {
        has("inode") && has("device") -> e.inode == getLong("inode") && e.device == getLong("device")
        e.location is Location.Document -> !moved
        writing -> false
        else -> strongEntityTag(optString("etag")) != null && sameValidatorAs(e)
    }
}

internal fun JSONObject.matches(e: Entry, moved: Boolean = false): Boolean =
    identifies(e, moved) && number("size") == e.size && number("modified") == e.modified &&
        sameValidatorAs(e) && opt("target") == e.linkTarget

internal fun conflict(message: String): Nothing = throw FsException(FsError.EXISTS, message)

/**
 * Directory receipts are relative to the selected destination. Rewalk the actual hierarchy
 * for each mutation, including after conflicts and restarts. SAF child lookups check membership
 * by document ID. Android local mutations use a pinned parent descriptor, never a reopened path.
 * Remote sessions expose no directory handle. A client with write access could swap a checked
 * directory between requests (ADR 0013), so remote links are never materialised.
 *
 * On servers and document providers each folder in that walk costs a request. There the walk is made
 * once before each change, and [at] and [look] serve the steps in between, which change nothing.
 */
internal class ArchiveDestination(private val root: Location, private val ctx: JobContext) {
    private val changes = ctx as? ChangedSaves ?: (ctx as? PauseWatch)?.changes
    val fs: FileSystem = FileSystems.of(root)
    private val pins = ctx.state.optJSONObject("directories") ?: JSONObject().also { ctx.state.put("directories", it) }

    init {
        val current = verifyRoot()
        if (!pins.has("")) {
            if (ctx.state.has("root") || ctx.state.has("pending") || ctx.state.has("temp") || ctx.state.has("renamed")) {
                conflict("Cannot verify an earlier archive job's destination. Check the output before restarting.")
            }
            pin("", current, false)
        }
    }

    private fun verifyRoot(): Entry {
        var at: Location? = root
        val chain = ArrayList<Location>()
        while (at != null) {
            if (chain.size > 256) conflict("Destination is too deep")
            chain.add(at)
            if (at is Location.Document) break
            if (at.name == ".." || at.name == ".") conflict("Invalid destination")
            at = fs.parent(at)
        }
        return chain.asReversed().map { component ->
            fs.stat(component).also {
                if (it.type != EntryType.DIRECTORY) conflict("Destination goes through a link or file: " + component.display)
            }
        }.last()
    }

    /** Rewalk on the same session as each move, rollback or backup deletion. */
    fun rewalk(session: ProtocolSession, parent: Location.Remote) {
        var path = "/"
        fun verify() {
            if (session.stat(path).type != EntryType.DIRECTORY) conflict("Remote destination changed: " + path)
        }
        verify()
        for (name in parent.path.split('/').filter { it.isNotEmpty() }) {
            checkName(name)
            path = RemotePaths.join(path, name)
            verify()
        }
    }

    private fun pin(rel: String, entry: Entry, created: Boolean) {
        if (entry.type != EntryType.DIRECTORY ||
            (entry.location is Location.Local && (entry.inode == null || entry.device == null))) {
            throw FsException(FsError.UNSUPPORTED, "Cannot verify destination directory " + entry.name)
        }
        val receipt = entry.receipt().put("created", created)
        if (changes != null) changes.put("directories", rel, receipt) else pins.put(rel, receipt)
        ctx.saveState()
    }

    fun created(rel: String) = pins.getJSONObject(rel).getBoolean("created")

    private fun verify(rel: String, entry: Entry): Location {
        val pin = pins.optJSONObject(rel) ?: conflict("Missing directory receipt for " + rel)
        if (entry.type != EntryType.DIRECTORY || pin.location() != entry.location ||
            (entry.location !is Location.Remote && !pin.identifies(entry))) conflict("Destination directory changed: " + entry.name)
        return entry.location
    }

    fun directory(rel: String): Location {
        var dir = verify("", verifyRoot())
        var path = ""
        if (rel.isNotEmpty()) for (name in rel.split('/')) {
            checkName(name)
            path = childPath(path, name)
            dir = verify(path, fs.stat(fs.child(dir, name)))
        }
        return dir
    }

    /**
     * The pinned folder, for a step that changes nothing itself. A folder swapped since the last walk
     * is found by the walk before the next change. Local storage is always walked.
     */
    fun at(rel: String): Location {
        if (root is Location.Local) return directory(rel)
        return (pins.optJSONObject(rel) ?: conflict("Missing directory receipt for " + rel)).location()
    }

    /** As [existing], in the folder from [at]. A decision based on it needs a walk before it takes effect. */
    fun look(parent: String, name: String): Entry? {
        checkName(name)
        return entry(at(parent), name)
    }

    fun knows(rel: String) = pins.has(rel)

    /** [onCreated] runs right after this made the folder, before anything else is asked about it. */
    fun ensure(rel: String, create: Boolean = true, exclusive: Boolean = false, onCreated: () -> Unit = {}): Location {
        if (pins.has(rel)) return directory(rel)
        val parent = ArchivePaths.parentOf(rel).orEmpty()
        val name = ArchivePaths.nameOf(rel)
        checkName(name)
        val dir = ensure(parent, create)
        val existing = entry(dir, name)
        if (existing != null && existing.type != EntryType.DIRECTORY) {
            throw FsException(FsError.NOT_DIRECTORY, "Cannot extract through a link or file: " + rel)
        }
        if (existing != null && exclusive) conflict("Directory already exists: " + name)
        if (existing == null && !create) conflict("Link target changed: " + rel)
        val made = if (existing == null) mutate(parent) { fs.createDirectory(it, name) }.also { onCreated() } else null
        val current = fs.stat(fs.child(at(parent), name))
        if (made is Location.Document && made != current.location) conflict("Provider changed the destination directory")
        if (existing != null && existing.location !is Location.Remote && !existing.receipt().identifies(current)) {
            conflict("Directory changed: " + rel)
        }
        pin(rel, current, existing == null)
        return at(rel)
    }

    fun existing(parent: String, name: String): Entry? {
        checkName(name)
        return entry(directory(parent), name)
    }

    /** Not following links. Null when there is none. */
    private fun entry(dir: Location, name: String): Entry? = try {
        fs.stat(fs.child(dir, name))
    } catch (e: FsException) {
        if (e.error == FsError.NOT_FOUND) null else throw e
    }

    /** "name (1).ext", "name (2).ext", ... — the first name not present in [dir]. Keeps ".tar.gz" in one piece, and dotfiles whole. */
    fun freeName(dir: Location, name: String): String {
        val dot = name.lastIndexOf('.')
        val base = if (ArchiveFormat.byName(name) != null) ArchiveFormat.baseName(name)
            else if (dot <= 0 || dot == name.length - 1) name else name.substring(0, dot)
        return (1..9999).asSequence().map { "$base ($it)${name.substring(base.length)}" }.firstOrNull { entry(dir, it) == null }
            ?: throw FsException(FsError.EXISTS, "No free name for $name")
    }

    private fun checkName(name: String) {
        validateName(name)
        if (root is Location.Remote && '\\' in name) {
            throw FsException(FsError.INVALID, "A remote name cannot contain a backslash")
        }
    }

    /**
     * The returned location from a local mutation is fd-relative and must not escape this block.
     * A [block] that calls [rewalk] on its own session before each change needs no walk here.
     */
    fun <T> mutate(parent: String, rewalks: Boolean = false, block: (Location) -> T): T {
        val dir = if (rewalks) at(parent) else directory(parent)
        if (fs !== LocalFileSystem || dir !is Location.Local) return block(dir)
        return pinned(dir, pins.getJSONObject(parent), directory = true, block = block)
    }

    /** Open the already identified regular file for publication verification. */
    fun readBack(entry: Entry): InputStream {
        val location = entry.location
        return if (fs === LocalFileSystem && location is Location.Local) {
            pinned(location, entry.receipt(), directory = false) { fs.openInput(it) }
        } else fs.openInput(location)
    }

    private fun <T> pinned(loc: Location.Local, expected: JSONObject, directory: Boolean, block: (Location) -> T): T {
        val flags = OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
        val fd = Os.open(loc.path, flags, 0)
        try {
            val stat = Os.fstat(fd)
            if (directory && !OsConstants.S_ISDIR(stat.st_mode)) conflict("Expected a directory")
            if (!directory && !OsConstants.S_ISREG(stat.st_mode)) conflict("Expected a regular file")
            if (stat.st_dev != expected.getLong("device") || stat.st_ino != expected.getLong("inode")) {
                conflict("Destination changed: " + loc.name)
            }
            return ParcelFileDescriptor.dup(fd).use { block(Location.Local("/proc/self/fd/" + it.fd)) }
        } finally {
            Os.close(fd)
        }
    }

    fun metadata(parent: String, expected: Entry, modified: Long?, mode: Int?) {
        val caps = fs.capabilities(at(parent))
        fun apply(change: (Location) -> Unit) {
            val current = existing(parent, expected.name) ?: conflict("Missing " + expected.name)
            if (expected.type != current.type || (current.location !is Location.Remote && !expected.receipt().identifies(current))) {
                conflict("Entry changed: " + expected.name)
            }
            if (fs === LocalFileSystem && current.location is Location.Local) {
                pinned(current.location, expected.receipt(), current.isDirectory, change)
            } else change(current.location)
        }
        if (mode != null && caps.chmod) apply {
            val keep = if (expected.isDirectory) 0x1c0 else 0x180
            fs.setMode(it, (mode and 0x1ff) or keep)
        }
        if (modified != null && modified > 0 && caps.setModified) apply { fs.setModified(it, modified) }
    }
}

internal fun childPath(parent: String, name: String) = if (parent.isEmpty()) name else parent + "/" + name
