// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import java.io.IOException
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

    fun copy(sources: List<Location>, dest: Location, options: TransferOptions = TransferOptions()) =
        submitTransfer(sources, dest, false, options)

    fun move(sources: List<Location>, dest: Location, options: TransferOptions = TransferOptions()) =
        submitTransfer(sources, dest, true, options)

    private fun submitTransfer(sources: List<Location>, dest: Location, move: Boolean, o: TransferOptions): String {
        val title = (if (move) "Move " else "Copy ") + describe(sources) + " → " + dest.display
        return JobManager.submit(TransferJob.kind, title, JSONObject()
            .put("sources", JSONArray(sources.map { it.toJson() })).put("dest", dest.toJson()).put("move", move)
            .put("verify", o.verify).put("preserveTime", o.preserveTime).put("preserveMode", o.preserveMode))
    }

    /** The scope is frozen before confirmation, even if admission to the worker is delayed. */
    suspend fun prepareDelete(items: List<Entry>): JSONObject {
        val targets = items.map { it.location }
        val spec = JSONObject().put("targets", JSONArray(targets.map { it.toJson() }))
        val plan = plan(targets, items) {
            currentCoroutineContext().ensureActive()
        }
        return spec.put("plan", plan)
    }

    fun delete(confirmed: JSONObject) = JobManager.submit(DeleteJob.kind,
        "Delete " + describe(locations(confirmed.getJSONArray("targets"))), confirmed)

    fun checksum(targets: List<Location>, algorithm: String) = JobManager.submit(ChecksumJob.kind,
        "$algorithm of " + describe(targets),
        JSONObject().put("targets", JSONArray(targets.map { it.toJson() })).put("algorithm", algorithm))

    fun describe(items: List<Location>) = if (items.size == 1) "\"${items[0].name}\"" else "${items.size} items"

    internal fun locations(a: JSONArray) = (0 until a.length()).map { Location.fromJson(a.getJSONObject(it)) }

    suspend fun checkDestination(
        items: List<Entry>, dest: Location,
        checkpoint: suspend () -> Unit = { currentCoroutineContext().ensureActive() },
    ): Entry {
        val fs = FileSystems.of(dest)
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
            val parent = FileSystems.of(item.location).parent(item.location)
            if (parent != null && aliases(FileSystems.of(parent).stat(parent), directory)) invalid(ALIAS)
            if (child(fs, dest, item.name)?.let { aliases(item, it) } == true) invalid(ALIAS)
        }
        return directory
    }
}

private const val ALIAS = "Source and destination refer to the same item. Choose a different folder."
private fun invalid(message: String): Nothing = throw FsException(FsError.INVALID, message)

