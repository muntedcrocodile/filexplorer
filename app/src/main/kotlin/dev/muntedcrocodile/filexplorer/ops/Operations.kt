// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.LocalFileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Registers the core file-operation job kinds and offers helpers to submit them. */
object Operations {
    fun register() {
        JobManager.register(TransferJob)
        JobManager.register(DeleteJob)
        JobManager.register(ChecksumJob)
    }

    data class TransferOptions(val verify: Boolean = false, val preserveTime: Boolean = true, val preserveMode: Boolean = true)

    suspend fun copy(sources: List<Location>, dest: Location, options: TransferOptions = TransferOptions()) =
        submitTransfer(sources, dest, false, options)

    suspend fun move(sources: List<Location>, dest: Location, options: TransferOptions = TransferOptions()) =
        submitTransfer(sources, dest, true, options)

    private suspend fun submitTransfer(sources: List<Location>, dest: Location, move: Boolean, o: TransferOptions): String {
        val title = (if (move) "Move " else "Copy ") + describe(sources) + " → " + dest.display
        return JobManager.submit(TransferJob.kind, title, JSONObject()
            .put("sources", JSONArray(sources.map { it.toJson() })).put("dest", dest.toJson()).put("move", move)
            .put("verify", o.verify).put("preserveTime", o.preserveTime).put("preserveMode", o.preserveMode))
    }

    suspend fun delete(targets: List<Location>) = JobManager.submit(DeleteJob.kind, "Delete " + describe(targets),
        JSONObject().put("targets", JSONArray(targets.map { it.toJson() })))

    suspend fun checksum(targets: List<Location>, algorithm: String) = JobManager.submit(ChecksumJob.kind,
        "$algorithm of " + describe(targets),
        JSONObject().put("targets", JSONArray(targets.map { it.toJson() })).put("algorithm", algorithm))

    fun describe(items: List<Location>) = if (items.size == 1) "\"${items[0].name}\"" else "${items.size} items"

    internal fun locations(a: JSONArray) = (0 until a.length()).map { Location.fromJson(a.getJSONObject(it)) }

    /** Recursive walk without following symbolic links. Directories are emitted before their children. */
    fun walk(root: Location, visit: (Location, Entry, String) -> Unit) {
        val fs = FileSystems.of(root)
        val rootEntry = fs.stat(root)
        fun rec(loc: Location, e: Entry, rel: String, depth: Int) {
            visit(loc, e, rel)
            if (e.type == EntryType.DIRECTORY && depth < 512) {
                val listing = fs.list(loc)
                if (!listing.complete) throw FsException(FsError.IO, "Incomplete listing. Kept ${e.name}")
                for (child in listing.entries) rec(child.location, child, "$rel/${child.name}", depth + 1)
            }
        }
        rec(root, rootEntry, rootEntry.name, 0)
    }

    /** "name (1).ext" style alternative that does not exist in [dir]. */
    fun uniqueName(fs: FileSystem, dir: Location, name: String): String {
        val existing = runCatching { fs.list(dir).entries.map { it.name }.toSet() }.getOrDefault(emptySet())
        if (name !in existing) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot); val ext = name.substring(dot)
        for (i in 1..9999) { val candidate = "$base ($i)$ext"; if (candidate !in existing) return candidate }
        throw FsException(FsError.EXISTS, "No free name for $name")
    }

    fun findChild(fs: FileSystem, dir: Location, name: String): Entry? =
        runCatching { fs.list(dir).entries.firstOrNull { it.name == name } }.getOrNull()
}

/**
 * Copy or move. Moves on one backend use a native rename; otherwise bytes are copied,
 * and for moves the destination is read back and compared by SHA-256 before the source
 * is deleted. A source that changes during the copy is kept. Links are copied as links.
 */
object TransferJob : JobKind {
    override val kind = "ops.transfer"

    private class Item(val src: Location, val entry: Entry, val rel: String)

