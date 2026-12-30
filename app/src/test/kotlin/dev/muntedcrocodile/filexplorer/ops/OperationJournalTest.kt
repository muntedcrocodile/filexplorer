// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobRecord
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.jobs.RESUME_CONFIRMATION
import dev.muntedcrocodile.filexplorer.remote.LocalNetworkPause
import dev.muntedcrocodile.filexplorer.remote.WebDavCollections
import dev.muntedcrocodile.filexplorer.remote.webDavDeletePrefix
import dev.muntedcrocodile.filexplorer.remote.webDavIsolationName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

class OperationJournalTest {
    private val root = TestEnv.init()
    private val journal = JobJournal(root.resolve("jobs").toFile())
    private val fs = TransferTestFs(root)
    private val source = Files.createDirectory(root.resolve("source"))
    private val file = Files.writeString(source.resolve("file"), "verified")
    private val dest = Files.createDirectory(root.resolve("dest"))
    init { FileSystems.register(fs) }

    @After fun cleanup() { root.toFile().deleteRecursively() }

    /** Exercise real scoped diffs and disk replay. A JSON snapshot of worker state can hide missing paths. */
    private fun structure(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { structure(value.get(it)) }
        is JSONArray -> List(value.length()) { structure(value.get(it)) }
        is Number -> value.toLong()
        else -> value
    }

    private fun interrupt(
        kind: String, spec: JSONObject, phase: String? = null, before: Boolean = false,
        worker: FakeJobContext = FakeJobContext(), commits: Int = 1, execute: suspend (JobContext) -> Unit,
    ): FakeJobContext {
        val record = JobRecord(JobSnapshot(UUID.randomUUID().toString(), kind, "Test", JobStatus.RUNNING), spec)
        journal.write(record)
        var committed = 0
        val first = object : JobContext by worker {
            override fun saveState() {
                record.stage(state)
                journal.write(record)
            }
            override fun saveState(vararg paths: List<String>) {
                val cut = phase != null && phase == state.optJSONObject("item0")?.optString("phase")
                if (cut && before) throw CancellationException()
                record.stage(state, paths)
                journal.write(record)
                if (cut) throw CancellationException()
            }
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                record.stage(state, paths, result)
                journal.write(record)
                if (++committed >= commits) throw CancellationException()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { execute(first) } }
        val loaded = journal.load().single()
        if (!before) assertEquals(structure(first.state), structure(loaded.state))
        if (phase != null && !before) assertEquals(phase, loaded.state.getJSONObject("item0").getString("phase"))
        return FakeJobContext(recovered = true, state = loaded.state) { _, _ -> error("Repeated conflict") }
            .also { it.results.addAll(loaded.snapshot.results) }
    }