private fun aliases(a: Entry, b: Entry): Boolean {
    val x = a.location
    val y = b.location
    return x == y ||
        (a.inode != null && a.device != null && a.device == b.device && a.inode == b.inode) ||
        (x is Location.Document && y is Location.Document && x.documentId == y.documentId &&
            x.treeUri.substringBefore("/tree/") == y.treeUri.substringBefore("/tree/")) ||
        (x is Location.Remote && y is Location.Remote && x.path == y.path &&
            x.connectionId == y.connectionId)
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
    .put("device", device).put("inode", inode).put("changed", changed).put("etag", etag)
    .put("target", linkTarget).put("links", links).put("uid", uid).put("gid", gid)

private fun JSONObject.entry(): Entry {
    fun number(k: String) = if (has(k)) getLong(k) else null
    return Entry(Location.fromJson(getJSONObject("location")), getString("name"), EntryType.valueOf(getString("type")),
        number("size"), number("modified"), number("mode")?.toInt(), links = number("links"),
        uid = number("uid")?.toInt(), gid = number("gid")?.toInt(), linkTarget = opt("target") as? String,
        device = number("device"), inode = number("inode"), changed = number("changed"), etag = opt("etag") as? String)
}

private fun Entry.matches(now: Entry, childrenChanged: Boolean = false): Boolean {
    if (type != now.type || location != now.location || name != now.name ||
        device != now.device || inode != now.inode) return false
    if (childrenChanged && type == EntryType.DIRECTORY) return true
    return size == now.size && modified == now.modified && changed == now.changed &&
        etag == now.etag && linkTarget == now.linkTarget && mode == now.mode
}

private fun Entry.recheck(childrenChanged: Boolean = false) {
    if (!matches(FileSystems.of(location).stat(location), childrenChanged)) invalid("Item changed. Kept $name")
}

private fun Entry.contents(): List<Entry> {
    if (type != EntryType.DIRECTORY) invalid("Expected a folder")
    val listing = FileSystems.of(location).list(location)
    if (!listing.complete) invalid("Incomplete listing. Kept $name")
    return listing.entries
}

/** Preorder, with each item anchored to a parent index and an immutable source observation. */
private suspend fun plan(roots: List<Location>, selected: List<Entry>? = null, check: suspend () -> Unit): JSONArray {
    val result = JSONArray()
    val active = LinkedHashMap<Location, Entry>()
    suspend fun visit(location: Location, observed: Entry?, parent: Int, depth: Int) {
        check()
        if (depth > 512 || location in active) invalid("Folder cycle or path too deep")
        for (ancestor in active.values) ancestor.recheck()
        val entry = FileSystems.of(location).stat(location)
        if (observed != null && !observed.matches(entry)) invalid("Item changed. Kept ${observed.name}")
        val index = result.length()
        result.put(entry.snapshot().put("parent", parent))
        if (entry.type == EntryType.DIRECTORY) {
            check()
            if (active.values.any { aliases(it, entry) }) invalid("Folder cycle")
            active[location] = entry
            for (ancestor in active.values) ancestor.recheck()
            for (child in entry.contents()) visit(child.location, child, index, depth + 1)
        }
        active.remove(location)
    }
    roots.forEachIndexed { i, root -> visit(root, selected?.get(i), -1, 0) }
    return result
}

private class Item(val index: Int, val source: Entry, val parent: Item?) {
    val key = index.toString() // index into the frozen plan, never a display name
    var hasChildren = false
        private set
    init { parent?.hasChildren = true }
    val rel: String = if (parent == null) source.name else "${parent.rel}/${source.name}"
    val fs get() = FileSystems.of(source.location)
    fun checkParents() {
        parent?.let {
            it.checkParents()
            it.source.recheck(childrenChanged = true)
        }
    }
}

private fun JSONArray.items(): List<Item> {
    val items = ArrayList<Item>(length())
    for (i in 0 until length()) {
        val obj = getJSONObject(i)
        items.add(Item(i, obj.entry(), obj.getInt("parent").takeIf { it >= 0 }?.let { items[it] }))
    }
    return items
}

private fun Item.checkRemoval() {
    checkParents()
    if (source.type == EntryType.DIRECTORY) {
        source.recheck(childrenChanged = hasChildren)
        if (source.contents().isNotEmpty()) invalid("Folder is no longer empty. Kept ${source.name}")
    }
    source.recheck(childrenChanged = hasChildren)
}

/** No fresh walk on recovery. An unacknowledged delete may already have succeeded. */
object DeleteJob : JobKind {
    override val kind = "ops.delete"

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        val items = (spec.optJSONArray("plan") ?: invalid("Confirm deletion again. No saved plan.")).items()
        val outcomes = ctx.state.optJSONObject("outcomes") ?: JSONObject().also {
            ctx.state.put("outcomes", it)
            ctx.saveState(listOf("outcomes"))
        }
        val blocked = HashSet<Item>()
        var done = 0
        for (item in items.asReversed()) {
            ctx.checkpoint()
            val key = item.key
            if (!outcomes.has(key)) {
                ctx.progress(0, null, done, items.size, item.rel)
                val result = try {
                    when {
                        item in blocked -> ItemResult(item.rel, ItemOutcome.SKIPPED, "Kept because a child could not be deleted")
                        ctx.state.optString("deleting") == key -> {
                            item.checkParents()
                            if (orMissing { item.fs.stat(item.source.location) } != null)
                                invalid("Deletion was interrupted. Confirm again to delete this item.")
                            ItemResult(item.rel, ItemOutcome.DONE)
                        }
                        else -> {
                            ctx.state.put("deleting", key)
                            ctx.saveState(listOf("deleting"))
                            ctx.checkpoint()
                            item.checkRemoval()
                            item.fs.delete(item.source.location)
                            ItemResult(item.rel, ItemOutcome.DONE)
                        }
                    }
                } catch (e: FsException) {
                    ItemResult(item.rel, ItemOutcome.FAILED, e.userMessage)
                }
                ctx.state.remove("deleting")
                outcomes.put(key, result.outcome.name)
                ctx.commit(result, listOf("deleting"), listOf("outcomes", key))
            }
            if (outcomes.getString(key) != ItemOutcome.DONE.name) item.parent?.let { blocked.add(it) }
            done++
        }
        ctx.progress(0, null, done, items.size, null)
        Workspace.refreshShowing(null)
    }
}

