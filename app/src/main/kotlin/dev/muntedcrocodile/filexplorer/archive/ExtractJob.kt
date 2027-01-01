// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.SignOfLife
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.remote.LocalNetwork
import dev.muntedcrocodile.filexplorer.remote.waitsForUser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest

/**
 * Extracts an archive (or selected members) into any writable directory.
 *
 * Safety: member names are normalized and absolute or ".." names are left out; links whose target
 * would leave the destination are left out; nothing is ever written through a link (a path whose
 * directory component is a link is left out); device, FIFO and socket members are never created;
 * total expanded bytes and member count are bounded. Everything left out is reported as failed, so
 * that the job does not end as completed. Only what the user chose to skip is "skipped". Files are
 * written under a temporary name and renamed when complete. A hard link becomes a copy of the file
 * where the destination cannot link. Progress is kept in the job state so a restarted job continues
 * after the members it already finished.
 */
object ExtractJob : JobKind {
    override val kind = "archive.extract"

    const val DEFAULT_MAX_BYTES = 8L shl 30
    const val DEFAULT_MAX_ENTRIES = 200_000

    /** Smaller pieces of a file are collected up to this size before they are written. */
    private const val WRITE_BYTES = 64 * 1024

    /** How often a file's copy looks for Cancel and Pause and reports progress. */
    private const val CHECK_NANOS = 200_000_000L

    /**
     * Members reported by name; further ones are only counted. Chosen skips have their own limit, so
     * they cannot hide a failure. The Jobs page shows a job's last 500 results, and everything
     * reported here fits: both limits, a line for the rest of each kind, and the summary.
     */
    private const val MAX_FAILED = 400
    private const val MAX_SKIPPED = 97

    private const val CHOSEN_SKIP = "Already exists; skipped"
    private const val SUMMARY = " extracted"
    private const val MORE = "…"
    private const val MORE_SKIPPED = "Further skipped items are counted in the summary only"

    /**
     * Job spec. [archive] is the archive root ([Location.Archive] with path "") or the container file;
     * [members] are archive paths to extract (directories include their contents), null = everything.
     * Selected members are placed in the destination relative to their own parent directory.
     * [newDirectory] creates a directory with that name inside [destination] (a free name is chosen if taken).
     * [passwordRef] comes from [ArchivePasswords.remember]; the password itself is never stored.
     * [copyRequest] records that the user agreed to a local copy of a non-local archive.
     * [copyRequests] adds the copies a nested archive needs, one per container, outermost first.
     */
    fun spec(
        archive: Location, members: List<String>?, destination: Location, newDirectory: String?,
        passwordRef: String?, maxBytes: Long = DEFAULT_MAX_BYTES, maxEntries: Int = DEFAULT_MAX_ENTRIES,
        copyRequest: ArchiveStaging.Request? = null, copyRequests: List<ArchiveStaging.Request> = emptyList(),
    ): JSONObject = JSONObject()
        .put("archive", archive.toJson())
        .apply { if (members != null) put("members", JSONArray(members)) }
        .put("destination", destination.toJson())
        .apply { if (newDirectory != null) put("newDirectory", newDirectory) }
        .apply { if (passwordRef != null) put("passwordRef", passwordRef) }
        .put("maxBytes", maxBytes).put("maxEntries", maxEntries).put("copyConsent", copyRequest?.consent())
        .apply {
            if (copyRequests.isNotEmpty()) put("copyConsents", JSONArray((copyRequests + listOfNotNull(copyRequest)).map { it.consent() }))
        }

    suspend fun submit(archive: Location, spec: JSONObject, tabId: String? = null): String = submit(archive, spec, tabId) { id ->
        JobManager.submit(kind, "Extract ${containerOf(archive).name}", spec, id)
    }

    internal suspend fun submit(archive: Location, spec: JSONObject, tabId: String?, enqueue: suspend (id: String) -> String): String {
        // The dialog asks for the archive's own copy and password. The tab gives those of the archives around it.
        val id = ArchiveAccess.start(tabId, listOf(containerOf(archive)), spec, recordVersions = false, submit = enqueue)
        withContext(Dispatchers.IO) { ArchiveStaging.claim(containerOf(archive), id) }
        return id
    }

    internal fun containerOf(archive: Location) = if (archive is Location.Archive) archive.container else archive

    /** Leaves one member out. Only the user's own choice is [ItemOutcome.SKIPPED]. */
    private class Skip(val reason: String, val outcome: ItemOutcome = ItemOutcome.FAILED) : Exception(reason)

    /** A pause broke this member's stream, and its partial file is gone. */
    private class Interrupted(cause: Exception) : Exception(cause)