    private enum class Outcome(val result: ItemOutcome) {
        DONE(ItemOutcome.DONE), SKIPPED(ItemOutcome.SKIPPED), FAILED(ItemOutcome.FAILED), CHANGED(ItemOutcome.FAILED)
    }

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        val sources = Operations.locations(spec.getJSONArray("sources"))
        val dest = Location.fromJson(spec.getJSONObject("dest"))
        val move = spec.getBoolean("move")
        val verify = spec.optBoolean("verify")
        val preserveTime = spec.optBoolean("preserveTime", true)
        val preserveMode = spec.optBoolean("preserveMode", true)
        val destFs = FileSystems.of(dest)
        // Damaged recovery data must never be read as "nothing done yet": that would replay and delete.
        if (ctx.state.has("done") && ctx.state.optJSONArray("done") == null ||
            ctx.state.has("outcomes") && ctx.state.optJSONObject("outcomes") == null) {
            throw FsException(FsError.INVALID, "This job's recovery record is damaged. Nothing more was copied or deleted; the sources were kept.")
        }
        // Legacy "done" meant processed, including skips and failures. Never replay or delete those items.
        val legacy = ctx.state.optJSONArray("done") ?: JSONArray()
        val legacyKeys = (0 until legacy.length()).map { legacy.getString(it) }.toSet()
        // Durable skip/failure results: a result is published before its outcome is stored, so a
        // result without an outcome still decides the item (keep its source, never replay it).
        val resultIssues: Set<String> = ctx.previousResults
            .filter { it.outcome == ItemOutcome.SKIPPED || it.outcome == ItemOutcome.FAILED }
            .mapTo(HashSet()) { it.name }
        val outcomes = ctx.state.optJSONObject("outcomes") ?: JSONObject().also { ctx.state.put("outcomes", it) }
        val known = Outcome.values().mapTo(HashSet()) { it.name }
        if (outcomes.keys().asSequence().any { outcomes.opt(it) !is String || outcomes.getString(it) !in known }) {
            throw FsException(FsError.INVALID, "This job's recovery record is damaged. Nothing more was copied or deleted; the sources were kept.")
        }
        // Legacy folders confirmed at the destination: their source folders are kept (reported at the end).
        val legacyFoldersKept = ArrayList<Item>()
        fun processed(key: String) = key in legacyKeys || outcomes.has(key)
        fun record(key: String, outcome: Outcome, message: String?) {
            // A concurrent pause can persist state between these calls. Publish the result first.
            ctx.result(ItemResult(key, outcome.result, message))
            outcomes.put(key, outcome.name)
            ctx.saveState()
        }

        // Refuse to copy a directory into itself.
        for (s in sources) {
            if (s == dest || isInside(dest, s)) throw FsException(FsError.INVALID, "Cannot ${if (move) "move" else "copy"} \"${s.name}\" into itself")
        }

        // Plan.
        val plan = ArrayList<Item>()
        for (s in sources) {
            ctx.checkpoint()
            Operations.walk(s) { loc, e, rel -> plan.add(Item(loc, e, rel)) }
        }
        val totalBytes = plan.filter { it.entry.type == EntryType.FILE }.sumOf { it.entry.size ?: 0L }
        var bytesDone = plan.filter { processed(it.rel) && it.entry.type == EntryType.FILE }.sumOf { it.entry.size ?: 0L }
        var itemsDone = plan.count { processed(it.rel) }
        ctx.progress(bytesDone, totalBytes, itemsDone, plan.size, null)

        // Destination directory for each planned relative directory (after conflict decisions).
        val dirMap = HashMap<String, Location>()
        val skippedRoots = HashSet<String>()
        // Items whose bytes are safely at the destination (used for move source deletion).
        val transferred = HashSet<String>()