object ChecksumJob : JobKind {
    override val kind = "ops.checksum"

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        val targets = Operations.locations(spec.getJSONArray("targets"))
        val algorithm = spec.getString("algorithm")
        // Actual bytes hashed per index. Legacy journals contain only display names.
        val lengths = ctx.state.optJSONObject("lengths") ?: JSONObject().also { saved ->
            val previous = ctx.previousResults
            for ((i, target) in targets.withIndex()) {
                ctx.checkpoint()
                if (previous.getOrNull(i)?.name != target.display) break
                saved.put(i.toString(), if (previous[i].outcome == ItemOutcome.DONE)
                    try { FileSystems.of(target).stat(target).size ?: 0L } catch (_: FsException) { 0L } else 0L)
            }
            ctx.state.put("lengths", saved)
            ctx.saveState(listOf("lengths"))
        }
        var base = 0L
        val sizes = targets.mapIndexed { i, target ->
            ctx.checkpoint()
            if (lengths.has(i.toString())) lengths.getLong(i.toString()).also { base += it }
            else try { FileSystems.of(target).stat(target).takeUnless { it.isDirectory }?.size ?: 0L }
            catch (_: FsException) { 0L }
        }
        var total = sizes.sum()
        var count = lengths.length()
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
                            ctx.progress(base + bytes, maxOf(total, base + bytes), count, targets.size, t.name)
                        }
                    }
                    ItemResult(t.display, ItemOutcome.DONE, "$algorithm ${Transfer.hex(hash)}")
                }
            } catch (e: FsException) {
                ItemResult(t.display, ItemOutcome.FAILED, e.userMessage)
            } catch (e: IOException) {
                ItemResult(t.display, ItemOutcome.FAILED, e.message)
            }
            total += actual - sizes[i]
            base += actual
            lengths.put(i.toString(), actual)
            ctx.commit(result, listOf("lengths", i.toString()))
            ctx.progress(base, total, ++count, targets.size, null)
        }
        ctx.progress(base, total, count, targets.size, null)
    }
}