    override suspend fun run(spec: JSONObject, ctx: JobContext) {
        // Before anything asks a server, such as the one of the destination: the way there may be blocked, and Resume could not help.
        if (!ctx.state.has("containerVersion")) lostCopy(ctx.id, spec, ctx.state)?.let { approveAgain(it, null) }
        val passwordRef = spec.optString("passwordRef").takeIf { it.isNotEmpty() }
        remoteArchiveJob(ctx) { ArchivePasswords.withJob(ctx.id) { Run(spec, ChangedSaves(ctx, MAPS), passwordRef).execute() } }
    }

    override fun onTerminal(spec: JSONObject) {
        spec.optString("passwordRef").takeIf { it.isNotEmpty() }?.let(ArchivePasswords::forgetRef)
    }

    override fun onEnded(id: String) = ArchiveAccess.release(id)

    override fun deadEnd(id: String, spec: JSONObject, state: JSONObject): String? = lostCopy(id, spec, state)?.let(::approveAgainText)

    /** Each approved copy, by container. Older records hold a single copyConsent, and copyUsed for the copy it approved. */
    private fun consents(spec: JSONObject): List<String> =
        spec.optJSONArray("copyConsents")?.let { a -> (0 until a.length()).map { a.getString(it) } }
            ?: listOfNotNull(spec.optString("copyConsent").takeIf { it.isNotEmpty() })

    private fun copyUsed(copy: Location, spec: JSONObject, state: JSONObject): Boolean =
        state.optJSONObject("copiesUsed")?.has(copy.toJson().toString()) == true ||
            // Older single-consent records only: copyUsed marks their one copy.
            (!spec.has("copyConsents") && state.has("copyUsed") && spec.optString("copyConsent").let { legacy ->
                legacy.isNotEmpty() && runCatching { Location.fromJson(JSONArray(legacy).getJSONObject(0)) }.getOrNull() == copy
            })

    /**
     * An archive whose copy was started, and so has used its approval, but is not there. If the archive
     * changed while the user was asked, there is an approval for each version, and only one was copied.
     */
    private fun lostCopy(id: String, spec: JSONObject, state: JSONObject): Location? = consents(spec)
        .mapNotNull { consent -> runCatching { Location.fromJson(JSONArray(consent).getJSONObject(0)) to consent }.getOrNull() }
        .groupBy({ it.first }, { it.second }).entries
        .firstOrNull { (copy, approvals) -> copyUsed(copy, spec, state) && approvals.none { ArchiveStaging.copied(it, id) } }?.key

    private fun approveAgainText(copy: Location) = "Approve the copy of ${copy.name} again: cancel this job and start a new extraction."

    /** Pauses without copying. Resume checks again; a new extraction asks for the copy. */
    private fun approveAgain(copy: Location, cause: Throwable?): Nothing {
        val pause = dev.muntedcrocodile.filexplorer.jobs.ConfirmableCheckpoint(approveAgainText(copy), emptyList())
        cause?.let(pause::initCause)
        throw FsException(FsError.INVALID, approveAgainText(copy), pause)
    }

    /** Parts of the state that have an entry for every file or folder. */
    private val MAPS = setOf("receipts", "directories", "dirMeta", "hardTargets", "planned")

    /**
     * The records of all extractions that are running, in memory. A record is kept twice, by the
     * worker and by the job queue. That takes much more than the archive's index.
     */
    internal class Records(val limit: Long) {
        private var used = 0L
        @Synchronized fun take(bytes: Long): Boolean = (bytes <= limit - used).also { if (it) used += bytes }
        @Synchronized fun giveBack(bytes: Long) { used -= bytes }

        companion object {
            const val EACH = 4096L
            /** One that is only passed over. */
            const val PASSED = 256L
        }
    }
    internal var records = Records(ArchiveBudget.indexBytes(Runtime.getRuntime().maxMemory()))

    private class Run(val spec: JSONObject, val saves: ChangedSaves, val passwordRef: String?) {
        val ctx = PauseWatch(saves)
        val archive = Location.fromJson(spec.getJSONObject("archive"))
        val container = containerOf(archive)
        val selection: List<String>? = spec.optJSONArray("members")?.let { a -> (0 until a.length()).map { a.getString(it) } }
            ?: (archive as? Location.Archive)?.path?.takeIf { it.isNotEmpty() }?.let { listOf(it) }
        val destination = Location.fromJson(spec.getJSONObject("destination"))
        val maxBytes = spec.optLong("maxBytes", DEFAULT_MAX_BYTES)
        val maxEntries = spec.optInt("maxEntries", DEFAULT_MAX_ENTRIES)
        val fs: FileSystem = FileSystems.of(destination)
        val state = ctx.state
        val dest = ArchiveDestination(destination, ctx)
        val publication = ArchivePublication(dest, ctx, maxBytes)
        val receipts = state.optJSONObject("receipts") ?: JSONObject().also { state.put("receipts", it) }
        val dirMeta = state.optJSONObject("dirMeta") ?: JSONObject().also { state.put("dirMeta", it) }
        val hardTargets = state.optJSONObject("hardTargets") ?: JSONObject().also { state.put("hardTargets", it) }
        val consents = consents(spec)
        val copiesUsed = state.optJSONObject("copiesUsed") ?: JSONObject().also { state.put("copiesUsed", it) }
        private val linkTargets = HashSet<String>()
        lateinit var root: String
        var bytes = state.optLong("bytes", 0)
        var entries = state.optInt("entries", 0)
        var extracted = state.optInt("extracted", 0)
        var skipped = state.optInt("skipped", 0)
        var failed = state.optInt("failed", 0)
        var next = state.optInt("next", 0)
        var declaredTotal: Long? = null
        var countTotal: Int? = state.optJSONArray("planned")?.length()
        /** Android can refuse a hard link in a folder that otherwise supports them, such as the app's own. */
        private var linksRefused = false