        for (item in plan) {
            ctx.checkpoint()
            val parentRel = item.rel.substringBeforeLast('/', "")
            if (skippedRoots.any { item.rel == it || item.rel.startsWith("$it/") }) continue
            val targetDir = if (parentRel.isEmpty()) dest else dirMap[parentRel] ?: continue
            val srcFs = FileSystems.of(item.src)
            ctx.progress(bytesDone, totalBytes, itemsDone, plan.size, item.rel)

            if (item.rel in legacyKeys) {
                // Old successful directory creations had no result. Restore only the parent
                // mapping for pending children, never deletion eligibility for the legacy item.
                if (item.entry.type != EntryType.DIRECTORY) {
                    if (move && item.rel !in resultIssues) ctx.result(ItemResult(item.rel, ItemOutcome.SKIPPED,
                        "Source kept: FileXplorer could not verify the copy made before an app update."))
                    continue
                }
                if (item.rel in resultIssues) continue
                val name = ctx.state.optJSONObject("renamed")?.optString(item.rel)?.takeIf { it.isNotEmpty() } ?: item.entry.name
                val folder = try {
                    destFs.list(targetDir).takeIf { it.complete }?.entries
                        ?.singleOrNull { it.name == name }?.takeIf { it.type == EntryType.DIRECTORY }
                } catch (_: FsException) { null }
                if (folder != null) { dirMap[item.rel] = folder.location; if (move) legacyFoldersKept.add(item) }
                else ctx.result(ItemResult(item.rel, ItemOutcome.FAILED,
                    "Recovery could not confirm this folder. Its items were not copied and the sources were kept."))
                continue
            }

            if (!outcomes.has(item.rel) && item.rel in resultIssues) {
                // Interrupted between publishing a skip/failure and storing its outcome.
                if (item.entry.type == EntryType.DIRECTORY) skippedRoots.add(item.rel)
                continue
            }

            if (outcomes.has(item.rel)) {
                if (outcomes.optString(item.rel) != Outcome.DONE.name) continue
                if (item.entry.type == EntryType.DIRECTORY) {
                    Operations.findChild(destFs, targetDir, item.entry.name)?.let { dirMap[item.rel] = it.location }
                        ?: Operations.findChild(destFs, targetDir, ctx.state.optJSONObject("renamed")?.optString(item.rel) ?: "")?.let { dirMap[item.rel] = it.location }
                }
                transferred.add(item.rel)
                continue
            }

            try {
                // Fast path: same-backend move of a top-level item.
                if (move && parentRel.isEmpty()) {
                    val existing = Operations.findChild(destFs, targetDir, item.entry.name)
                    var name = item.entry.name
                    var proceed = true
                    if (existing != null) {
                        val d = ctx.resolveConflict(existing, name, item.entry)
                        when (d.choice) {
                            ConflictChoice.SKIP -> { record(item.rel, Outcome.SKIPPED, "Already exists at destination"); skippedRoots.add(item.rel); proceed = false }
                            ConflictChoice.KEEP_BOTH -> name = Operations.uniqueName(destFs, targetDir, name)
                            ConflictChoice.REPLACE -> if (!existing.isDirectory || !item.entry.isDirectory) {
                                // Replace a single object: delete it first only for a same-backend rename.
                                if (srcFs === destFs && !existing.isDirectory) { destFs.delete(existing.location) }
                            }
                            ConflictChoice.CANCEL -> return
                        }
                    }
                    if (!proceed) continue
                    if (srcFs === destFs && Operations.findChild(destFs, targetDir, name) == null) {
                        val moved = runCatching { srcFs.move(item.src, targetDir, name) }.getOrElse { if (it is FsException && it.error == FsError.EXISTS) throw it; null }
                        if (moved != null) {
                            record(item.rel, Outcome.DONE, "Moved")
                            skippedRoots.add(item.rel) // children moved with it
                            itemsDone += plan.count { it.rel == item.rel || it.rel.startsWith(item.rel + "/") }
                            bytesDone += plan.filter { (it.rel == item.rel || it.rel.startsWith(item.rel + "/")) && it.entry.type == EntryType.FILE }.sumOf { it.entry.size ?: 0 }
                            continue
                        }
                    }
                    if (name != item.entry.name) ctx.state.put("renamed", (ctx.state.optJSONObject("renamed") ?: JSONObject()).put(item.rel, name))
                }

                val wantedName = ctx.state.optJSONObject("renamed")?.optString(item.rel)?.takeIf { it.isNotEmpty() } ?: item.entry.name
                when (item.entry.type) {
                    EntryType.DIRECTORY -> {
                        val existing = Operations.findChild(destFs, targetDir, wantedName)
                        val dirLoc = if (existing == null) destFs.createDirectory(targetDir, wantedName)
                        else if (existing.isDirectory && existing.type == EntryType.DIRECTORY) {
                            val d = if (parentRel.isEmpty()) ctx.resolveConflict(existing, wantedName, item.entry) else null
                            when (d?.choice) {
                                ConflictChoice.SKIP -> { record(item.rel, Outcome.SKIPPED, "Folder already exists"); skippedRoots.add(item.rel); continue }
                                ConflictChoice.KEEP_BOTH -> {
                                    val n = Operations.uniqueName(destFs, targetDir, wantedName)
                                    ctx.state.put("renamed", (ctx.state.optJSONObject("renamed") ?: JSONObject()).put(item.rel, n))
                                    destFs.createDirectory(targetDir, n)
                                }
                                else -> existing.location // REPLACE on a folder merges into it
                            }
                        } else {
                            val d = ctx.resolveConflict(existing, wantedName, item.entry)
                            when (d.choice) {
                                ConflictChoice.SKIP -> { record(item.rel, Outcome.SKIPPED, "A file with this name exists"); skippedRoots.add(item.rel); continue }
                                ConflictChoice.REPLACE -> { destFs.delete(existing.location); destFs.createDirectory(targetDir, wantedName) }
                                else -> destFs.createDirectory(targetDir, Operations.uniqueName(destFs, targetDir, wantedName))
                            }
                        }
                        dirMap[item.rel] = dirLoc
                        if (preserveMode && item.entry.mode != null && destFs.capabilities(dirLoc).chmod) runCatching { destFs.setMode(dirLoc, item.entry.mode) }
                        record(item.rel, Outcome.DONE, null)
                        transferred.add(item.rel)
                    }
                    EntryType.SYMLINK -> {
                        val target = item.entry.linkTarget ?: throw FsException(FsError.IO, "Cannot read link target")
                        val existing = Operations.findChild(destFs, targetDir, wantedName)
                        var name = wantedName
                        if (existing != null) {
                            val d = ctx.resolveConflict(existing, wantedName, item.entry)
                            when (d.choice) {
                                ConflictChoice.SKIP -> { record(item.rel, Outcome.SKIPPED, "Already exists"); continue }
                                ConflictChoice.REPLACE -> { if (existing.isDirectory && existing.type == EntryType.DIRECTORY) throw FsException(FsError.EXISTS, "A folder with this name exists"); destFs.delete(existing.location) }
                                else -> name = Operations.uniqueName(destFs, targetDir, wantedName)
                            }
                        }
                        if (!destFs.capabilities(targetDir).symlink) throw FsException(FsError.UNSUPPORTED, "The destination cannot store symbolic links (link → $target)")
                        destFs.createSymlink(targetDir, name, target)
                        record(item.rel, Outcome.DONE, "Link copied as link → $target")
                        transferred.add(item.rel)
                    }
                    EntryType.FILE -> {
                        val (outcome, message) = copyFile(item, targetDir, wantedName, srcFs, destFs, ctx, move, verify, preserveTime, preserveMode) { b ->
                            ctx.progress(bytesDone + b, totalBytes, itemsDone, plan.size, item.rel)
                        }
                        bytesDone += item.entry.size ?: 0
                        record(item.rel, outcome, message)
                        if (outcome == Outcome.DONE) transferred.add(item.rel)
                    }
                    else -> {
                        record(item.rel, Outcome.SKIPPED, "Special file (${item.entry.type.name.lowercase().replace('_', ' ')}) not copied")
                    }
                }
            } catch (e: FsException) {
                record(item.rel, Outcome.FAILED, e.userMessage)
                if (item.entry.type == EntryType.DIRECTORY) skippedRoots.add(item.rel)
            }
            itemsDone++
            ctx.progress(bytesDone, totalBytes, itemsDone, plan.size, null)
        }

