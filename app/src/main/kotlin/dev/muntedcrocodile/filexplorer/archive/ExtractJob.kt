// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream

/**
 * Extracts an archive (or selected members) into any writable directory.
 *
 * Safety: member names are normalized and absolute or ".." names are skipped; links whose target
 * would leave the destination are skipped; nothing is ever written through a link (a path whose
 * directory component is a link is skipped); device, FIFO and socket members are never created;
 * total expanded bytes and member count are bounded. Files are written under a temporary name and
 * renamed when complete. Progress is kept in the job state so a restarted job continues after the
 * members it already finished.
 */
object ExtractJob : JobKind {
    override val kind = "archive.extract"

    const val DEFAULT_MAX_BYTES = 8L shl 30
    const val DEFAULT_MAX_ENTRIES = 200_000
    /** Individually reported skipped/failed members; further ones are only counted. */
    private const val MAX_REPORTED = 500

    /**
     * Job spec. [archive] is the archive root ([Location.Archive] with path "") or the container file;
     * [members] are archive paths to extract (directories include their contents), null = everything.
     * Selected members are placed in the destination relative to their own parent directory.
     * [newDirectory] creates a directory with that name inside [destination] (a free name is chosen if taken).
     * [passwordRef] comes from [ArchivePasswords.remember]; the password itself is never stored.
     * [allowCopy] records that the user agreed to a local copy of a non-local archive.
     */
    fun spec(
        archive: Location, members: List<String>?, destination: Location, newDirectory: String?,
        passwordRef: String?, maxBytes: Long = DEFAULT_MAX_BYTES, maxEntries: Int = DEFAULT_MAX_ENTRIES,
        allowCopy: Boolean = false,
    ): JSONObject = JSONObject()
        .put("archive", archive.toJson())
        .apply { if (members != null) put("members", JSONArray(members)) }
        .put("destination", destination.toJson())
        .apply { if (newDirectory != null) put("newDirectory", newDirectory) }
        .apply { if (passwordRef != null) put("passwordRef", passwordRef) }
        .put("maxBytes", maxBytes).put("maxEntries", maxEntries).put("allowCopy", allowCopy)

    suspend fun submit(archive: Location, spec: JSONObject): String =
        JobManager.submit(kind, "Extract ${containerOf(archive).name}", spec)

    internal fun containerOf(archive: Location) = if (archive is Location.Archive) archive.container else archive