        /** Memory reserved in [records]. */
        private var reserved = 0L

        suspend fun execute() {
            try { extractOrFinish() } finally { records.giveBack(reserved) }
        }

        /** Before anything is written. Waits while another extraction has the memory. */
        private suspend fun reserveRecords(idx: ArchiveIndex, plan: List<RawMember>) {
            if (reserved > 0) return
            val base = 4 * ArchiveBudget.text(destination.toJson().toString())
            var items = 0
            var bytes = Records.PASSED * (idx.members.size - plan.size)
            fun add(path: String) {
                items++
                bytes += Records.EACH + base + 4 * ArchiveBudget.text(path)
            }
            for (m in plan) if (m.type != EntryType.DIRECTORY) add(m.rawName)
            for (n in idx.nodes.values) if (n.isDir && n.path.isNotEmpty() && selected(n.path) != null) add(n.path)
            if (bytes > records.limit) throw FsException(FsError.INVALID,
                "This archive has $items items. One job can extract about ${records.limit / (bytes / maxOf(1, items))} of them " +
                    "with the memory this app may use. Open the archive and extract it in parts.")
            while (!records.take(bytes)) {
                ctx.checkpoint()
                ctx.progress(bytesDone = this.bytes, bytesTotal = null, itemsDone = entries, itemsTotal = null,
                    current = "Waiting for another extraction to finish")
                ctx.rest(500) // without a slot, because the job that has the memory may be waiting for one
            }
            reserved = bytes
        }

        private suspend fun extractOrFinish() {
            if (maxBytes <= 0 || maxEntries <= 0) throw FsException(FsError.INVALID, "Invalid archive limits")
            correctEarlierSkips()
            val recovered = publication.recover()
            if (!state.has("containerVersion") && (next > 0 || receipts.length() > 0 || recovered != null)) {
                conflict("Cannot verify the original archive")
            }
            if (recovered != null) {
                val pending = publication.pending!!
                record(pending.getInt("ordinal"), recovered, pending.getString("parent"))
                bytes = pending.optLong("bytes", bytes)
                next = pending.getInt("ordinal") + 1
                extracted++
                finished(null)
                save()
            }
            resolveArchive().use { source ->
                leased = source
                val version = source.version
                if (state.has("containerVersion") && state.getString("containerVersion") != version) {
                    throw FsException(FsError.INVALID, "Archive changed. Start a new extraction into a separate directory.")
                }
                if (source.consent != null) {
                    if (source.consent !in consents || !copyUsed(container)) {
                        conflict("Cannot confirm consent for this archive copy")
                    }
                    copiesUsed.put(container.toJson().toString(), version)
                    state.put("copyUsed", version) // as older builds record it
                }
                state.put("containerVersion", version)
                ctx.saveState()
                if (state.has("rootPath")) {
                    publication.mayStop = true
                    try { verifyReceipts() } finally { publication.mayStop = false }
                }
                val plan = state.optJSONArray("planned")
                if (plan != null && state.has("rootPath") &&
                    (0 until plan.length()).all { receipts.has(plan.getInt(it).toString()) }) {
                    root = prepareRoot()
                    // Everything was extracted before a restart. The archive's own sizes are not read again.
                    if (failed == 0 && skipped == 0) {
                        declaredTotal = bytes
                        progress(null)
                    }
                    finish()
                } else withCredentials()
            }
        }

        /** Version 0.2.0 also recorded what it left out by itself as skipped. A job it started can resume here. */
        private fun correctEarlierSkips() {
            val results = ctx.previousResults.toList()
            val known = results.toHashSet()
            for (result in results) {
                if (result.outcome != ItemOutcome.SKIPPED || result.message == CHOSEN_SKIP || result.message == MORE_SKIPPED) continue
                val corrected = result.copy(outcome = ItemOutcome.FAILED)
                if (corrected in known) continue
                // The line for items beyond the limit was never counted itself.
                if (result.name != MORE) state.put("skipped", --skipped).put("failed", ++failed)
                ctx.commit(corrected)
            }
        }