        // Move: delete sources whose content is safely at the destination, deepest first.
        if (move) {
            // Folders that still hold (or may hold) a kept item are never removed.
            val keptAncestors = HashSet<String>()
            for (item in plan) if (item.rel !in transferred) {
                var rel = item.rel
                while (rel.contains('/')) { rel = rel.substringBeforeLast('/'); keptAncestors.add(rel) }
            }
            for (item in plan.asReversed()) {
                ctx.checkpoint()
                if (item.rel !in transferred) continue
                if (item.rel in keptAncestors) continue
                val srcFs = FileSystems.of(item.src)
                try {
                    if (item.entry.type == EntryType.DIRECTORY) {
                        // Folder deletion can be recursive (SAF), so only a complete, empty listing authorises it.
                        val listing = srcFs.list(item.src)
                        if (listing.complete && listing.entries.isEmpty()) srcFs.delete(item.src)
                        else ctx.result(ItemResult(item.rel, ItemOutcome.FAILED, "Source folder kept: some items were not moved"))
                    } else srcFs.delete(item.src)
                } catch (e: FsException) {
                    if (e.error != FsError.NOT_FOUND) ctx.result(ItemResult(item.rel, ItemOutcome.FAILED, "Copied, but the source could not be removed: ${e.userMessage}"))
                }
            }
        }
        // Reported only at the end, so a restart before this point never reads it as an earlier Skip.
        for (item in legacyFoldersKept) {
            val kept = runCatching { FileSystems.of(item.src).stat(item.src) }.isSuccess
            if (kept) ctx.result(ItemResult(item.rel, ItemOutcome.DONE,
                "Source folder kept: FileXplorer could not verify the copy made before an app update."))
        }
        Workspace.refreshShowing(null)
    }

    private fun isInside(child: Location, parent: Location): Boolean = when {
        child is Location.Local && parent is Location.Local -> child.path.startsWith(parent.path.trimEnd('/') + "/")
        else -> {
            var p: Location? = runCatching { FileSystems.of(child).parent(child) }.getOrNull()
            var n = 0
            var inside = false
            while (p != null && n++ < 256) { if (p == parent) { inside = true; break }; p = runCatching { FileSystems.of(p!!).parent(p!!) }.getOrNull() }
            inside
        }
    }

    private suspend fun copyFile(
        item: Item, targetDir: Location, wantedName: String, srcFs: FileSystem, destFs: FileSystem, ctx: JobContext,
        move: Boolean, verify: Boolean, preserveTime: Boolean, preserveMode: Boolean, onBytes: (Long) -> Unit,
    ): Pair<Outcome, String?> {
        val before = srcFs.stat(item.src)
        var name = wantedName
        var replace: Entry? = null
        Operations.findChild(destFs, targetDir, name)?.let { existing ->
            val d = ctx.resolveConflict(existing, name, before)
            when (d.choice) {
                ConflictChoice.SKIP -> return Outcome.SKIPPED to "Already exists at destination"
                ConflictChoice.KEEP_BOTH -> name = Operations.uniqueName(destFs, targetDir, name)
                ConflictChoice.REPLACE -> {
                    if (existing.type == EntryType.DIRECTORY) throw FsException(FsError.IS_DIRECTORY, "A folder with this name exists")
                    replace = existing
                }
                ConflictChoice.CANCEL -> throw kotlinx.coroutines.CancellationException()
            }
        }
        val crossBackend = srcFs !== destFs
        val mustVerify = verify || (move && crossBackend)
        val digest = if (mustVerify) MessageDigest.getInstance("SHA-256") else null
        val staged = destFs === LocalFileSystem
        val tmpName = ".$name.fxpart-${ctx.id.take(8)}"
        // A previous interrupted attempt may have left a partial file: remove it first.
        if (staged) Operations.findChild(destFs, targetDir, tmpName)?.let { runCatching { destFs.delete(it.location) } }

        val writeTarget: Location = if (staged) destFs.createFile(targetDir, tmpName)
            else replace?.location ?: destFs.createFile(targetDir, name)
        var copied = 0L
        try {
            srcFs.openInput(item.src).use { input ->
                destFs.openOutput(writeTarget).use { output ->
                    copied = Transfer.copy(input, output, ctx, digest, onBytes)
                }
            }
        } catch (e: Throwable) {
            if (staged) runCatching { destFs.delete(writeTarget) }
            throw e
        }
        val after = runCatching { srcFs.stat(item.src) }.getOrNull()
        val notes = ArrayList<String>()
        if (before.size != null && copied != before.size) {
            if (staged) runCatching { destFs.delete(writeTarget) }
            throw FsException(FsError.IO, "Copied $copied bytes but the source reported ${before.size}; ${if (move) "source kept" else "not completed"}")
        }
        val changed = after == null || after.size != before.size || after.modified != before.modified
        if (digest != null) {
            val expected = digest.digest()
            val actual = destFs.openInput(writeTarget).use { Transfer.hash(it, "SHA-256", ctx) }
            if (!expected.contentEquals(actual)) {
                if (staged) runCatching { destFs.delete(writeTarget) }
                throw FsException(FsError.IO, "Destination read-back did not match (SHA-256); ${if (move) "source kept" else "copy removed"}")
            }
            notes.add("SHA-256 verified")
        }
        var final = writeTarget
        if (staged) {
            replace?.let { destFs.delete(it.location) }
            final = destFs.rename(writeTarget, name)
        }
        if (preserveTime && before.modified != null) {
            if (!(destFs.capabilities(final).setModified && destFs.setModified(final, before.modified))) notes.add("modification time not preserved")
        }
        if (preserveMode && before.mode != null) {
            if (destFs.capabilities(final).chmod) runCatching { destFs.setMode(final, before.mode) }.onFailure { notes.add("mode not preserved") }
            else if (srcFs.capabilities(item.src).chmod) notes.add("mode not preserved (destination has no POSIX modes)")
        }
        if (changed) {
            return Outcome.CHANGED to "Source changed while copying; ${if (move) "source kept, " else ""}copy may not match"
        }
        return Outcome.DONE to notes.joinToString("; ").ifEmpty { null }
    }
}