object TransferJob : JobKind {
    override val kind = "ops.transfer"

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        val sources = Operations.locations(spec.getJSONArray("sources"))
        val dest = Location.fromJson(spec.getJSONObject("dest"))
        val state = ctx.state
        if (state.has("plan") && !state.has("outcomes")) invalid("Missing transfer outcomes")
        if (state.has("done") && state.optJSONArray("done") == null) invalid("Damaged transfer checkpoint")
        if (state.has("outcomes")) {
            val outcomes = state.optJSONObject("outcomes") ?: invalid("Damaged transfer outcomes")
            outcomes.keys().forEach { key ->
                if (Outcome.entries.none { it.name == outcomes.opt(key) }) invalid("Damaged transfer outcome")
            }
        }
        if (!state.has("plan")) {
            val done = state.optJSONArray("done") ?: JSONArray()
            for (i in 0 until done.length()) if (done.opt(i) !is String) invalid("Damaged transfer checkpoint")
            val excluded = ctx.previousResults
            excluded.forEach { done.put(it.name) }
            if (done.length() > 0) state.put("done", done)
            val plan = plan(sources, check = ctx::checkpoint)
            ctx.checkpoint()
            val items = plan.items()
            val directory = Operations.checkDestination(items.filter { it.parent == null }.map { it.source }, dest, ctx::checkpoint)
            if (items.any { aliases(it.source, directory) }) invalid("Cannot transfer a folder into itself")
            // TD-0 outcomes and earlier done lists lack identity. Carry them as exclusions only.
            state.remove("outcomes")?.let { state.put("legacyOutcomes", it) }
            state.put("plan", plan).put("destination", directory.snapshot())
            state.put("outcomes", JSONObject())
            ctx.saveState()
        }
        TransferRun(spec, ctx, state.getJSONObject("destination").entry()).run()
        Workspace.refreshShowing(null)
    }
}

private enum class Outcome(val result: ItemOutcome) {
    DONE(ItemOutcome.DONE), SKIPPED(ItemOutcome.SKIPPED), FAILED(ItemOutcome.FAILED), CHANGED(ItemOutcome.FAILED)
}