        private suspend fun withCredentials() {
            var secret = passwordRef?.let(ArchivePasswords::byRef)
            if (secret == null && passwordRef != null && !ctx.recovered) {
                throw FsException(FsError.AUTH, "Archive password expired or the app restarted.")
            }
            while (true) {
                try {
                    secret.usePassword { extractAcrossPauses(it) }
                    return
                } catch (failure: FsException) {
                    val request = ArchiveErrors.passwordNeeded(failure)
                    if (!ctx.recovered || request?.container != container || publication.pending != null) throw failure
                    secret = ArchivePasswords.await(ctx, container, request.wrongPassword)
                }
            }
        }

        private lateinit var leased: ArchiveStaging.Resolved

        private fun checkContainer() = leased.check()

        private var indexing = ArchiveBudget.Work()
        private var decoding = ArchiveBudget.Work()

        private fun budget(work: ArchiveBudget.Work): ArchiveBudget {
            // TAR scans also read headers, padding and end markers. Charge selected reads for
            // every skipped payload. Full extraction independently charges every output byte.
            val scan = minOf(Long.MAX_VALUE - (1L shl 20), maxBytes) + (1L shl 20)
            return ArchiveBudget(scan, maxEntries, payloadBytes = if (selection == null) scan else maxBytes, work = work)
        }

        private fun planned(m: RawMember): Boolean = when (val path = ArchivePaths.normalize(m.rawName)) {
            is MemberPath.Unsafe -> unsafeSelected(m.rawName)
            MemberPath.Root -> false
            is MemberPath.Safe -> selected(path.path) != null
        }

        /** An unsafe name has no place in the archive's tree, but it can still be stored under a selected folder. */
        private fun unsafeSelected(rawName: String) = selection == null ||
            selection.any { rawName.removePrefix("./").startsWith("$it/") }

        private fun requiresDecryption(m: RawMember): Boolean {
            if (!m.encrypted || m.hardLink || ArchivePaths.safeOrNull(m.rawName) == null) return false
            return m.type == EntryType.FILE || (m.type == EntryType.SYMLINK && destination is Location.Local)
        }

        /**
         * TAR and 7z can only be read forwards, so a member broken by a pause needs the archive opened
         * again. Members that are done are passed over. Each further attempt needs another pause, so
         * each may have the full decoder time.
         */
        private suspend fun extractAcrossPauses(password: CharArray?) {
            while (true) {
                try {
                    return extract(password)
                } catch (_: Interrupted) {
                    indexing = ArchiveBudget.Work()
                    decoding = ArchiveBudget.Work()
                }
                ctx.checkpoint()
            }
        }

        private suspend fun extract(password: CharArray?) {
            val opened = ArchiveFileSystem.index(container, password, budget(indexing), leased)
            checkContainer()
            val idx = opened.index
            val plan = idx.members.filter(::planned)
            if (password == null && plan.any { !receipts.has(it.ordinal.toString()) && requiresDecryption(it) }) {
                throw ArchiveErrors.needPassword(container, false)
            }
            selection?.forEach { if (idx.nodes[it] == null) throw FsException(FsError.NOT_FOUND, "$it is not in ${container.name}") }
            precheck(idx, plan)
            reserveRecords(idx, plan)
            root = prepareRoot()
            if (!idx.truncated) {
                state.put("planned", JSONArray().apply { plan.forEach { put(it.ordinal) } })
                saves.saveAll()
            }
            opened.reader(container, password, budget(decoding)).use { reader ->
                reader.forEach { m, open ->
                    val key = m.ordinal.toString()
                    if (receipts.has(key)) return@forEach
                    if (m.ordinal < next) conflict("Missing extraction receipt for " + m.rawName)
                    ctx.checkpoint()
                    checkContainer()
                    if (password == null && requiresDecryption(m) && planned(m)) throw ArchiveErrors.needPassword(container, false)
                    val before = bytes
                    val count = entries
                    fun uncount() {
                        entries = count
                        bytes = before
                        progress(null)
                    }
                    pausesBefore = ctx.pauses
                    try {
                        handle(m, open)
                    } catch (interrupted: Interrupted) {
                        uncount()
                        throw interrupted
                    } catch (failure: FsException) {
                        if (publication.pending == null && (ArchiveErrors.passwordNeeded(failure) != null || failure.waitsForUser())) uncount()
                        throw failure
                    }
                    // Directories have separate identity pins. Skips and unselected members
                    // also advance the decoder, but have no published file to reconcile.
                    if (!receipts.has(key)) saves.put("receipts", key, false)
                    next = m.ordinal + 1
                    save()
                }
            }
            finish()
        }

        private fun finish() {
            checkContainer()
            finishDirectories()
            save()
            // Always DONE: what was left out has failed results of its own, and counting this line too would be one too many.
            // An interrupted job may have written it already. Version 0.2.0 could record it as failed and count differently.
            val name = dest.directory(root).display
            if (ctx.previousResults.any { it.name == name && SUMMARY in it.message.orEmpty() }) return
            val summary = buildString {
                append("$extracted$SUMMARY")
                if (skipped > 0) append(", $skipped skipped")
                if (failed > 0) append(", $failed failed")
                append(" (${formatBytes(bytes)})")
            }
            ctx.result(ItemResult(name, ItemOutcome.DONE, summary))
        }