    @Test fun transferResumesAfterFileCommitWithDestinationAndPlanIntact() {
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson()))
            .put("dest", dest.loc().toJson()).put("move", true)
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        assertTrue(Files.exists(file))
        runBlocking { TransferJob.run(spec, next) }
        assertFalse(Files.exists(source))
        assertEquals("verified", Files.readString(dest.resolve("source/file")))
    }

    @Test fun subMillisecondSourceVersionSurvivesTheJournal() {
        val raw = 133_700_000_000_000_001L
        var write = raw
        var change = raw
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location): Entry {
                val current = super.stat(location)
                return if (location == file.loc()) current.copy(smbWriteTime = write, smbChangeTime = change)
                else current
            }
        })
        val spec = move(file)
        val recovered = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        val observed = recovered.state.getJSONArray("plan").getJSONObject(0)
        assertEquals(raw, observed.getLong("smbWriteTime"))
        assertEquals(raw, observed.getLong("smbChangeTime"))
        write++
        change++
        runBlocking { TransferJob.run(spec, recovered) }
        assertEquals(ItemOutcome.FAILED, recovered.results.last().outcome)
        assertTrue(Files.exists(file))
    }

    @Test fun deleteClearsPendingIntentAndKeepsRecreatedFile() {
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(source.loc()))) }
        val next = interrupt(DeleteJob.kind, spec) { DeleteJob.run(spec, it) }
        assertFalse(next.state.has("deleting"))
        Files.writeString(file, "new")
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals("new", Files.readString(file))
    }

    /** Crash after the server accepts MOVE but before DELETE or the result commit. */
    private class Collections : FileSystem by JavaIoFileSystem, WebDavCollections {
        val original = Location.Remote(UUID.randomUUID().toString(), "/folder")
        val unrelated = webDavIsolationName(original.name)
        val folders = mutableSetOf(original.name, unrelated)
        lateinit var isolated: String
        var restores = 0
        var deletes = 0
        var failure: FsException? = null
        override fun handles(location: Location) = location is Location.Remote && location.connectionId == original.connectionId
        override fun isWebDav(location: Location.Remote) = handles(location)
        override fun capabilities(location: Location) = Capabilities()
        override fun stat(location: Location): Entry {
            failure?.let { throw it }
            if (location.name !in folders) throw FsException(FsError.NOT_FOUND, "missing")
            return Entry(location, location.name, EntryType.DIRECTORY, etag = "\"confirmed\"")
        }
        override fun parent(location: Location): Location? = null
        override fun list(dir: Location) = Listing(emptyList())
        override fun delete(location: Location, isolationName: String, expected: Entry) {
            deletes++
            assertEquals(original, location)
            assertEquals(stat(original), expected)
            assertTrue(folders.add(isolationName))
            assertTrue(folders.remove(original.name))
            isolated = isolationName
            throw CancellationException()
        }
        override fun restoreCollection(original: Location.Remote, isolationName: String) {
            restores++
            assertEquals(this.original, original)
            assertEquals(isolated, isolationName)
            assertTrue(folders.add(original.name))
            assertTrue(folders.remove(isolationName))
        }
    }

    private fun interruptedCollection(dav: Collections): Pair<JSONObject, FakeJobContext> {
        FileSystems.register(dav)
        val spec = runBlocking { Operations.prepareDelete(listOf(dav.stat(dav.original))) }
        val next = interrupt(DeleteJob.kind, spec) { DeleteJob.run(spec, it) }
        val intent = next.state.getJSONObject("isolation")
        assertEquals(dav.original.path, intent.getString("original"))
        assertEquals(webDavDeletePrefix(dav.original.name), intent.getString("prefix"))
        assertEquals(dav.isolated, intent.getString("hidden"))
        return spec to next
    }

    @Test fun restoreOnlyTheExactWebDavSiblingAfterJournalReplay() {
        val dav = Collections()
        val (spec, next) = interruptedCollection(dav)
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals(1, dav.deletes)
        assertEquals(1, dav.restores)
        assertEquals(setOf(dav.original.name, dav.unrelated), dav.folders)
        assertEquals(ItemOutcome.FAILED, next.results.single().outcome)
        assertTrue(next.results.single().message!!.contains("Restored"))
        assertFalse(next.state.has("isolation"))
    }

    /** What a connection reports while Android does not allow access to the local network. */
    private fun blocked() = FsException(FsError.DISCONNECTED, "Not allowed",
        LocalNetworkPause("Allow it, then choose Resume."))

    private fun assertPausesForPermission(run: suspend () -> Unit) {
        val failure = assertThrows(FsException::class.java) { runBlocking { run() } }
        assertEquals("Allow it, then choose Resume.",
            (failure.cause as LocalNetworkPause).prompt)
    }

    @Test fun anInterruptedDeleteWaitsForThePermissionAndThenRestoresTheFolder() {
        val dav = Collections()
        val (spec, next) = interruptedCollection(dav)
        dav.failure = blocked()
        assertPausesForPermission { DeleteJob.run(spec, next) }
        assertTrue(next.results.isEmpty())
        assertEquals(dav.isolated, next.state.getJSONObject("isolation").getString("hidden"))
        dav.failure = null
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals(1, dav.restores)
        assertEquals(setOf(dav.original.name, dav.unrelated), dav.folders)
        assertTrue(next.results.single().message!!.contains("Restored"))
    }

    @Test fun anInterruptedCopyWaitsForThePermissionAndThenFinishes() {
        val other = Files.writeString(source.resolve("other"), "second")
        val spec = move(source).put("move", false)
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        var allowed = false
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location): Entry =
                if (!allowed && location == dest.loc()) throw blocked() else super.stat(location)
        })
        assertPausesForPermission { TransferJob.run(spec, next) }
        allowed = true
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("verified", Files.readString(dest.resolve("source/file")))
        assertEquals("second", Files.readString(dest.resolve("source/${other.fileName}")))
    }

    @Test fun recreatedWebDavFolderBlocksRestoreAndReportsBothNames() {
        val dav = Collections()
        val (spec, next) = interruptedCollection(dav)
        dav.folders.add(dav.original.name)
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals(0, dav.restores)
        assertEquals(setOf(dav.original.name, dav.unrelated, dav.isolated), dav.folders)
        val result = next.results.single()
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertTrue(result.message!!.contains(dav.original.path) && result.message.contains(dav.isolated))
    }

    @Test fun twoMissingWebDavNamesCannotProveTheDeleteCommitted() {
        val dav = Collections()
        val (spec, next) = interruptedCollection(dav)
        dav.folders.remove(dav.isolated)
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals(0, dav.restores)
        assertEquals(setOf(dav.unrelated), dav.folders)
        assertEquals(ItemOutcome.FAILED, next.results.single().outcome)
        assertTrue(next.results.single().message!!.contains(dav.original.path))
        assertTrue(next.results.single().message!!.contains(dav.isolated))
    }

    @Test fun corruptWebDavIntentNeverMovesAnotherFolder() {
        val dav = Collections()
        val (spec, next) = interruptedCollection(dav)
        next.state.getJSONObject("isolation").put("hidden", "../other")
        val failure = assertThrows(FsException::class.java) { runBlocking { DeleteJob.run(spec, next) } }
        assertEquals(FsError.INVALID, failure.error)
        assertEquals(0, dav.restores)
        assertEquals(setOf(dav.unrelated, dav.isolated), dav.folders)
    }

    @Test fun webDavMoveKeepsTheSourceFolderAcrossJournalReplay() {
        val dav = Collections()
        FileSystems.register(dav)
        val spec = JSONObject().put("sources", JSONArray().put(dav.original.toJson()))
            .put("dest", dest.loc().toJson()).put("move", true)
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        assertTrue(next.results.single().message!!.contains("Source folder kept"))
        runBlocking { TransferJob.run(spec, next) }
        assertTrue(Files.isDirectory(dest.resolve(dav.original.name)))
        assertEquals(0, dav.deletes)
        assertEquals(1, next.results.size)
    }

    private fun move(vararg inputs: java.nio.file.Path) = JSONObject().put("sources", JSONArray(inputs.map { it.loc().toJson() }))
        .put("dest", dest.loc().toJson()).put("move", true)

    @Test fun doneOutcomeWithoutItsDurableResultStopsSourceDeletion() {
        val spec = move(file)
        val recovered = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        recovered.results.clear()
        val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, recovered) } }
        assertEquals(FsError.INVALID, failure.error)
        assertTrue(Files.exists(file))
    }

    @Test fun missingFailureOrSkipResultInvalidatesTheCheckpoint() {
        val spec = move(file)
        val recovered = interrupt(TransferJob.kind, spec, "writing") { TransferJob.run(spec, it) }
        recovered.state.remove("item0")
        for (outcome in listOf("FAILED", "CHANGED", "SKIPPED")) {
            recovered.state.getJSONObject("outcomes").put("0", outcome)
            val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, recovered) } }
            assertTrue(failure.cause is dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint)
            assertTrue(Files.exists(file))
            assertFalse(Files.exists(dest.resolve("file")))
        }
    }

    @Test fun changedKeepBothFolderStopsBeforeUnrelatedRoot() {
        Files.createDirectory(dest.resolve("source"))
        val other = Files.writeString(root.resolve("other"), "later")
        val spec = move(source, other)
        val worker = FakeJobContext { _, _ -> ConflictDecision(ConflictChoice.KEEP_BOTH) }
        val next = interrupt(TransferJob.kind, spec, worker = worker) { TransferJob.run(spec, it) }
        val chosen = dest.resolve("source (1)")
        assertEquals("verified", Files.readString(chosen.resolve("file")))
        Files.move(chosen, dest.resolve("old"))
        Files.createDirectory(chosen)
        val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, next) } }
        assertTrue(failure.cause is dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint)
        assertTrue(Files.exists(file))
        assertTrue(Files.exists(other))
        assertFalse(Files.exists(dest.resolve("other")))
        assertEquals(1, next.results.size)
    }

    @Test fun replacedPathAddressedKeepBothFolderPausesAsRecoveryUncertain() {
        val dav = PathAddressedFs().also { FileSystems.register(it) }
        Files.createDirectory(dest.resolve("source"))
        val other = Files.writeString(root.resolve("other"), "later")
        val spec = move(source, other).put("move", false).put("dest", dav.at(dest).toJson())
        val worker = FakeJobContext { _, _ -> ConflictDecision(ConflictChoice.KEEP_BOTH) }
        val next = interrupt(TransferJob.kind, spec, worker = worker) { TransferJob.run(spec, it) }
        val chosen = dest.resolve("source (1)")
        assertEquals("verified", Files.readString(chosen.resolve("file")))
        // Same path, new collection: only its ETag and modification time differ.
        Files.move(chosen, dest.resolve("old"))
        Files.createDirectory(chosen)
        Files.setLastModifiedTime(chosen, java.nio.file.attribute.FileTime.fromMillis(1_000))
        // Without the user's Resume every replay pauses again and changes nothing.
        repeat(2) {
            val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, next) } }
            val cause = failure.cause as dev.muntedcrocodile.filexplorer.jobs.ConfirmableCheckpoint
            assertEquals("Folder source (1) can't be confirmed on this server. Resume uses the folder now at this path.",
                cause.prompt)
            assertEquals(listOf("0"), cause.requested)
            assertTrue(Files.exists(other))
            assertFalse(Files.exists(dest.resolve("other")))
            assertEquals(emptyList<String>(), Files.list(chosen).use { it.toList() }.map { it.fileName.toString() })
            assertEquals(1, next.results.size)
        }
        // Resume confirms once: the job continues with the folder now at that path.
        next.state.put(RESUME_CONFIRMATION, given("0"))
        runBlocking { TransferJob.run(spec, next) }
        assertFalse(next.state.has(RESUME_CONFIRMATION))
        assertEquals("later", Files.readString(dest.resolve("other")))
        assertEquals("verified", Files.readString(dest.resolve("old/file")))
        assertEquals("verified", Files.readString(file))
        assertTrue(next.results.none { it.outcome == ItemOutcome.FAILED })
        val rebound = next.state.getJSONObject("item0").getJSONObject("final")
        assertEquals(dav.stat(dav.at(chosen)).etag, rebound.getString("etag"))
    }

    private fun given(vararg keys: String) = JSONObject().put("given", JSONArray(keys.toList()))

    @Test fun confirmingOneNamedFolderNeverAcceptsAnotherRootsSwappedFolder() {
        val dav = PathAddressedFs().also { FileSystems.register(it) }
        val second = Files.createDirectory(root.resolve("second"))
        Files.writeString(second.resolve("file"), "second")
        Files.createDirectory(dest.resolve("source"))
        Files.createDirectory(dest.resolve("second"))
        val other = Files.writeString(root.resolve("other"), "later")
        // Plan keys: 0 source, 1 source/file, 2 second, 3 second/file, 4 other.
        val spec = move(source, second, other).put("move", false).put("dest", dav.at(dest).toJson())
        val worker = FakeJobContext { _, _ -> ConflictDecision(ConflictChoice.KEEP_BOTH) }
        val next = interrupt(TransferJob.kind, spec, worker = worker, commits = 2) { TransferJob.run(spec, it) }
        for (name in listOf("source (1)", "second (1)")) {
            val chosen = dest.resolve(name)
            Files.move(chosen, dest.resolve("old $name"))
            Files.createDirectory(chosen)
        }
        fun pause(): dev.muntedcrocodile.filexplorer.jobs.ConfirmableCheckpoint {
            val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, next) } }
            assertFalse(Files.exists(dest.resolve("other")))
            return failure.cause as dev.muntedcrocodile.filexplorer.jobs.ConfirmableCheckpoint
        }
        val both = pause()
        assertEquals("Folders source (1) and second (1) can't be confirmed on this server. " +
            "Resume uses these folders as they are now at these paths.", both.prompt)
        assertEquals(listOf("0", "2"), both.requested)
        // A confirmation that named only the first root's folder leaves the second unconfirmed.
        next.state.put(RESUME_CONFIRMATION, given("0"))
        val rest = pause()
        assertEquals("Folder second (1) can't be confirmed on this server. Resume uses the folder now at this path.",
            rest.prompt)
        assertEquals(listOf("2"), rest.requested)
        assertEquals(listOf("0"), rest.given)
        assertEquals(emptyList<String>(), Files.list(dest.resolve("second (1)")).use { it.toList() })
        next.state.put(RESUME_CONFIRMATION, given("0", "2"))
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("later", Files.readString(dest.resolve("other")))
        assertEquals("second", Files.readString(dest.resolve("old second (1)/file")))
    }

    @Test fun interruptedNativeDirectoryMoveCannotCarryNewDescendants() {
        val nested = Files.createDirectory(source.resolve("nested"))
        FileSystems.register(object : TransferTestFs(root) {
            override fun capabilities(location: Location) = super.capabilities(location).copy(nativeMove = true)
            override fun move(location: Location, newParent: Location, newName: String): Location =
                error("Replayed a whole directory move")
        })
        val spec = move(source)
        val recovered = interrupt(TransferJob.kind, spec, "moving") { TransferJob.run(spec, it) }
        val late = Files.writeString(nested.resolve("late"), "new")
        runBlocking { TransferJob.run(spec, recovered) }
        assertEquals("new", Files.readString(late))
        assertFalse(Files.exists(dest.resolve("source/nested/late")))
    }

    @Test fun deleteResultAndOutcomeMustAgreeBeforeTheNextRemoval() {
        val spec = runBlocking { Operations.prepareDelete(listOf(fs.stat(source.loc()))) }
        val recovered = interrupt(DeleteJob.kind, spec) { DeleteJob.run(spec, it) }
        for (history in listOf(emptyList(), listOf(ItemResult("source/file", ItemOutcome.SKIPPED)),
                listOf(ItemResult("different", ItemOutcome.DONE)))) {
            recovered.results.clear()
            recovered.results.addAll(history)
            val failure = assertThrows(FsException::class.java) { runBlocking { DeleteJob.run(spec, recovered) } }
            assertEquals(FsError.INVALID, failure.error)
            assertTrue(Files.isDirectory(source))
        }
    }

    @Test fun unacknowledgedRemoteWriteKeepsItsRecordedNameEvenWhenMissing() {
        val remote = Location.Remote(UUID.randomUUID().toString(), "/target")
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) =
                location is Location.Remote && location.connectionId == remote.connectionId
            override fun capabilities(location: Location) = Capabilities(write = true, publishNoReplace = true)
            override fun child(dir: Location, name: String) = remote.copy(path = "/target/$name")
            override fun stat(location: Location): Entry {
                if (location == remote) return Entry(remote, "target", EntryType.DIRECTORY)
                throw FsException(FsError.NOT_FOUND, "not visible")
            }
            override fun createFile(dir: Location, name: String): Location = error("Replayed a remote write")
        })
        val spec = move(file).put("dest", remote.toJson())
        val next = interrupt(TransferJob.kind, spec, phase = "writing") { TransferJob.run(spec, it) }
        val original = next.state.getJSONObject("item0").getString("stageName")
        runBlocking { TransferJob.run(spec, next) }
        assertTrue(Files.exists(file))
        assertEquals(original, next.state.getJSONObject("item0").getString("stageName"))
        assertEquals(ItemOutcome.FAILED, next.results.single().outcome)
        assertTrue(next.results.single().message!!.contains(original))
    }

    @Test fun plannedDoneResultWithoutAnOutcomeVetoesReplayBeforeAnyWrite() {
        val spec = move(file)
        interrupt(TransferJob.kind, spec, phase = "writing", before = true) { TransferJob.run(spec, it) }
        val record = journal.load().single()
        assertTrue(record.state.has("plan"))
        assertFalse(record.state.getJSONObject("outcomes").has("0"))
        record.stage(item = ItemResult("file", ItemOutcome.DONE))
        journal.write(record)
        val loaded = journal.load().single()
        val next = FakeJobContext(recovered = true, state = loaded.state)
        next.results.addAll(loaded.snapshot.results)
        val error = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(loaded.spec, next) } }
        assertEquals(FsError.INVALID, error.error)
        assertTrue(Files.exists(file))
        assertFalse(Files.exists(dest.resolve("file")))
    }

    @Test fun oldDoneResultWithoutReceiptNeverReplays() {
        val spec = move(file)
        val record = JobRecord(JobSnapshot(UUID.randomUUID().toString(), TransferJob.kind, "Legacy", JobStatus.RUNNING), spec)
        journal.write(record)
        record.stage(item = ItemResult("file", ItemOutcome.DONE))
        journal.write(record)
        val loaded = journal.load().single()
        val next = FakeJobContext(recovered = true, state = loaded.state)
        next.results.addAll(loaded.snapshot.results)
        runBlocking { TransferJob.run(loaded.spec, next) }
        assertTrue(Files.exists(file))
        assertFalse(Files.exists(dest.resolve("file")))
        assertEquals(ItemOutcome.SKIPPED, next.results.last().outcome)
    }

    @Test fun ambiguousDoneFolderDoesNotMoveNewDescendants() {
        val spec = move(source)
        val record = JobRecord(JobSnapshot(UUID.randomUUID().toString(), TransferJob.kind, "Legacy", JobStatus.RUNNING), spec)
        journal.write(record)
        record.stage(item = ItemResult("source", ItemOutcome.DONE))
        journal.write(record)
        Files.createDirectory(dest.resolve("source"))
        val loaded = journal.load().single()
        val next = FakeJobContext(recovered = true, state = loaded.state)
        next.results.addAll(loaded.snapshot.results)
        runBlocking { TransferJob.run(loaded.spec, next) }
        assertTrue(Files.exists(file))
        assertFalse(Files.exists(dest.resolve("source/file")))
        assertEquals(ItemOutcome.SKIPPED, next.results.last().outcome)
    }

    @Test fun doneReceiptNeverAuthorizesAReplacementWithTheSameNameBytesAndTime() {
        val spec = move(file)
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        val time = Files.getLastModifiedTime(file)
        Files.move(file, source.resolve("original"))
        Files.setLastModifiedTime(Files.writeString(file, "verified"), time)
        runBlocking { TransferJob.run(spec, next) }
        assertTrue(Files.exists(file))
        assertEquals(ItemOutcome.FAILED, next.results.last().outcome)
    }

    @Test fun damageAnywhereStopsBeforeEvenTheFirstMutation() {
        val second = Files.writeString(source.resolve("other"), "two")
        val spec = move(file, second)
        val next = interrupt(TransferJob.kind, spec, phase = "writing") { TransferJob.run(spec, it) }
        val mutations = listOf<(JSONObject) -> Unit>(
            { it.put("item1", "invalid") },
            { it.put("item1", JSONObject().put("phase", "published").put("name", "other")) },
            { it.put("item-1", JSONObject()) },
            { it.getJSONObject("item0").put("stageName", 8) },
            { it.getJSONObject("item0").put("phase", "unknown") },
            { it.getJSONArray("plan").getJSONObject(1).put("parent", "0") },
            { it.getJSONArray("plan").getJSONObject(1).put("size", "3") },
            { it.getJSONObject("outcomes").put("1", "DONE") },
            { it.getJSONObject("outcomes").put("02", "FAILED") },
        )
        for (corrupt in mutations) {
            val context = FakeJobContext(recovered = true, state = JSONObject(next.state.toString()).also(corrupt))
            val e = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, context) } }
            assertEquals(FsError.INVALID, e.error)
            assertTrue(Files.exists(file) && Files.exists(second))
            assertEquals(0, dest.toFile().list()!!.size)
        }
    }

    @Test fun stageNameIsDurableBeforeWriteAndNeverReassignedOverUnknownData() {
        val spec = move(file)
        val next = interrupt(TransferJob.kind, spec, phase = "writing") { TransferJob.run(spec, it) }
        val receipt = next.state.getJSONObject("item0")
        val path = Files.writeString(dest.resolve(receipt.getString("stageName")), "partial")
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("partial", Files.readString(path))
        assertEquals(path.fileName.toString(), receipt.getString("stageName"))
        assertEquals(ItemOutcome.FAILED, next.results.single().outcome)
        assertTrue(Files.exists(file))
    }

    private fun interruptedVisibleCopy(complete: Boolean) {
        val spec = move(file)
        val target = dest.resolve("file")
        FileSystems.register(object : TransferTestFs(root) {
            override fun capabilities(location: Location) = super.capabilities(location).copy(publishByCopy = true)
            override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location {
                val before = journal.load().single().state.getJSONObject("item0")
                assertEquals("publishing", before.getString("phase"))
                assertEquals(newName, before.getString("name"))
                Files.createFile(target)
                onCreated(stat(target.loc()))
                val created = journal.load().single().state.getJSONObject("item0").getJSONObject("created")
                assertEquals(stat(target.loc()).inode, created.getLong("inode"))
                if (complete) {
                    Files.writeString(target, Files.readString(file))
                    delete(staged)
                }
                throw CancellationException()
            }
        })
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        assertTrue(Files.exists(file))
        runBlocking { TransferJob.run(spec, next) }
        assertEquals(!complete, Files.exists(file))
        assertEquals(if (complete) "verified" else "", Files.readString(target))
        assertEquals(if (complete) ItemOutcome.DONE else ItemOutcome.FAILED, next.results.single().outcome)
    }

    @Test fun incompleteVisibleCopyKeepsAllNames() = interruptedVisibleCopy(false)
    @Test fun completeVisibleCopyRecoversWithItsNewInode() = interruptedVisibleCopy(true)

    @Test fun replacementIdentityIsDurableBeforeBackupRemoval() {
        val target = Files.writeString(dest.resolve("file"), "original")
        var checked = false
        FileSystems.register(object : TransferTestFs(root) {
            override fun delete(location: Location) {
                if (location.name.startsWith(".fx-backup-")) {
                    val receipt = journal.load().single().state.getJSONObject("item0")
                    assertEquals("publishing", receipt.getString("phase"))
                    assertEquals(location.name, receipt.getString("backup"))
                    assertEquals(stat(target.loc()).inode, receipt.getJSONObject("created").getLong("inode"))
                    checked = true
                }
                super.delete(location)
            }
        })
        val spec = move(file)
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        assertTrue(checked)
        runBlocking { TransferJob.run(spec, next) }
        assertFalse(Files.exists(file))
        assertEquals("verified", Files.readString(target))
    }

    @Test fun ambiguousPublisherRollbackNeverSendsASecondMove() {
        val target = Files.writeString(dest.resolve("file"), "old")
        val spec = move(file)
        FileSystems.register(object : TransferTestFs(root) {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                Files.move(target, dest.resolve(backupName))
                requireNotNull(beforeRollback).invoke()
                throw FsException(FsError.IO, "Rollback timed out")
            }
            override fun restoreBackupExclusive(backup: Entry, name: String) = error("Second rollback")
        })
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        runBlocking { TransferJob.run(spec, next) }
        val backup = next.state.getJSONObject("item0").getString("backup")
        assertEquals("old", Files.readString(dest.resolve(backup)))
        assertFalse(Files.exists(target))
        assertTrue(Files.exists(file))
        assertEquals(ItemOutcome.FAILED, next.results.single().outcome)
        assertTrue(next.results.single().message!!.contains(backup))
        assertTrue(next.results.single().message!!.contains("file"))
    }

    /** The app dies after the rollback intent is saved. Nothing tells whether the original was put back. */
    private fun deathDuringRollback(onRestore: (TransferTestFs, Entry, String) -> Unit): Pair<FakeJobContext, String> {
        val target = Files.writeString(dest.resolve("file"), "old")
        val spec = move(file)
        FileSystems.register(object : TransferTestFs(root) {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                Files.move(target, dest.resolve(backupName))
                requireNotNull(beforeRollback).invoke()
                throw CancellationException()
            }
            override fun restoreBackupExclusive(backup: Entry, name: String) = onRestore(fs, backup, name)
            override fun stat(location: Location): Entry {
                if (unreachable) throw FsException(FsError.IO, "No answer")
                return super.stat(location)
            }
        })
        val recovered = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        val receipt = recovered.state.getJSONObject("item0")
        assertEquals("restoring", receipt.getString("phase"))
        val backup = receipt.getString("backup")
        beforeResume(backup)
        runBlocking { TransferJob.run(spec, recovered) }
        assertEquals(ItemOutcome.FAILED, recovered.results.single().outcome)
        assertEquals("verified", Files.readString(file))
        return recovered to backup
    }
    private var beforeResume: (String) -> Unit = {}
    private var unreachable = false

    @Test fun aRestoreThatArrivedAfterAllDoesNotNameTheBackup() {
        val (job, backup) = deathDuringRollback { fs, entry, name ->
            fs.restoreBackupExclusive(entry, name)
            throw FsException(FsError.NOT_FOUND, "Not found: ${entry.name}")
        }
        assertEquals("old", Files.readString(dest.resolve("file")))
        val message = job.results.single().message!!
        assertTrue(message, message.startsWith("The original should be back under its own name. Check file. Source kept."))
        assertFalse(message, message.contains(backup))
    }

    @Test fun aRestoreThatHasCopiedButNotDeletedNamesBothFiles() {
        val (job, backup) = deathDuringRollback { _, entry, name ->
            Files.copy(dest.resolve(entry.name), dest.resolve(name))
            throw FsException(FsError.EXISTS, "Already exists: $name")
        }
        val message = job.results.single().message!!
        assertTrue(message, message.startsWith("Restore unconfirmed. Check file.") && "The old file may be $backup, the new one .fx-stage-" in message)
    }

    @Test fun aRestoreWhoseNamesCannotBeLookedUpNamesBothFiles() {
        val (job, backup) = deathDuringRollback { fs, entry, name ->
            fs.restoreBackupExclusive(entry, name)
            unreachable = true
            throw FsException(FsError.IO, "Timed out")
        }
        val message = job.results.single().message!!
        assertTrue(message, message.startsWith("Restore unconfirmed. Check file.") && "The old file may be $backup, the new one .fx-stage-" in message)
    }

    /** The second link is removed after a restart, unless it was edited in the meantime or the job never saw it. */
    private fun hardLinksAcrossARestart(edit: Boolean = false, dies: Boolean = false): List<ItemOutcome> {
        val other = Files.createLink(source.resolve("other"), file)
        Thread.sleep(20)
        var dying = dies
        FileSystems.register(object : LinkTimesFs(root) {
            override fun delete(location: Location) {
                super.delete(location)
                if (dying) {
                    dying = false
                    throw CancellationException()
                }
            }
        })
        val spec = runBlocking { Operations.prepareDelete(listOf(FileSystems.of(source.loc()).stat(source.loc()))) }
        Thread.sleep(20)
        val next = interrupt(DeleteJob.kind, spec) { DeleteJob.run(spec, it) }
        val left = listOf(file, other).single { Files.exists(it) }
        if (edit) {
            val time = Files.getLastModifiedTime(left)
            Thread.sleep(20)
            Files.writeString(left, "modified")
            Files.setLastModifiedTime(left, time)
        }
        runBlocking { DeleteJob.run(spec, next) }
        assertEquals(edit || dies, Files.exists(left))
        if (edit) assertEquals("modified", Files.readString(left))
        return next.results.map { it.outcome }
    }

    private val refused = listOf(ItemOutcome.DONE, ItemOutcome.FAILED, ItemOutcome.SKIPPED)
    @Test fun aRestartBetweenTwoHardLinksRemovesBoth() = assertEquals(List(3) { ItemOutcome.DONE }, hardLinksAcrossARestart())
    @Test fun aHardLinkEditedAfterARestartIsKept() = assertEquals(refused, hardLinksAcrossARestart(edit = true))
    @Test fun aHardLinkIsKeptWhenTheAppDiedBeforeItLooked() = assertEquals(refused, hardLinksAcrossARestart(dies = true))

    @Test fun resumePutsBackAnOriginalWhoseRollbackWasInterrupted() {
        var restores = 0
        val (job, backup) = deathDuringRollback { fs, entry, name -> restores++; fs.restoreBackupExclusive(entry, name) }
        assertEquals(1, restores)
        assertEquals("old", Files.readString(dest.resolve("file")))
        assertFalse(Files.exists(dest.resolve(backup)))
        assertTrue(job.results.single().message!!.contains("Restored file"))
    }

    @Test fun aRetriedRollbackThatFailsNamesTheBackup() {
        val (job, backup) = deathDuringRollback { _, _, _ -> throw FsException(FsError.IO, "Timed out") }
        assertTrue(job.results.single().message!!.contains(backup))
        assertEquals("old", Files.readString(dest.resolve(backup)))
        assertFalse(Files.exists(dest.resolve("file")))
    }

    @Test fun aRollbackIsNotRetriedOverATakenName() {
        beforeResume = { Files.writeString(dest.resolve("file"), "newer") }
        val (job, backup) = deathDuringRollback { _, _, _ -> error("Restored over a taken name") }
        assertEquals("newer", Files.readString(dest.resolve("file")))
        assertEquals("old", Files.readString(dest.resolve(backup)))
        assertTrue(job.results.single().message!!.contains(backup))
    }

    @Test fun aRollbackIsNotRetriedWithAnotherBackup() {
        beforeResume = {
            Files.move(dest.resolve(it), root.resolve("original"))
            Files.writeString(dest.resolve(it), "not the original")
        }
        val (job, backup) = deathDuringRollback { _, _, _ -> error("Restored another file") }
        assertFalse(Files.exists(dest.resolve("file")))
        assertEquals("not the original", Files.readString(dest.resolve(backup)))
        assertTrue(job.results.single().message!!.contains(backup))
    }

    @Test fun aRollbackThatHadFinishedIsNotRepeated() {
        beforeResume = { Files.move(dest.resolve(it), dest.resolve("file")) }
        val (job, _) = deathDuringRollback { _, _, _ -> error("Second rollback") }
        assertEquals("old", Files.readString(dest.resolve("file")))
        val stage = Files.list(dest).use { it.toList() }.map { it.fileName.toString() }.single { it.startsWith(".fx-stage-") }
        assertEquals("Restored file after interrupted publication. Source kept. Check $stage.", job.results.single().message)
    }

    @Test fun renameReceiptRejectsASameSizeSubstituteBeforeMetadata() {
        val target = dest.resolve("file")
        FileSystems.register(object : TransferTestFs(root) {
            override fun publishNoReplace(staged: Location, newName: String): Location {
                val result = super.publishNoReplace(staged, newName)
                Files.move(target, dest.resolve("published"))
                Files.writeString(target, "switched")
                return result
            }
            override fun setModified(location: Location, millis: Long): Boolean = error("Changed unrelated metadata")
        })
        val spec = move(file).put("move", false)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec, job) }
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertEquals("switched", Files.readString(target))
        assertEquals("verified", Files.readString(file))
    }

    @Test fun interruptedReplacementRestoresTheBackupExclusively() {
        val target = Files.writeString(dest.resolve("file"), "old")
        val spec = move(file)
        // Preserve the stage as a process death would, bypassing worker cleanup.
        FileSystems.register(object : TransferTestFs(root) {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                Files.move(target, dest.resolve(backupName))
                throw CancellationException()
            }
        })
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        assertFalse(Files.exists(target))
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("old", Files.readString(target))
        assertTrue(Files.exists(file))
        assertTrue(next.results.single().message!!.contains("Restored"))
    }

    /** The restore intent is durable, but the job paused before it sent the restore. */
    private fun restorePausedBeforeItStarted(completeElsewhere: Boolean) {
        val target = Files.writeString(dest.resolve("file"), "old")
        val spec = move(file)
        FileSystems.register(object : TransferTestFs(root) {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                Files.move(target, dest.resolve(backupName))
                throw CancellationException()
            }
        })
        val interrupted = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        val record = journal.load().single()
        fun phase() = journal.load().single().state.getJSONObject("item0").getString("phase")
        var unavailable = true
        var restores = 0
        FileSystems.register(object : TransferTestFs(root) {
            override fun stat(location: Location): Entry {
                if (unavailable && location == dest.loc() && phase() == "restoring")
                    throw FsException(FsError.IO, "Folder unavailable")
                return super.stat(location)
            }
            override fun restoreBackupExclusive(backup: Entry, name: String) {
                restores++
                assertEquals("restoring", phase())
                super.restoreBackupExclusive(backup, name)
            }
        })
        fun durable(worker: FakeJobContext) = object : JobContext by worker {
            override fun saveState(vararg paths: List<String>) {
                record.stage(state, paths)
                journal.write(record)
            }
        }
        val failure = assertThrows(FsException::class.java) {
            runBlocking { TransferJob.run(spec, durable(interrupted)) }
        }
        assertTrue(failure.cause is dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint)
        assertEquals(0, restores)
        assertEquals("restoring", phase())
        unavailable = false
        val state = journal.load().single().state
        if (completeElsewhere) Files.move(dest.resolve(state.getJSONObject("item0").getString("backup")), target)
        val next = FakeJobContext(recovered = true, state = state) { _, _ -> error("Repeated conflict") }
        runBlocking { TransferJob.run(spec, durable(next)) }
        assertEquals(if (completeElsewhere) 0 else 1, restores)
        assertEquals("old", Files.readString(target))
        assertTrue(Files.exists(file))
    }

    @Test fun restorePausedBeforeItStartedIsRetriedOnResume() = restorePausedBeforeItStarted(false)
    @Test fun resumeWithTheOriginalAlreadyBackRestoresNothing() = restorePausedBeforeItStarted(true)

    @Test fun replacedBackupIsKeptAndBothNamesAreReported() {
        val target = Files.writeString(dest.resolve("file"), "old")
        val spec = move(file)
        FileSystems.register(object : TransferTestFs(root) {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                Files.move(target, dest.resolve(backupName))
                throw CancellationException()
            }
        })
        val next = interrupt(TransferJob.kind, spec) { TransferJob.run(spec, it) }
        val name = next.state.getJSONObject("item0").getString("backup")
        val backup = dest.resolve(name)
        Files.move(backup, dest.resolve("original"))
        Files.writeString(backup, "new")
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("new", Files.readString(backup))
        assertFalse(Files.exists(target))
        assertTrue(Files.exists(file))
        val message = next.results.single().message!!
        assertTrue(message.contains(name) && message.contains("file"))
    }

    private fun keepBoth(before: Boolean) {
        val existing = Files.createDirectory(dest.resolve("source"))
        val other = Files.writeString(root.resolve("file"), "other")
        val spec = move(source, file, other).put("move", false)
        val worker = FakeJobContext { _, _ -> ConflictDecision(ConflictChoice.KEEP_BOTH) }
        val loaded = interrupt(TransferJob.kind, spec, "published", before, worker) { TransferJob.run(spec, it) }
        val next = FakeJobContext(recovered = true, state = loaded.state) { _, name ->
            assertEquals("file", name)
            ConflictDecision(ConflictChoice.KEEP_BOTH)
        }
        runBlocking { TransferJob.run(spec, next) }
        assertFalse(Files.exists(existing.resolve("file")))
        if (before) {
            assertFalse(Files.exists(dest.resolve("source (1)/file")))
            assertEquals(ItemOutcome.FAILED, next.results.first().outcome)
        } else assertEquals("verified", Files.readString(dest.resolve("source (1)/file")))
        assertEquals("verified", Files.readString(dest.resolve("file")))
        assertEquals("other", Files.readString(dest.resolve("file (1)")))
    }

    @Test fun repeatedNamesRecoverKeepBothAfterDurableCommit() = keepBoth(false)
    @Test fun keepBothBeforeSaveDoesNotAdoptUnconfirmedDirectory() = keepBoth(true)
}