/** Recursive permanent delete without following links; deepest entries first. */
object DeleteJob : JobKind {
    override val kind = "ops.delete"

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        val targets = Operations.locations(spec.getJSONArray("targets"))
        val plan = ArrayList<Pair<Location, String>>()
        for (t in targets) {
            ctx.checkpoint()
            try { Operations.walk(t) { loc, _, rel -> plan.add(loc to rel) } }
            catch (e: FsException) { if (e.error != FsError.NOT_FOUND) ctx.result(ItemResult(t.name, ItemOutcome.FAILED, e.userMessage)) }
        }
        var done = 0
        val failedPrefixes = ArrayList<String>()
        for ((loc, rel) in plan.asReversed()) {
            ctx.checkpoint()
            ctx.progress(0, null, done, plan.size, rel)
            if (failedPrefixes.any { it.startsWith("$rel/") }) {
                ctx.result(ItemResult(rel, ItemOutcome.SKIPPED, "Kept because something inside could not be deleted")); failedPrefixes.add(rel); done++; continue
            }
            try {
                FileSystems.of(loc).delete(loc)
            } catch (e: FsException) {
                if (e.error != FsError.NOT_FOUND) { ctx.result(ItemResult(rel, ItemOutcome.FAILED, e.userMessage)); failedPrefixes.add(rel) }
            }
            done++
        }
        ctx.progress(0, null, done, plan.size, null)
        if (failedPrefixes.isEmpty()) ctx.result(ItemResult(Operations.describe(targets), ItemOutcome.DONE, "Deleted ${plan.size} item(s)"))
        Workspace.refreshShowing(null)
    }
}

object ChecksumJob : JobKind {
    override val kind = "ops.checksum"

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        val targets = Operations.locations(spec.getJSONArray("targets"))
        val algorithm = spec.getString("algorithm")
        val already = ctx.previousResults.map { it.name }.toSet()
        val total = targets.sumOf { runCatching { FileSystems.of(it).stat(it).size ?: 0 }.getOrDefault(0) }
        var base = 0L
        for ((i, t) in targets.withIndex()) {
            ctx.checkpoint()
            if (t.display in already) continue
            try {
                val fs = FileSystems.of(t)
                val e = fs.stat(t)
                if (e.isDirectory) { ctx.result(ItemResult(t.display, ItemOutcome.SKIPPED, "Folder")); continue }
                val hash = fs.openInput(t).use { Transfer.hash(it, algorithm, ctx) { b -> ctx.progress(base + b, total, i, targets.size, t.name) } }
                base += e.size ?: 0
                ctx.result(ItemResult(t.display, ItemOutcome.DONE, "$algorithm ${Transfer.hex(hash)}"))
                ctx.progress(base, total, i + 1, targets.size, null)
            } catch (e: FsException) {
                ctx.result(ItemResult(t.display, ItemOutcome.FAILED, e.userMessage))
            }
        }
    }
}