        private suspend fun resolveArchive(): ArchiveStaging.Resolved {
            val gone = "Archive changed or the original copy is missing. Start a new extraction."
            if (state.has("containerVersion") && lostCopy(ctx.id, spec, state) != null) throw FsException(FsError.INVALID, gone)
            repeat(8) {
                try {
                    return ArchiveStaging.resolve(container)
                } catch (e: FsException) {
                    if (state.has("containerVersion") &&
                        (ArchiveErrors.stagingNeeded(e) != null || e.error == FsError.NOT_FOUND)) {
                        throw FsException(FsError.INVALID, gone)
                    }
                    val needed = ArchiveErrors.stagingNeeded(e) ?: throw e
                    // Each copy needs its own approval, used once; nothing is copied without one.
                    val request = consents.firstNotNullOfOrNull { needed.approved(it) }
                    if (request == null || copyUsed(needed.container)) approveAgain(needed.container, StagingNeeded(needed))
                    copiesUsed.put(needed.container.toJson().toString(), true)
                    state.put("copyUsed", true) // so an older build never copies again under this consent
                    ctx.saveState()
                    ctx.progress(0, request.sizeBytes, 0, null, "Copying ${request.name} to app storage")
                    // The job that copies it now may be paused, and needs a slot to go on.
                    try {
                        ArchiveStaging.stage(request, waitTurn = { ctx.rest(500) }) { copied, total ->
                            ctx.progress(copied, total, 0, null, "Copying ${request.name} to app storage")
                        }
                    } catch (e: FsException) {
                        // Its own text would promise that Resume goes on, but this approval is used.
                        if (e.cause is InvalidCheckpoint || LocalNetwork.pausing(e) != null) approveAgain(needed.container, e)
                        throw e
                    }
                }
            }
            throw FsException(FsError.IO, "Could not prepare ${container.name}")
        }

        private fun copyUsed(copy: Location): Boolean = copyUsed(copy, spec, state)

        private fun selected(path: String): String? {
            val sel = selection ?: return path
            val s = sel.firstOrNull { ArchivePaths.isWithin(path, it) } ?: return null
            val base = ArchivePaths.parentOf(s) ?: return path
            return path.substring(base.length + 1)
        }

        private fun precheck(idx: ArchiveIndex, plan: List<RawMember>) {
            var count = 0
            var total = 0L
            val copiesLinks = !canLink(destination)
            // Selecting members from different parents can bring previously disjoint
            // names into one directory. Apply the same check before creating the root.
            val projected = if ((selection?.size ?: 0) > 1) ArchiveNames(ArchiveBudget()) else null
            for (n in idx.nodes.values) {
                if (n.path.isEmpty()) continue
                val output = selected(n.path) ?: continue
                projected?.check(output, null)
                count++
                val m = n.member ?: continue
                if (n.isDir || m.type != EntryType.FILE) continue
                if (!m.hardLink) total += m.size ?: 0
                else if (copiesLinks) total += linkedPath(m)?.takeIf { selected(it) != null }?.let { idx.nodes[it]?.member?.size } ?: 0
            }
            count += idx.unsafe.count { (rawName, _) -> unsafeSelected(rawName) }
            if (idx.truncated && selection == null) count = maxOf(count, idx.memberCount)
            if (count > maxEntries) throw FsException(
                FsError.INVALID, "This archive has $count items, more than the limit of $maxEntries. Raise the limit to extract it.",
            )
            overLimit(total, maxBytes)?.let { throw FsException(FsError.INVALID, it) }
            declaredTotal = total
            // Count what handle() counts: archive entries. The limit above also covers folders that only
            // appear in the paths of other entries, and counts a repeated name once.
            countTotal = plan.size
        }

        private fun prepareRoot(): String {
            if (state.has("rootPath")) {
                val path = state.getString("rootPath")
                // Without a receipt the job stopped right after it made this folder on a server.
                if (dest.knows(path) || dest.existing("", path) != null) return path.also { dest.ensure(it, create = false) }
            }
            val name = spec.optString("newDirectory")
            val path = if (name.isEmpty() || dest.existing("", name) == null) name
                else DestinationOps.freeName(fs, destination, name)
            fun save() {
                state.put("rootPath", path)
                ctx.saveState()
            }
            if (path.isNotEmpty()) dest.ensure(path, exclusive = true) { if (destination is Location.Remote) save() }
            save()
            return path
        }

        private fun rememberLinkTarget(receipt: JSONObject) {
            val target = receipt.opt("target") as? String ?: return
            val path = childPath(receipt.getString("parent"), receipt.getString("name"))
            ArchivePaths.resolveInside(path, target)?.let { linkTargets.add(ArchivePaths.folded(it)) }
        }