    private class Skip(val outcome: ItemOutcome, val reason: String) : Exception(reason)

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        val passwordRef = spec.optString("passwordRef").takeIf { it.isNotEmpty() }
        Run(spec, ctx, passwordRef).execute()
    }

    override fun onTerminal(spec: JSONObject) {
        spec.optString("passwordRef").takeIf { it.isNotEmpty() }?.let(ArchivePasswords::forgetRef)
    }

    private class Run(val spec: JSONObject, val ctx: JobContext, passwordRef: String?) {
        val archive = Location.fromJson(spec.getJSONObject("archive"))
        val container = containerOf(archive)
        val selection: List<String>? = spec.optJSONArray("members")?.let { a -> (0 until a.length()).map { a.getString(it) } }
            ?: (archive as? Location.Archive)?.path?.takeIf { it.isNotEmpty() }?.let { listOf(it) }
        val destination = Location.fromJson(spec.getJSONObject("destination"))
        val maxBytes = spec.optLong("maxBytes", DEFAULT_MAX_BYTES)
        val maxEntries = spec.optInt("maxEntries", DEFAULT_MAX_ENTRIES)
        val fs: FileSystem = FileSystems.of(destination)
        val password: CharArray? = if (passwordRef != null) {
            ArchivePasswords.byRef(passwordRef) ?: throw FsException(
                FsError.AUTH, "The archive password is only kept in memory and was lost when the app restarted. Start the extraction again.",
            )
        } else ArchivePasswords.get(container)

        val state = ctx.state
        val dirs = HashMap<String, Location>()
        val hardTargets = HashMap<String, Location>()
        lateinit var root: Location
        lateinit var caps: Capabilities
        var bytes = state.optLong("bytes", 0)
        var entries = state.optInt("entries", 0)
        var extracted = state.optInt("extracted", 0)
        var skipped = state.optInt("skipped", 0)
        var failed = state.optInt("failed", 0)
        var reported = state.optInt("reported", 0)
        var next = state.optInt("next", 0)
        var declaredTotal: Long? = null
        var countTotal: Int? = null
        var lastSave = 0L
        val tempPrefix = ".fxpart-${ctx.id.take(8)}-"

        suspend fun execute() {
            val opened = openArchive()
            val idx = opened.index
            if (idx.anyEncrypted && password == null) {
                throw FsException(FsError.AUTH, "${container.name} is password protected. Start the extraction again and enter the password.")
            }
            selection?.forEach { if (idx.nodes[it] == null) throw FsException(FsError.NOT_FOUND, "$it is not in ${container.name}") }
            precheck(idx)
            caps = fs.capabilities(destination)
            root = prepareRoot()
            restoreState()
            val hardSet = idx.nodes.values.mapNotNullTo(HashSet()) { n -> n.member?.takeIf { it.hardLink }?.linkTarget?.let { ArchivePaths.safeOrNull(it) } }

            ArchiveReader.open(opened.file, idx.format, container, password).use { reader ->
                reader.forEach { m, open ->
                    if (m.ordinal < next) return@forEach
                    ctx.checkpoint()
                    handle(m, open, hardSet)
                    next = m.ordinal + 1
                    save(force = false)
                }
            }
            finishDirectories()
            save(force = true)
            val summary = buildString {
                append("$extracted extracted")
                if (skipped > 0) append(", $skipped skipped")
                if (failed > 0) append(", $failed failed")
                append(" (${formatBytes(bytes)})")
            }
            ctx.result(ItemResult(root.display, if (failed > 0) ItemOutcome.FAILED else ItemOutcome.DONE, summary))
        }

        private suspend fun openArchive(): ArchiveFileSystem.Opened {
            repeat(8) {
                try {
                    return ArchiveFileSystem.open(container, password)
                } catch (e: FsException) {
                    val request = ArchiveErrors.stagingNeeded(e) ?: throw e
                    if (!spec.optBoolean("allowCopy")) throw e
                    ctx.progress(0, request.sizeBytes, 0, null, "Copying ${request.name} to app storage")
                    ArchiveStaging.stage(request) { copied, total ->
                        ctx.progress(copied, total, 0, null, "Copying ${request.name} to app storage")
                    }
                }
            }
            throw FsException(FsError.IO, "Could not prepare ${container.name}")
        }

        private fun selected(path: String): String? {
            val sel = selection ?: return path
            val s = sel.firstOrNull { ArchivePaths.isWithin(path, it) } ?: return null
            val base = ArchivePaths.parentOf(s) ?: return path
            return path.substring(base.length + 1)
        }

        private fun precheck(idx: ArchiveIndex) {
            var count = 0
            var total = 0L
            for (n in idx.nodes.values) {
                if (n.path.isEmpty() || selected(n.path) == null) continue
                count++
                val m = n.member ?: continue
                if (!n.isDir && m.type == EntryType.FILE && !m.hardLink) total += m.size ?: 0
            }
            if (selection == null) count += idx.unsafe.size
            if (idx.truncated && selection == null) count = maxOf(count, idx.memberCount)
            if (count > maxEntries) throw FsException(
                FsError.INVALID, "This archive has $count items, more than the limit of $maxEntries. Raise the limit to extract it.",
            )
            if (total > maxBytes) throw FsException(
                FsError.INVALID, "This archive expands to ${formatBytes(total)}, more than the limit of ${formatBytes(maxBytes)}. Raise the limit to extract it.",
            )
            declaredTotal = total
            countTotal = count
        }

        private fun prepareRoot(): Location {
            state.optJSONObject("root")?.let { return Location.fromJson(it) }
            val name = spec.optString("newDirectory").takeIf { it.isNotEmpty() }
            val dest = fs.stat(destination)
            if (!dest.isDirectory) throw FsException(FsError.NOT_DIRECTORY, "${destination.display} is not a directory")
            val r = if (name == null) destination else {
                val free = if (DestinationOps.existing(fs, destination, name) == null) name else DestinationOps.freeName(fs, destination, name)
                fs.createDirectory(destination, free)
            }
            state.put("root", r.toJson())
            ctx.saveState()
            return r
        }

        private fun restoreState() {
            state.optJSONObject("dirs")?.let { o -> o.keys().forEach { k -> dirs[k] = Location.fromJson(o.getJSONObject(k)) } }
            state.optJSONObject("hard")?.let { o -> o.keys().forEach { k -> hardTargets[k] = Location.fromJson(o.getJSONObject(k)) } }
            if (!state.has("dirs")) state.put("dirs", JSONObject())
            if (!state.has("dirMeta")) state.put("dirMeta", JSONObject())
            if (!state.has("hard")) state.put("hard", JSONObject())
        }

        private fun save(force: Boolean) {
            state.put("bytes", bytes).put("entries", entries).put("extracted", extracted).put("skipped", skipped)
                .put("failed", failed).put("reported", reported).put("next", next)
            val now = System.currentTimeMillis()
            if (force || now - lastSave > 1000) { lastSave = now; ctx.saveState() }
        }

        private fun report(path: String, outcome: ItemOutcome, reason: String) {
            if (outcome == ItemOutcome.FAILED) failed++ else skipped++
            if (reported < MAX_REPORTED) {
                reported++
                ctx.result(ItemResult(path, outcome, reason))
            } else if (reported == MAX_REPORTED) {
                reported++
                ctx.result(ItemResult("…", ItemOutcome.SKIPPED, "Further skipped or failed items are counted in the summary only"))
            }
        }

        private fun progress(current: String?) = ctx.progress(bytes, declaredTotal, entries, countTotal, current)

        private suspend fun handle(m: RawMember, open: () -> InputStream, hardSet: Set<String>) {
            val path = when (val p = ArchivePaths.normalize(m.rawName)) {
                is MemberPath.Unsafe -> { if (selection == null) { entries++; report(m.rawName, ItemOutcome.SKIPPED, "Not extracted: ${p.reason}") }; return }
                MemberPath.Root -> return
                is MemberPath.Safe -> p.path
            }
            val rel = selected(path) ?: return
            entries++
            if (entries > maxEntries) throw FsException(FsError.INVALID, "Stopped: the archive has more than $maxEntries items (the limit)")
            progress(rel)
            try {
                when {
                    m.type == EntryType.DIRECTORY -> {
                        ensureDir(rel)
                        if (m.modified != null || m.mode != null) {
                            state.getJSONObject("dirMeta").put(rel, JSONArray().put(m.modified ?: -1).put(m.mode ?: -1))
                        }
                        extracted++
                    }
                    m.type == EntryType.FILE && m.hardLink -> hardLink(rel, m)
                    m.type == EntryType.FILE -> writeFile(rel, m, open, path in hardSet, path)
                    m.type == EntryType.SYMLINK -> symlink(rel, m)
                    else -> throw Skip(ItemOutcome.SKIPPED, "Special files (devices, FIFOs, sockets) are never created")
                }
            } catch (e: Skip) {
                report(rel, e.outcome, e.reason)
            } catch (e: CancellationException) {
                throw e
            } catch (e: FsException) {
                if (e.error == FsError.AUTH || e.error == FsError.INVALID || e.error == FsError.CANCELLED) throw e
                report(rel, ItemOutcome.FAILED, e.userMessage)
            } catch (e: java.io.IOException) {
                report(rel, ItemOutcome.FAILED, e.message ?: e.javaClass.simpleName)
            }
        }

        /** Directory for [rel], created as needed; never passes through links or files. */
        private fun ensureDir(rel: String?): Location {
            if (rel.isNullOrEmpty()) return root
            dirs[rel]?.let { return it }
            val parent = ensureDir(ArchivePaths.parentOf(rel))
            val name = ArchivePaths.nameOf(rel)
            val existing = DestinationOps.existing(fs, parent, name)
            val loc = when {
                existing == null -> fs.createDirectory(parent, name)
                existing.type == EntryType.DIRECTORY -> existing.location
                existing.type == EntryType.SYMLINK -> throw Skip(ItemOutcome.SKIPPED, "Not extracted: the path goes through a link ($rel)")
                else -> throw Skip(ItemOutcome.FAILED, "A file is in the way of directory $rel")
            }
            dirs[rel] = loc
            state.getJSONObject("dirs").put(rel, loc.toJson())
            return loc
        }

        private fun incoming(m: RawMember, name: String) = Entry(
            location = Location.Archive(container, ArchivePaths.safeOrNull(m.rawName) ?: ""), name = name,
            type = m.type, size = m.size, modified = m.modified, mode = m.mode,
        )

        /** Resolves a name clash. Returns the name to write and the entry to replace, or throws Skip. */
        private suspend fun placement(dir: Location, name: String, m: RawMember, sameAsOurs: (Entry) -> Boolean): Pair<String, Entry?>? {
            val existing = DestinationOps.existing(fs, dir, name) ?: return name to null
            // After a restart, members finished just before the interruption are already in place.
            if (ctx.recovered && sameAsOurs(existing)) return null
            val decision = ctx.resolveConflict(existing, name, incoming(m, name))
            return when (decision.choice) {
                ConflictChoice.SKIP -> throw Skip(ItemOutcome.SKIPPED, "Already exists; skipped")
                ConflictChoice.KEEP_BOTH -> DestinationOps.freeName(fs, dir, name) to null
                ConflictChoice.REPLACE -> {
                    if (existing.type == EntryType.DIRECTORY) throw Skip(ItemOutcome.FAILED, "A directory with this name exists and cannot be replaced by a file")
                    name to existing
                }
                ConflictChoice.CANCEL -> throw CancellationException("Cancelled at conflict")
            }
        }

        private suspend fun writeFile(rel: String, m: RawMember, open: () -> InputStream, isHardTarget: Boolean, archivePath: String) {
            val dir = ensureDir(ArchivePaths.parentOf(rel))
            val name = ArchivePaths.nameOf(rel)
            val tempName = tempPrefix + m.ordinal
            if (ctx.recovered) DestinationOps.existing(fs, dir, tempName)?.let { fs.delete(it.location) } // left over from the interrupted run
            val place = placement(dir, name, m) { e ->
                e.type == EntryType.FILE && e.size == m.size && (m.modified == null || e.modified == null || kotlin.math.abs(e.modified - m.modified) < 2000)
            }
            if (place == null) {
                extracted++
                if (isHardTarget) rememberHardTarget(archivePath, fs.child(dir, name))
                return
            }
            val (finalName, replace) = place
            val temp = fs.createFile(dir, tempName)
            try {
                fs.openOutput(temp).use { out -> open().use { input -> copyBounded(input, out, rel) } }
                if (replace != null) fs.delete(replace.location)
                val final = fs.rename(temp, finalName)
                applyMetadata(final, m.modified, m.mode, directory = false)
                if (isHardTarget) rememberHardTarget(archivePath, final)
                extracted++
            } catch (e: Throwable) {
                runCatching { fs.delete(temp) }
                throw e
            }
        }

        private fun rememberHardTarget(path: String, loc: Location) {
            hardTargets[path] = loc
            state.getJSONObject("hard").put(path, loc.toJson())
        }

        private suspend fun copyBounded(input: InputStream, out: java.io.OutputStream, rel: String) {
            val buf = ByteArray(Transfer.BUFFER)
            var sinceCheck = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (bytes + n > maxBytes) throw FsException(
                    FsError.INVALID, "Stopped: the archive expands to more than ${formatBytes(maxBytes)} (the limit)",
                )
                out.write(buf, 0, n)
                bytes += n
                sinceCheck += n
                if (sinceCheck >= 4L shl 20) { sinceCheck = 0; ctx.checkpoint(); progress(rel) }
            }
            out.flush()
            progress(rel)
        }

        private suspend fun hardLink(rel: String, m: RawMember) {
            val targetPath = m.linkTarget?.let { ArchivePaths.safeOrNull(it) }
                ?: throw Skip(ItemOutcome.SKIPPED, "Not extracted: hard link to an unsafe or missing name")
            val target = hardTargets[targetPath]
                ?: throw Skip(ItemOutcome.SKIPPED, "Not extracted: hard link to $targetPath, which was not extracted")
            val dir = ensureDir(ArchivePaths.parentOf(rel))
            val name = ArchivePaths.nameOf(rel)
            val targetSize = runCatching { fs.stat(target).size }.getOrNull()
            val place = placement(dir, name, m) { e -> e.type == EntryType.FILE && e.size == targetSize } ?: run { extracted++; return }
            val (finalName, replace) = place
            if (replace != null) fs.delete(replace.location)
            if (caps.hardlink) {
                fs.createHardLink(dir, finalName, target)
            } else {
                val temp = fs.createFile(dir, tempPrefix + m.ordinal)
                try {
                    fs.openOutput(temp).use { out -> fs.openInput(target).use { input -> copyBounded(input, out, rel) } }
                    val final = fs.rename(temp, finalName)
                    applyMetadata(final, m.modified, m.mode, directory = false)
                } catch (e: Throwable) {
                    runCatching { fs.delete(temp) }
                    throw e
                }
            }
            extracted++
        }

        private suspend fun symlink(rel: String, m: RawMember) {
            val target = m.linkTarget ?: throw Skip(ItemOutcome.FAILED, "The link target could not be read")
            ArchivePaths.linkEscape(rel, target)?.let { throw Skip(ItemOutcome.SKIPPED, "Not extracted: $it ($target)") }
            if (!caps.symlink) throw Skip(ItemOutcome.SKIPPED, "Links cannot be created in this destination (link to $target)")
            val dir = ensureDir(ArchivePaths.parentOf(rel))
            val name = ArchivePaths.nameOf(rel)
            val place = placement(dir, name, m) { e -> e.type == EntryType.SYMLINK && e.linkTarget == target } ?: run { extracted++; return }
            val (finalName, replace) = place
            if (replace != null) fs.delete(replace.location)
            fs.createSymlink(dir, finalName, target)
            extracted++
        }

        private fun applyMetadata(loc: Location, modified: Long?, mode: Int?, directory: Boolean) {
            if (mode != null && caps.chmod) {
                // Drop setuid/setgid/sticky; the owner always keeps access to what was extracted.
                val keep = if (directory) 0x1c0 else 0x180
                runCatching { fs.setMode(loc, (mode and 0x1ff) or keep) }
            }
            if (modified != null && modified > 0) runCatching { fs.setModified(loc, modified) }
        }

        /** Directory times and modes are applied last, after their contents were written. */
        private fun finishDirectories() {
            val meta = state.getJSONObject("dirMeta")
            val keys = meta.keys().asSequence().toList().sortedByDescending { it.count { c -> c == '/' } }
            for (rel in keys) {
                val loc = dirs[rel] ?: continue
                val a = meta.getJSONArray(rel)
                applyMetadata(loc, a.getLong(0).takeIf { it > 0 }, a.getInt(1).takeIf { it >= 0 }, directory = true)
            }
        }
    }
}