private class TransferRun(
    private val spec: JSONObject,
    private val job: JobContext,
    private val destination: Entry,
) {
    private val move = spec.getBoolean("move")
    private val verify = move || spec.optBoolean("verify")
    private val fs = FileSystems.of(destination.location)
    private val state = job.state
    private val plan = state.getJSONArray("plan").items()
    private val outcomes = state.optJSONObject("outcomes") ?: JSONObject().also { state.put("outcomes", it) }
    private val directories = HashMap<Item, Entry>()
    private val skipped = HashSet<Item>()
    private val issues = HashSet<Item>()
    private val legacy = buildSet<String> {
        state.optJSONArray("done")?.let { for (i in 0 until it.length()) add(it.getString(i)) }
        state.optJSONObject("legacyOutcomes")?.keys()?.forEach { add(it) }
    }
    private val legacyIssues = if (legacy.isEmpty()) emptySet() else job.previousResults
        .filter { it.outcome != ItemOutcome.DONE }.mapTo(HashSet()) { it.name }

    private fun Item.bytes() = if (source.type == EntryType.FILE) source.size ?: 0L else 0L
    private val total = plan.sumOf { it.bytes() }
    private var bytes = 0L
    private var count = 0
    private fun progress(item: Item? = null, copied: Long = 0) =
        job.progress(bytes + copied, total, count, plan.size, item?.rel)

    private fun Item.record(outcome: Outcome, message: String? = null) {
        outcomes.put(key, outcome.name)
        job.commit(ItemResult(rel, outcome.result, message), listOf("outcomes", key), listOf("item$key"))
    }

    private fun Item.receipt(): JSONObject = state.optJSONObject("item$key")
        ?: JSONObject().also { state.put("item$key", it) }

    private fun Item.phase(value: String) {
        receipt().put("phase", value)
        job.saveState(listOf("item$key"))
    }

    private fun targetParent(item: Item): Entry {
        val parent = item.parent
        val entry = if (parent == null) destination else {
            targetParent(parent)
            directories[parent] ?: invalid("Destination folder is unavailable")
        }
        entry.recheck(childrenChanged = true)
        return entry
    }

    suspend fun run() {
        for (item in plan) {
            job.checkpoint()
            progress(item)
            try {
                if (item.parent in skipped) skipped.add(item)
                else if (item.rel in legacy) restoreLegacy(item)
                else if (!outcomes.has(item.key)) transfer(item)
            } catch (e: FsException) {
                item.record(Outcome.FAILED, e.userMessage)
            } catch (e: IOException) {
                item.record(Outcome.FAILED, e.message)
            }
            if (item.source.type == EntryType.DIRECTORY && item !in directories) skipped.add(item)
            count++
            if (outcomes.optString(item.key) == Outcome.DONE.name) bytes += item.bytes()
        }
        progress()
        // Children first, including metadata. Never chmod a folder merged with an existing one.
        for (item in plan.asReversed()) {
            job.checkpoint()
            if (item in directories && item.rel !in legacy && !outcomes.has(item.key)) {
                try {
                    targetParent(item)
                    val dir = directories.getValue(item)
                    dir.recheck(childrenChanged = true)
                    val note = when {
                        item.receipt().has("replace") -> "Merged into existing folder. Its metadata was kept."
                        item in issues -> "Folder metadata left unchanged because some children were not copied"
                        else -> metadata(item, dir)
                    }
                    item.record(Outcome.DONE, note)
                } catch (e: FsException) {
                    item.record(Outcome.FAILED, e.userMessage)
                }
            }
            if (outcomes.optString(item.key) == Outcome.DONE.name) {
                if (move && item !in issues) removeSource(item)
            } else issues.add(item)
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

    private fun restoreLegacy(item: Item) {
        if (outcomes.has(item.key) || item.rel in legacyIssues) return
        if (item.source.type != EntryType.DIRECTORY) {
            if (move) item.record(Outcome.SKIPPED, "Source kept: FileXplorer could not verify the copy made before an app update.")
            return
        }
        val old = state.optJSONObject("legacyOutcomes")?.optString(item.rel)
        if (!old.isNullOrEmpty() && old != Outcome.DONE.name) return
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

    private suspend fun transfer(item: Item) {
        val src = item.source
        val dir = targetParent(item).location
        val receipt = item.receipt()
        if (!receipt.has("name")) {
            item.checkParents()
            if (!src.matches(item.fs.stat(src.location)))
                return item.record(Outcome.CHANGED, "Source changed before copying. Source kept.")
            var name = src.name
            val existing = child(fs, dir, name)
            if (existing != null) {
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
        if (phase == "moving") {
            val moved = child(fs, dir, name)
            if (moved != null) {
                if (!aliases(src, moved) || orMissing { item.fs.stat(src.location) } != null)
                    invalid("Interrupted move. Check both locations.")
                receipt.put("phase", "deleted")
                return item.record(Outcome.DONE, "Moved")
            }
        }
        if (phase == "publishing") {
            val final = child(fs, dir, name)
            val stage = child(fs, dir, receipt.getString("stageName"))
            val backup = receipt.optString("backup").takeIf { it.isNotEmpty() }?.let { child(fs, dir, it) }
            val before = receipt.getJSONObject("stage").entry()
            if (stage == null && backup == null && final != null) {
                if (before.inode != null && !aliases(before, final)) invalid("Destination changed. Source kept.")
                return finish(item, final, recovering = true)
            }
            // Retry only when the complete pre-publication state is still present.
            val unchanged = if (replace == null) final == null else final != null && replace.matches(final)
            if (backup != null || !unchanged || stage == null || !before.matches(stage)) {
                val names = listOfNotNull(name, receipt.getString("stageName"), receipt.opt("backup") as? String)
                invalid("Interrupted publication. Check ${names.joinToString()}. Source kept.")
            }
        }
        if (phase == "published") {
            val final = receipt.getJSONObject("final").entry()
            if (src.type == EntryType.DIRECTORY) {
                final.recheck(childrenChanged = true)
                directories[item] = final
            } else finish(item, final, recovering = true)
            return
        }

        job.checkpoint()
        targetParent(item)
        item.checkParents()
        if (!src.matches(item.fs.stat(src.location)))
            return item.record(Outcome.CHANGED, "Source changed before copying. Source kept.")
        // Only the local backend offers exclusive native moves with a reconcilable inode.
        if (legacy.isEmpty() && (phase.isEmpty() || phase == "moving") && move && item.parent == null && replace == null &&
            src.location is Location.Local && dir is Location.Local && src.inode != null && src.device != null &&
            fs === item.fs && fs.capabilities(dir).nativeMove) {
            item.phase("moving")
            job.checkpoint()
            targetParent(item)
            src.recheck()
            if (fs.move(src.location, dir, name) != null) {
                receipt.put("phase", "deleted")
                return item.record(Outcome.DONE, "Moved")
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
                directories[item] = folder
                receipt.put("final", folder.snapshot())
                item.phase("published")
            }
            EntryType.FILE, EntryType.SYMLINK -> publish(item, dir, name, replace)
            else -> item.record(Outcome.SKIPPED, "Special file not copied")
        }
    }

    private suspend fun publish(item: Item, dir: Location, name: String, replace: Entry?) {
        val src = item.source
        val receipt = item.receipt()
        val caps = fs.capabilities(dir)
        if (!caps.publishNoReplace) invalid("This destination cannot publish safely")
        if (replace != null && (!caps.recoverableReplace || replace.type == EntryType.DIRECTORY))
            invalid("Cannot replace safely here. Choose Keep both.")
        if (src.type == EntryType.SYMLINK && (!caps.symlink || src.linkTarget == null))
            invalid("Cannot preserve this symbolic link")
        var owned: Entry? = null
        var publishing = false
        try {
            val saved = receipt.optJSONObject("stage")?.entry()
            val stage = if (saved != null && orMissing { fs.stat(saved.location) } != null) {
                saved.recheck()
                saved
            } else {
                val temp = ".fx-stage-${UUID.randomUUID()}"
                receipt.remove("stage")
                receipt.put("stageName", temp)
                if (replace != null) receipt.put("backup", ".fx-backup-${UUID.randomUUID()}")
                item.phase("writing")
                job.checkpoint()
                targetParent(item)
                item.checkParents()
                src.recheck()
                val staged = if (src.type == EntryType.SYMLINK) {
                    fs.stat(fs.createSymlink(dir, temp, requireNotNull(src.linkTarget)))
                } else {
                    val dav = dir is Location.Remote && Remote.store.get(dir.connectionId)?.protocol == Protocol.WEBDAV
                    val path = if (dav) fs.child(dir, temp) else fs.createFile(dir, temp).also { owned = fs.stat(it) }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var copied = 0L
                    val worker = currentCoroutineContext()[kotlinx.coroutines.Job]
                    job.checkpoint()
                    targetParent(item)
                    owned?.recheck()
                    item.checkParents()
                    src.recheck()
                    val etag = item.fs.openInput(src.location).use { input ->
                        fs.writeWithReceipt(path) { output ->
                            // The backend's blocking writer calls us synchronously on the IO worker.
                            copied = runBlocking(worker ?: kotlin.coroutines.EmptyCoroutineContext) {
                                Transfer.copy(input, output, job, digest) { progress(item, it) }
                            }
                        }
                    }
                    val result = fs.stat(path)
                    if (etag != null && result.etag != etag) invalid("Staged file changed")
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
            if (src.type == EntryType.FILE && (verify || saved != null || replace != null || dir !is Location.Local))
                verifyBytes(item, stage)
            if (src.type == EntryType.SYMLINK && stage.linkTarget != src.linkTarget) invalid("Link target changed")
            item.phase("verified")
            job.checkpoint()
            item.checkParents()
            if (!src.matches(item.fs.stat(src.location))) return item.record(Outcome.CHANGED, "Source changed while copying. Source kept.")
            item.phase("publishing")
            job.checkpoint()
            targetParent(item)
            stage.recheck()
            publishing = true
            val location = if (replace == null) fs.publishNoReplace(stage.location, name)
                else fs.replaceRecoverably(stage.location, replace, receipt.getString("backup"))
            val final = fs.stat(location)
            receipt.put("final", final.snapshot())
            item.phase("published")
            finish(item, final)
        } finally {
            // Once publication starts, the backend may have consumed the stage or retained a backup.
            // Leave ambiguous names for reconciliation. Never unlink a replacement at the staging path.
            if (!publishing) owned?.let { stage ->
                runCatching {
                    targetParent(item)
                    val now = fs.stat(stage.location)
                    if (stage.matches(now) || (stage.inode != null && aliases(stage, now))) fs.delete(stage.location)
                }
            }
        }
    }

    private suspend fun verifyBytes(item: Item, entry: Entry) {
        job.checkpoint()
        targetParent(item)
        entry.recheck()
        val actual = fs.openInput(entry.location).use { Transfer.hash(it, "SHA-256", job) }
        if (Transfer.hex(actual) != item.receipt().getString("hash")) invalid("SHA-256 read-back did not match. Source kept.")
        entry.recheck()
    }

    private suspend fun finish(item: Item, final: Entry, recovering: Boolean = false) {
        val receipt = item.receipt()
        val src = item.source
        if (final.type != src.type || final.name != receipt.getString("name") || aliases(src, final))
            invalid("Could not confirm the published destination. Source kept.")
        job.checkpoint()
        targetParent(item)
        final.recheck()
        val notes = mutableListOf<String>()
        if (src.type == EntryType.FILE) {
            if (src.size != null && final.size != null && src.size != final.size)
                invalid("Published byte count does not match. Source kept.")
            if (verify || recovering) {
                verifyBytes(item, final)
                notes.add("SHA-256 verified")
            }
            targetParent(item)
            final.recheck()
            metadata(item, final)?.let(notes::add)
        } else {
            if (src.linkTarget != final.linkTarget) invalid("Link target changed")
            notes.add("Link copied as link → ${src.linkTarget}")
        }
        receipt.put("phase", "published").put("final", fs.stat(final.location).snapshot())
        item.record(Outcome.DONE, notes.joinToString("; ").ifEmpty { null })
    }

    private fun metadata(item: Item, target: Entry): String? {
        val src = item.source
        val caps = fs.capabilities(target.location)
        val notes = mutableListOf<String>()
        if (spec.optBoolean("preserveTime", true) && src.modified != null) {
            val ok = try { caps.setModified && fs.setModified(target.location, src.modified) }
                catch (_: FsException) { false }
            if (!ok) notes.add("modification time not preserved")
        }
        if (spec.optBoolean("preserveMode", true) && src.mode != null) {
            if (caps.chmod) {
                try { fs.setMode(target.location, src.mode) } catch (_: FsException) { notes.add("mode not preserved") }
            } else if (item.fs.capabilities(src.location).chmod) notes.add("mode not preserved")
        }
        return notes.joinToString("; ").ifEmpty { null }
    }

    private suspend fun removeSource(item: Item) {
        val receipt = item.receipt()
        val phase = receipt.getString("phase")
        if (phase == "deleted") return
        try {
            if (phase == "deleting") {
                item.checkParents()
                if (orMissing { item.fs.stat(item.source.location) } != null)
                    invalid("Interrupted deletion. The current source was kept.")
            } else {
                val src = item.source
                val final = receipt.getJSONObject("final").entry()
                targetParent(item)
                final.recheck(childrenChanged = true)
                if (src.type == EntryType.FILE) {
                    verifyBytes(item, final)
                    // Some backends expose only coarse timestamps or no validators at all.
                    item.checkParents()
                    src.recheck()
                    val current = item.fs.openInput(src.location).use { Transfer.hash(it, "SHA-256", job) }
                    if (Transfer.hex(current) != receipt.getString("hash")) invalid("Source changed. Original kept.")
                }
                item.phase("deleting")
                job.checkpoint()
                targetParent(item)
                final.recheck(childrenChanged = true)
                item.checkRemoval()
                item.fs.delete(src.location)
            }
            item.phase("deleted")
        } catch (e: FsException) {
            issues.add(item)
            item.record(Outcome.FAILED, "Copied but could not remove the source. ${e.userMessage}")
        } catch (e: IOException) {
            issues.add(item)
            item.record(Outcome.FAILED, "Copied but could not verify removal. ${e.message}")
        }
    }
}