        private fun record(ordinal: Int, entry: Entry, parent: String) {
            val receipt = publication.receipt(entry).put("parent", parent)
            saves.put("receipts", ordinal.toString(), receipt)
            rememberLinkTarget(receipt)
            publication.pending?.optString("hardPath")?.takeIf { it.isNotEmpty() }?.let { saves.put("hardTargets", it, ordinal) }
            state.remove("pending")
        }

        private fun verifyReceipts() {
            // Only the last publication to a given output can still occupy the name.
            val checked = HashSet<String>()
            for (ordinal in receipts.keys().asSequence().map { it.toInt() }.sortedDescending()) {
                val receipt = receipts.optJSONObject(ordinal.toString()) ?: continue
                val parent = receipt.getString("parent")
                val name = receipt.getString("name")
                if (!checked.add(childPath(parent, name))) continue
                Stopping.check()
                rememberLinkTarget(receipt)
                val actual = dest.existing(parent, name)
                if (actual == null || !publication.proves(receipt, actual)) conflict("Cannot verify earlier output: " + name)
            }
        }

        private fun save() {
            state.put("bytes", bytes).put("entries", entries).put("extracted", extracted).put("skipped", skipped)
                .put("failed", failed).put("next", next)
            val result = told
            told = null
            if (result == null) ctx.saveState() else ctx.commit(result)
        }

        // The result of the current entry. [save] writes it together with the state, so a restart never tells it twice.
        private var told: ItemResult? = null

        private fun report(path: String, outcome: ItemOutcome, reason: String) {
            val chosen = outcome == ItemOutcome.SKIPPED
            val count = if (chosen) ++skipped else ++failed
            val limit = if (chosen) MAX_SKIPPED else MAX_FAILED
            if (count <= limit) told = ItemResult(path, outcome, reason)
            else if (count == limit + 1) told = ItemResult(MORE, outcome,
                if (chosen) MORE_SKIPPED else "Further failed items are counted in the summary only")
        }

        private fun progress(current: String?) = ctx.progress(bytes, declaredTotal, entries, countTotal, current)

        // Every entry ends here once, before its result is saved. Until then it is not counted, also while a question is open.
        private fun finished(current: String?) {
            entries++
            progress(current)
        }

        private suspend fun handle(m: RawMember, open: () -> InputStream) {
            val path = when (val p = ArchivePaths.normalize(m.rawName)) {
                is MemberPath.Unsafe -> {
                    if (unsafeSelected(m.rawName)) {
                        finished(null)
                        report(m.rawName, ItemOutcome.FAILED, "Not extracted: ${p.reason}")
                    }
                    return
                }
                MemberPath.Root -> return
                is MemberPath.Safe -> p.path
            }
            val rel = selected(path) ?: return
            if (entries >= maxEntries) throw FsException(FsError.INVALID, "Stopped: the archive has more than $maxEntries items (the limit)")
            progress(rel)
            try {
                when {
                    m.type == EntryType.DIRECTORY -> {
                        val directory = childPath(root, rel)
                        dest.ensure(directory)
                        if (dest.created(directory) && (m.modified != null || m.mode != null)) {
                            saves.put("dirMeta", rel, JSONArray().put(m.modified ?: -1).put(m.mode ?: -1))
                        }
                        extracted++
                    }
                    m.type == EntryType.FILE && m.hardLink -> hardLink(rel, m)
                    m.type == EntryType.FILE -> writeFile(rel, m, open, path)
                    m.type == EntryType.SYMLINK -> symlink(rel, m)
                    else -> throw Skip("Special files (devices, FIFOs, sockets) are never created")
                }
                finished(rel)
            } catch (e: Skip) {
                if (publication.pending != null) conflict("Link changed during publication: " + rel)
                finished(rel)
                report(rel, e.outcome, e.reason)
            } catch (e: CancellationException) {
                throw e
            } catch (e: FsException) {
                if (publication.pending != null || e.error == FsError.EXISTS || e.waitsForUser()) throw e
                if (e.error == FsError.AUTH || e.error == FsError.INVALID || e.error == FsError.CANCELLED) throw e
                if (brokenByPause(e)) throw Interrupted(e)
                finished(rel)
                report(rel, ItemOutcome.FAILED, e.userMessage)
            } catch (e: java.io.IOException) {
                if (publication.pending != null) throw e
                if (brokenByPause(e)) throw Interrupted(e)
                finished(rel)
                report(rel, ItemOutcome.FAILED, e.message ?: e.javaClass.simpleName)
            }
        }

        /** [PauseWatch.pauses] when the current member started. */
        private var pausesBefore = 0

        private fun brokenByPause(e: Exception) = ctx.explains(e, pausesBefore) && !publication.stageMayAppear

        private fun parent(rel: String): String {
            val dir = ArchivePaths.parentOf(rel)?.let { childPath(root, it) } ?: root
            dest.ensure(dir)
            return dir
        }

        private fun incoming(m: RawMember, name: String) = Entry(
            location = Location.Archive(container, ArchivePaths.safeOrNull(m.rawName) ?: ""), name = name,
            type = m.type, size = m.size, modified = m.modified, mode = m.mode,
        )

        /** The last clash answered, so that a member extracted again after a pause doesn't ask twice. */
        private var answered: Triple<Int, Entry, ConflictDecision>? = null

        /** Resolves a name clash. Returns the name to write and the entry to replace, or throws Skip. */
        private suspend fun placement(parent: String, name: String, m: RawMember): Pair<String, Entry?> {
            // parent() has just walked to this folder.
            val existing = dest.look(parent, name) ?: return name to null
            // The answer was for this file. Another one that took its place needs its own.
            val decision = answered?.takeIf { it.first == m.ordinal && it.second.copy(accessed = null) == existing.copy(accessed = null) }?.third
                ?: ctx.resolveConflict(existing, name, incoming(m, name)).also { answered = Triple(m.ordinal, existing, it) }
            checkContainer()
            val dir = dest.directory(parent)
            return when (decision.choice) {
                ConflictChoice.SKIP -> throw Skip(CHOSEN_SKIP, ItemOutcome.SKIPPED)
                ConflictChoice.KEEP_BOTH -> DestinationOps.freeName(fs, dir, name) to null
                ConflictChoice.REPLACE -> {
                    if (existing.type == EntryType.DIRECTORY) throw Skip("A directory with this name exists and cannot be replaced by a file")
                    name to existing
                }
                ConflictChoice.CANCEL -> throw CancellationException("Cancelled at conflict")
            }
        }

        private suspend fun writeFile(rel: String, m: RawMember, open: () -> InputStream, archivePath: String) {
            val parent = parent(rel)
            val (name, replace) = placement(parent, ArchivePaths.nameOf(rel), m)
            val before = bytes
            val result = publication.file(parent, name, replace, m.ordinal, m.modified, m.mode) { out ->
                open().use { copyBounded(it, out, rel) }
                if (m.size != null && bytes - before != m.size) throw FsException(FsError.IO, "Incomplete member: " + rel)
                checkContainer()
                publication.pending!!.put("bytes", bytes).put("hardPath", archivePath)
            }
            record(m.ordinal, result, parent)
            extracted++
        }

        /**
         * A decoder can return as little as 512 bytes at a time. On shared storage every write is a separate
         * call to the system, and SFTP sends a request for each, so small pieces are collected first. Cancel,
         * Pause and progress go by time, because slow storage can take minutes for a few megabytes.
         */
        private suspend fun copyBounded(input: InputStream, target: java.io.OutputStream, rel: String) {
            val out = target.buffered(WRITE_BYTES)
            val buf = ByteArray(Transfer.BUFFER)
            var sinceCheck = 0L
            var checked = System.nanoTime()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > maxBytes - bytes) throw FsException(
                    FsError.INVALID, "Stopped: the archive expands to more than ${formatBytes(maxBytes)} (the limit)",
                )
                out.write(buf, 0, n)
                bytes += n
                sinceCheck += n
                val due = System.nanoTime() - checked >= CHECK_NANOS
                if (sinceCheck >= 4L shl 20 || (due && destination !is Location.Remote)) {
                    sinceCheck = 0
                    ctx.checkpoint()
                } else if (due) {
                    // A server can drop an upload that stands still, so there Pause still waits for 4 MB. Cancel doesn't.
                    currentCoroutineContext().ensureActive()
                } else continue
                progress(rel)
                checked = System.nanoTime()
            }
            // Not in a finally: the file is complete only if this last write succeeds too.
            out.flush()
            progress(rel)
        }

        private fun noLinks(): Nothing = throw Skip("Links not extracted on this storage")

        /** Remote links are never made (ADR-0013). */
        private fun canLink(dir: Location) = destination is Location.Local && fs.capabilities(dir).hardlink

        private fun linkedPath(m: RawMember) = m.linkTarget?.let { ArchivePaths.safeOrNull(it) }

        private suspend fun hardLink(rel: String, m: RawMember) {
            val targetPath = linkedPath(m) ?: throw Skip("Unsafe hard link")
            val receipt = receipts.optJSONObject(hardTargets.optString(targetPath)) ?: throw Skip("Target was not extracted")
            if (!receipt.has("sha256") || !receipt.has("length")) throw Skip("Unverified hard link target")
            val parent = parent(rel)
            val link = !linksRefused && canLink(dest.directory(parent))
            if (link && !publication.canVerifyHardLink(receipt.getLong("length"))) {
                throw Skip("Hard link verification byte limit reached")
            }
            val (name, replace) = placement(parent, ArchivePaths.nameOf(rel), m)
            val entry = (if (link) linkTo(receipt, parent, name, replace, m) else null)
                ?: copyOf(receipt, parent, name, replace, m, rel)
            record(m.ordinal, entry, parent)
            extracted++
        }

        /** Null when the storage refused the link and nothing was left behind. */
        private fun linkTo(target: JSONObject, parent: String, name: String, replace: Entry?, m: RawMember): Entry? {
            val targetParent = target.getString("parent")
            val targetName = target.getString("name")
            fun verify() {
                val current = dest.existing(targetParent, targetName)
                if (current == null || current.type != EntryType.FILE || !publication.proves(target, current)) {
                    throw Skip("Hard link target changed")
                }
            }
            return try {
                publication.link(parent, name, replace, m.ordinal, ::verify,
                    { target.matches(it, moved = true) }, hardTarget = target) { dir, temp ->
                    dest.mutate(targetParent) { from ->
                        try {
                            fs.createHardLink(dir, temp, fs.child(from, targetName))
                        } catch (e: FsException) {
                            linksRefused = e.error == FsError.ACCESS_DENIED || e.error == FsError.UNSUPPORTED
                            throw e
                        }
                    }
                }
            } catch (e: FsException) {
                if (!linksRefused || publication.pending != null) throw e
                null
            }
        }

        /** Copies the file that this job extracted earlier. Its digest must still be the one verified then. */
        private suspend fun copyOf(
            target: JSONObject, parent: String, name: String, replace: Entry?, m: RawMember, rel: String,
        ): Entry {
            val source = dest.existing(target.getString("parent"), target.getString("name"))
            if (source == null || source.type != EntryType.FILE || (source.size != null && source.size != target.getLong("length"))) {
                throw Skip("Hard link target changed")
            }
            return publication.file(parent, name, replace, m.ordinal, m.modified, m.mode) { out ->
                val digest = MessageDigest.getInstance("SHA-256")
                SignOfLife.reading(dest.readBack(source)).use { copyBounded(DigestInputStream(it, digest), out, rel) }
                if (Transfer.hex(digest.digest()) != target.getString("sha256")) {
                    throw FsException(FsError.IO, "Hard link target changed")
                }
                checkContainer()
                publication.pending!!.put("bytes", bytes)
            }
        }

        private suspend fun symlink(rel: String, m: RawMember) {
            if (destination !is Location.Local) noLinks()
            val target = m.linkTarget ?: throw Skip("Unreadable link target")
            ArchivePaths.linkEscape(rel, target)?.let { throw Skip(it) }
            val parent = parent(rel)
            if (!fs.capabilities(dest.directory(parent)).symlink) noLinks()
            val (name, replace) = placement(parent, ArchivePaths.nameOf(rel), m)
            if (ArchivePaths.folded(childPath(parent, name)) in linkTargets) {
                throw Skip("A published link already points to this path")
            }
            // Inspect the original sequence, including components cancelled by a later '..'.
            // A lexical reduction alone would hide an intervening symlink.
            fun targetEntry(): Entry {
                var at = parent
                var current = fs.stat(dest.directory(at))
                for (part in target.split('/')) {
                    if (current.type != EntryType.DIRECTORY) throw Skip("Unsafe link target")
                    when (part) {
                        "", "." -> Unit
                        ".." -> {
                            if (at == root) throw Skip("Link leaves destination")
                            at = ArchivePaths.parentOf(at).orEmpty()
                            current = fs.stat(dest.directory(at))
                        }
                        else -> {
                            current = dest.existing(at, part) ?: throw Skip("Missing link target")
                            if (current.type != EntryType.FILE && current.type != EntryType.DIRECTORY) {
                                throw Skip("Link target goes through a link or special file")
                            }
                            at = childPath(at, part)
                            if (current.type == EntryType.DIRECTORY) dest.ensure(at, create = false)
                        }
                    }
                }
                if (ArchivePaths.folded(at) == ArchivePaths.folded(childPath(parent, name))) throw Skip("Self-referential link")
                return current
            }
            val pinned = targetEntry().receipt()
            val entry = publication.link(parent, name, replace, m.ordinal, {
                if (!pinned.identifies(targetEntry())) conflict("Link target changed")
            }, { it.type == EntryType.SYMLINK && it.linkTarget == target }) { dir, temp ->
                fs.createSymlink(dir, temp, target)
            }
            record(m.ordinal, entry, parent)
            extracted++
        }

        private fun finishDirectories() {
            val keys = dirMeta.keys().asSequence().toList().sortedByDescending { it.count { c -> c == '/' } }
            for (rel in keys) {
                val path = childPath(root, rel)
                val entry = fs.stat(dest.directory(path))
                val values = dirMeta.getJSONArray(rel)
                dest.metadata(ArchivePaths.parentOf(path).orEmpty(), entry,
                    values.getLong(0).takeIf { it > 0 }, values.getInt(1).takeIf { it >= 0 })
            }
        }
    }
}
