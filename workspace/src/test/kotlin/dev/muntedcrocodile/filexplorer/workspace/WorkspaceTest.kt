package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant
import java.time.ZoneId
import java.security.MessageDigest

class WorkspaceTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Unexpected failure ${failure.code}") }
    private fun Outcome<*>.failure() = (this as Outcome.Failed).failure
    private class Fixture(val limits: WorkspaceLimits = WorkspaceLimits()) {
        val root: Path = Files.createTempDirectory("workspace-test")
        val user: Path = Files.createDirectory(root.resolve("files"))
        val storePath: Path = root.resolve("state")
        val disk = DiskFixture()
        val registry = BackendRegistry(listOf(disk))
        var files: FileWorkspace = BackendFileWorkspace(registry)
        var controller: WorkspaceController? = null
        fun loc(path: Path) = disk.location(path)
        suspend fun open(store: WorkspaceStore = FileWorkspaceStore(storePath)): WorkspaceController {
            val result = WorkspaceController.open(files, store, limits)
            return (result as Outcome.Success).value.also { controller = it }
        }
        suspend fun reopen(): WorkspaceController { controller!!.shutdown(); return open() }
        suspend fun cleanup() { controller?.shutdown(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun fixture(limits: WorkspaceLimits = WorkspaceLimits(), block: suspend Fixture.() -> Unit) {
        val f = Fixture(limits); try { withTimeout(20_000) { f.block() } } finally { f.cleanup() }
    }
    private fun WorkspaceController.tab(id: TabId) = state.value.tabs.single { it.state.id == id }
    private suspend fun WorkspaceController.scan(id: TabId) = refresh(id).ok().await()

    @Test fun missingCommittedWorkspaceCannotSilentlyResetOnReopen() = runBlocking { fixture {
        val c = open()
        c.putBookmark(Bookmark("retained", "saved location", loc(user))).ok()
        c.shutdown()
        Files.delete(storePath.resolve("workspace.bin"))
        assertEquals(FailureCode.IO, WorkspaceController.open(files, FileWorkspaceStore(storePath)).failure().code)
        assertFalse(Files.exists(storePath.resolve("workspace.bin")))
        FileWorkspaceStore(storePath).close() // Failed open released its owner lock.
    } }

    @Test fun realTabsHistoryBookmarksAndVisibilitySurviveReopenWithoutReplay() = runBlocking { fixture {
        val a = Files.createDirectory(user.resolve("a")); val b = Files.createDirectory(user.resolve("b"))
        Files.writeString(a.resolve("item"), "value")
        var c = open(); val one = c.openTab(loc(a)).ok(); val two = c.openTab(loc(b)).ok()
        c.show(one, listOf(one, two)).ok()
        c.navigate(one, loc(b)).ok().await().also { assertTrue(it.navigationCommitted) }
        c.putBookmark(Bookmark("b", "same label is not a path", loc(a))).ok()
        val item = c.tab(two).listing.entries // independent current/history/selection
        assertEquals(0, item.size)
        c.visitHistory(one, 0).ok().await()
        val row = ListingRow.Item(c.tab(one).listing.entries.single())
        c.select(one, row, true).ok(); c.revalidateSelection(one).ok()
        val history = c.tab(one).state.navigation.history
        val enumerations = disk.closedListings
        c = reopen()
        assertEquals(enumerations, disk.closedListings)
        assertEquals(listOf(one, two), c.state.value.visible); assertEquals(one, c.state.value.active)
        assertEquals(history, c.tab(one).state.navigation.history); assertEquals(loc(b), c.tab(two).state.navigation.current)
        assertEquals(loc(a), c.state.value.bookmarks.single().location)
        assertEquals(SelectionValidity.UNVERIFIED, c.tab(one).selected.single().validity)
        assertNull(c.tab(one).state.navigation.pending)
        assertEquals(-1L, c.tab(one).state.navigation.lastShellSequence)
        assertEquals(ShellSessionState.Absent, c.tab(one).state.shell)
        assertTrue(c.tab(one).state.terminal is TerminalAvailability.Unavailable)
        assertEquals(ListingStatus.UNLOADED, c.tab(one).listing.status)
        c.openBookmark(two, "b").ok().await(); assertEquals(loc(a), c.tab(two).state.navigation.current)
    } }

    @Test fun settingsOverridesPresetsAndMalformedActualFormatsSurviveReconstruction() = runBlocking { fixture {
        var c = open(); val id = c.openTab(loc(user)).ok()
        c.editTimestampFormat(null, "%F %T").ok()
        c.setOverrides(id, ViewOverrides(sizeFormat = SizeFormat.BINARY, showHidden = false)).ok()
        c.editTimestampFormat(id, "%Y|%j").ok(); c.savePreset("technical", id).ok()
        assertEquals(FailureCode.INVALID_INPUT, c.editTimestampFormat(id, "%Q").failure().code)
        assertEquals("%Y|%j", c.tab(id).state.viewOverrides.resolve(c.state.value.defaults).timestampFormat.pattern)
        c.setDefaults(c.state.value.defaults.copy(sizeFormat = SizeFormat.EXACT_BYTES)).ok()
        c.applyPreset(id, "technical").ok()
        c.editTimestampFormat(null, "%d").ok()
        assertEquals("%Y|%j", c.tab(id).state.viewOverrides.resolve(c.state.value.defaults).timestampFormat.pattern)
        c = reopen()
        assertEquals(SizeFormat.BINARY, c.state.value.presets.single().settings.sizeFormat)
        assertEquals("%Y|%j", c.tab(id).state.viewOverrides.timestampFormat!!.pattern)
        assertEquals(FailureCode.INVALID_INPUT, c.editTimestampFormat(null, "bad%").failure().code)
        assertEquals("%d", c.state.value.defaults.timestampFormat.pattern)
        c.resetOverrides(id).ok()
        assertEquals(SizeFormat.EXACT_BYTES, c.tab(id).state.viewOverrides.resolve(c.state.value.defaults).sizeFormat)
        c.removePreset("technical").ok(); c = reopen()
        assertEquals(ViewOverrides(), c.tab(id).state.viewOverrides); assertTrue(c.state.value.presets.isEmpty())
    } }

    @Test fun rawSortAndFormatterUseActualSettingsNotRoundedDisplayValues() = runBlocking { fixture {
        Files.write(user.resolve("a"), ByteArray(1049)); Files.write(user.resolve("z"), ByteArray(1001)); Files.writeString(user.resolve(".hidden"), "x")
        val c = open(); val id = c.openTab(loc(user)).ok()
        c.setDefaults(ViewSettings(grouping = Grouping.MERGED, sort = SortOrder(ListingField.SIZE, SortDirection.DESCENDING), showHidden = false)).ok()
        val rows = c.tab(id).rows(c.state.value.defaults)
        assertTrue(rows.first() is ListingRow.Parent)
        assertEquals(listOf("a", "z"), rows.filterIsInstance<ListingRow.Item>().map { it.entry.rawName })
        assertEquals(formatSize(1049, SizeFormat.DECIMAL), formatSize(1001, SizeFormat.DECIMAL))
        c.setDefaults(c.state.value.defaults.copy(timezone = TimezoneSetting.UTC)).ok(); c.editTimestampFormat(null, "%F %T %z").ok()
        assertEquals("2026-01-01 00:00:00 +0000", c.state.value.defaults.formatTimestamp(Instant.parse("2026-01-01T00:00:00Z"), ZoneId.of("Europe/Paris")))
    } }

    @Test fun deniedAndCancelledNavigationRetainConfirmedHistoryAndSelection() = runBlocking { fixture {
        Files.writeString(user.resolve("keep"), "old"); val other = Files.createDirectory(user.resolve("denied"))
        val c = open(); val id = c.openTab(loc(user)).ok()
        c.select(id, ListingRow.Item(c.tab(id).listing.entries.first { it.rawName == "keep" }), true).ok()
        val before = c.tab(id).state
        disk.denied += loc(other)
        val denied = c.navigate(id, loc(other)).ok().await()
        assertEquals(ListingStatus.DENIED, denied.listing.status); assertFalse(denied.navigationCommitted)
        assertEquals(before.navigation.current, c.tab(id).state.navigation.current)
        assertEquals(before.navigation.history, c.tab(id).state.navigation.history)
        assertEquals(before.selection, c.tab(id).state.selection)
        disk.denied.clear(); val entered = CompletableDeferred<Unit>()
        disk.beforeList = { if (it == loc(other)) { entered.complete(Unit); awaitCancellation() } }
        val attempt = c.navigate(id, loc(other)).ok(); entered.await(); c.cancelScan(id).ok()
        assertEquals(ListingStatus.CANCELLED, attempt.await().listing.status)
        assertNull(c.tab(id).state.navigation.pending); assertEquals(before.selection, c.tab(id).state.selection)
        assertEquals(0, disk.activeListings)
    } }

    @Test fun partialListingEvenWithSuccessOutcomeNeverBecomesCompleteOrCommitsNavigation() = runBlocking { fixture {
        val target = Files.createDirectory(user.resolve("partial")); repeat(4) { Files.writeString(target.resolve("$it"), "x") }
        val c = open(); val id = c.openTab(loc(user)).ok()
        disk.partialAfter = 2; disk.incompleteSuccess = true
        val result = c.navigate(id, loc(target)).ok().await()
        assertEquals(ListingStatus.PARTIAL, result.listing.status); assertEquals(2, result.listing.entries.size)
        assertFalse(result.navigationCommitted); assertEquals(loc(user), c.tab(id).state.navigation.current)
        assertEquals(ListingStatus.PARTIAL, c.tab(id).navigationAttempt!!.status)
        disk.partialAfter = null; disk.incompleteSuccess = false
        assertEquals(ListingStatus.COMPLETE, c.navigate(id, loc(target)).ok().await().listing.status)
    } }

    @Test fun refreshFailureNeverLooksLikeAnEmptySuccess() = runBlocking { fixture {
        val c = open(); val id = c.openTab(loc(user)).ok()
        disk.denied += loc(user)
        val result = c.scan(id)
        assertEquals(ListingStatus.DENIED, result.listing.status)
        assertEquals(FailureCode.DENIED, result.listing.failures.single().code)
        assertEquals(loc(user), c.tab(id).state.navigation.current)
        disk.denied.clear(); assertEquals(ListingStatus.COMPLETE, c.scan(id).listing.status)
    } }

    @Test fun tenThousandRealEntriesOrderedBatchesAndBackpressure() = runBlocking { fixture {
        repeat(10_000) { Files.createFile(user.resolve("entry-$it")) }
        val c = open(); val id = c.openTab(loc(user)).ok(); disk.listedEntries = 0; disk.listingOrder.clear()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val received = ArrayList<Location>(); var batches = 0
        val task = c.refresh(id) { event -> if (event is ListingEvent.Entries) {
            received += event.entries.map { it.location }; batches++
            if (batches == 1) { entered.complete(Unit); release.await() }
        } }.ok()
        entered.await(); assertEquals(64, disk.listedEntries)
        assertEquals(ListingStatus.STREAMING, c.tab(id).listing.status)
        release.complete(Unit); val result = task.await()
        assertEquals(ListingStatus.COMPLETE, result.listing.status)
        assertEquals(10_000, received.size); assertEquals(disk.listingOrder, received)
        assertEquals(10_000, received.distinct().size); assertTrue(batches > 150)
    } }

    @Test fun entryBudgetIsPartialAndRetainsObservedEntries() = runBlocking { fixture(WorkspaceLimits(maxEntries = 130)) {
        val c = open(); val id = c.openTab(loc(user)).ok()
        repeat(200) { Files.createFile(user.resolve("$it")) }
        val result = c.scan(id)
        assertEquals(ListingStatus.PARTIAL, result.listing.status); assertEquals(130, result.listing.entries.size)
        assertTrue(result.listing.failures.any { it.message.contains("budget") })
    } }

    @Test fun rapidSupersessionClosesOldListingAndCannotCommitItsStaleResult() = runBlocking { fixture {
        val a = Files.createDirectory(user.resolve("a")); val b = Files.createDirectory(user.resolve("b"))
        val c = open(); val id = c.openTab(loc(user)).ok()
        val entered = CompletableDeferred<Unit>(); val stopped = CompletableDeferred<Unit>()
        disk.beforeList = { if (it == loc(a)) { entered.complete(Unit); try { awaitCancellation() } finally { stopped.complete(Unit) } } }
        val old = c.navigate(id, loc(a)).ok(); entered.await()
        val latest = c.navigate(id, loc(b)).ok(); assertTrue(latest.await().navigationCommitted); stopped.await()
        assertEquals(ListingStatus.CANCELLED, old.await().listing.status)
        assertEquals(loc(b), c.tab(id).state.navigation.current)
        assertEquals(listOf(loc(user), loc(b)), c.tab(id).state.navigation.history)
        assertEquals(0, disk.activeListings)
    } }

    @Test fun cancelledAwaitAndCollectorDoNotOwnApplicationScan() = runBlocking { fixture {
        val c = open(); val id = c.openTab(loc(user)).ok()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        disk.beforeList = { entered.complete(Unit); release.await() }
        val task = c.refresh(id).ok(); entered.await()
        val observer = launch { c.state.first { it.tabs.single().listing.status == ListingStatus.COMPLETE } }
        val waiter = launch { task.await() }; waiter.cancelAndJoin(); observer.cancelAndJoin()
        assertEquals(1, disk.activeListings); release.complete(Unit)
        assertEquals(ListingStatus.COMPLETE, task.await().listing.status)
    } }

    @Test fun immediateCancelAndCloseTabReleaseOwnedScopes() = runBlocking { fixture {
        val c = open(); val id = c.openTab(loc(user)).ok()
        disk.beforeList = { awaitCancellation() }
        val task = c.refresh(id).ok(); c.cancelScan(id).ok()
        assertEquals(ListingStatus.CANCELLED, task.await().listing.status)
        val task2 = c.refresh(id).ok(); c.closeTab(id).ok()
        assertEquals(ListingStatus.CANCELLED, task2.await().listing.status)
        assertTrue(c.state.value.tabs.isEmpty()); assertNull(c.state.value.active)
    } }

    @Test fun parentBoundaryIsNeverSelectableOrSubmittedAndExactParentIsUsed() = runBlocking { fixture {
        val c = open(); val id = c.openTab(loc(user)).ok()
        val parent = c.tab(id).rows(c.state.value.defaults).first()
        assertEquals(FailureCode.INVALID_INPUT, c.select(id, parent, true).failure().code)
        disk.parentOverride = ParentNavigation.Boundary(BoundaryKind.PROVIDER_GRANT, "Grant edge")
        assertEquals(FailureCode.UNSUPPORTED, c.navigateParent(id).failure().code)
        assertEquals(loc(user), c.tab(id).state.navigation.current)
        disk.parentOverride = ParentNavigation.Available(loc(root))
        c.navigateParent(id).ok().await(); assertEquals(loc(root), c.tab(id).state.navigation.current)
    } }

    @Test fun unconfirmedTargetAndSymlinkDirectoryNeverBecomeAuthoritative() = runBlocking { fixture {
        Files.createSymbolicLink(user.resolve("link"), user)
        val c = open(); val id = c.openTab(loc(user)).ok()
        val link = loc(user.resolve("link")); val failed = c.navigate(id, link).ok().await()
        assertEquals(ListingStatus.FAILED, failed.listing.status); assertFalse(failed.navigationCommitted)
        assertEquals(loc(user), c.tab(id).state.navigation.current)
        assertEquals(EntryType.SYMBOLIC_LINK, c.tab(id).listing.entries.single().metadata.type.valueOrNull())
    } }

    @Test fun selectionCannotAutomaticallyAuthorizeSameNameReplacement() = runBlocking { fixture {
        val p = Files.writeString(user.resolve("victim"), "original")
        val c = open(); val id = c.openTab(loc(user)).ok(); val row = ListingRow.Item(c.tab(id).listing.entries.single())
        c.select(id, row, true).ok(); val preview = c.prepareDelete(id).ok()
        Files.move(p, user.resolve("old-victim")); Files.writeString(p, "replaced")
        assertEquals(FailureCode.CHANGED, c.confirmPermanentDelete(preview).failure().code)
        assertEquals(SelectionValidity.STALE, c.tab(id).selected.single().validity)
        assertFalse(c.tab(id).isSelected(disk.entry(loc(p))))
        assertEquals(0, disk.deleted); assertEquals("replaced", Files.readString(p))
        assertEquals(FailureCode.CHANGED, c.confirmPermanentDelete(preview).failure().code)
    } }

    @Test fun restorationAndRefreshKeepOriginalSelectionEvidenceWithoutRetargeting() = runBlocking { fixture {
        val p = Files.writeString(user.resolve("same"), "first")
        var c = open(); val id = c.openTab(loc(user)).ok()
        c.select(id, ListingRow.Item(c.tab(id).listing.entries.single()), true).ok()
        val expected = c.tab(id).selected.single().source.expected
        Files.writeString(p, "edited")
        c = reopen(); c.scan(id)
        assertEquals(expected, c.tab(id).selected.single().source.expected)
        assertEquals(SelectionValidity.STALE, c.tab(id).selected.single().validity)
        assertEquals(FailureCode.CHANGED, c.prepareDelete(id).failure().code)
        val actual = c.tab(id).listing.entries.single(); c.select(id, ListingRow.Item(actual), true).ok()
        assertEquals(actual.evidence, c.prepareDelete(id).ok().sources.single().expected)
    } }

    @Test fun weakEvidenceNeverProducesDestructiveConsent() = runBlocking { fixture {
        Files.writeString(user.resolve("file"), "bytes"); disk.weak = true
        val c = open(); val id = c.openTab(loc(user)).ok()
        c.select(id, ListingRow.Item(c.tab(id).listing.entries.single()), true).ok()
        assertEquals(FailureCode.UNSUPPORTED, c.prepareDelete(id).failure().code)
        assertEquals(0, disk.deleted)
    } }

    @Test fun staleRowAndExpiredConsentCannotBeUsedAfterSelectionOrNavigationChange() = runBlocking { fixture {
        Files.writeString(user.resolve("a"), "a"); val other = Files.createDirectory(user.resolve("other"))
        val c = open(); val id = c.openTab(loc(user)).ok()
        val row = ListingRow.Item(c.tab(id).listing.entries.first { it.rawName == "a" })
        c.select(id, row, true).ok(); val preview = c.prepareDelete(id).ok(); c.clearSelection(id).ok()
        assertEquals(FailureCode.CHANGED, c.confirmPermanentDelete(preview).failure().code)
        c.navigate(id, loc(other)).ok().await()
        assertEquals(FailureCode.CHANGED, c.select(id, row, true).failure().code)
        assertTrue(c.tab(id).selected.isEmpty())
    } }

    @Test fun privateStoreDuplicateOwnerCorruptionAndPendingFileAreNotEmptyFallbacks() = runBlocking { fixture {
        var c = open(); val id = c.openTab(loc(user)).ok()
        assertTrue(runCatching { FileWorkspaceStore(storePath) }.isFailure)
        c.shutdown()
        Files.write(storePath.resolve("pending-unfinished"), byteArrayOf(1, 2, 3))
        c = open(); assertEquals(id, c.state.value.tabs.single().state.id); c.shutdown()
        val bytes = Files.readAllBytes(storePath.resolve("workspace.bin")); bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        Files.write(storePath.resolve("workspace.bin"), bytes)
        assertEquals(FailureCode.IO, WorkspaceController.open(files, FileWorkspaceStore(storePath)).failure().code)
        // Failed open released its lock, without deleting or replacing the corrupt record.
        FileWorkspaceStore(storePath).close(); assertArrayEquals(bytes, Files.readAllBytes(storePath.resolve("workspace.bin")))
    } }

    @Test fun persistenceFailurePoisonsOwnerAndCannotPublishSettingsOrSubmitJobs() = runBlocking { fixture {
        val backing = FileWorkspaceStore(storePath); var failCommit = false
        val store = object : WorkspaceStore by backing { override fun commit(record: WorkspaceRecord) { if (failCommit) error("injected") else backing.commit(record) } }
        val c = open(store); val id = c.openTab(loc(user)).ok(); val before = c.state.value.defaults
        failCommit = true
        assertEquals(FailureCode.IO, c.setDefaults(before.copy(showHidden = false)).failure().code)
        assertEquals(before, c.state.value.defaults); assertNotNull(c.state.value.unavailable)
        assertEquals(FailureCode.IO, c.submit(OperationRequest.Create(loc(user), "must-not-exist", CreationKind.EMPTY_FILE)).failure().code)
        assertFalse(Files.exists(user.resolve("must-not-exist")))
        val reopened = reopen(); assertEquals(before, reopened.state.value.defaults); assertEquals(id, reopened.state.value.active)
    } }

    @Test fun postRenamePersistenceFailureReportsUncertaintyAndReopenUsesActualDurableRecord() = runBlocking { fixture {
        val backing = FileWorkspaceStore(storePath); var after = false
        val store = object : WorkspaceStore by backing { override fun commit(record: WorkspaceRecord) { backing.commit(record); if (after) error("post-sync failure") } }
        val c = open(store); c.openTab(loc(user)).ok(); after = true
        assertEquals(FailureCode.IO, c.putBookmark(Bookmark("committed", "private", loc(user))).failure().code)
        assertTrue(c.state.value.bookmarks.isEmpty()); assertNotNull(c.state.value.unavailable)
        val reopened = reopen(); assertEquals("committed", reopened.state.value.bookmarks.single().id)
    } }

    @Test fun reconstructionCannotReplayPendingNavigationOrOneUseConsent() = runBlocking { fixture {
        Files.writeString(user.resolve("a"), "x"); val target = Files.createDirectory(user.resolve("target"))
        var c = open(); val id = c.openTab(loc(user)).ok()
        c.select(id, ListingRow.Item(c.tab(id).listing.entries.first { it.rawName == "a" }), true).ok()
        val preview = c.prepareDelete(id).ok(); val entered = CompletableDeferred<Unit>()
        disk.beforeList = { if (it == loc(target)) { entered.complete(Unit); awaitCancellation() } }
        val task = c.navigate(id, loc(target)).ok(); entered.await(); c.shutdown()
        assertEquals(ListingStatus.CANCELLED, task.await().listing.status)
        val count = disk.closedListings; c = open(); assertEquals(count, disk.closedListings)
        assertEquals(loc(user), c.tab(id).state.navigation.current); assertNull(c.tab(id).state.navigation.pending)
        assertEquals(FailureCode.CHANGED, c.confirmPermanentDelete(preview).failure().code)
        assertEquals(0, disk.deleted)
    } }

    @Test fun realDurableJobsChecksumObserveAndConfirmedDeleteAreDelegatedNotFaked() = runBlocking { fixture {
        val p = Files.writeString(user.resolve("file"), "actual external bytes")
        val engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")), JobPolicy(MutationGuarantee.CHECKED))
        try {
            files = BackendFileWorkspace(registry, engine)
            var c = open(); val id = c.openTab(loc(user)).ok(); c.select(id, ListingRow.Item(c.tab(id).listing.entries.single()), true).ok()
            val sources = c.revalidateSelection(id).ok()
            val job = c.submit(OperationRequest.Checksum(sources, ChecksumAlgorithm.SHA256)).ok()
            var checksum: JobSnapshot? = null
            val observe = launch { c.observeJob(job) { checksum = it; if (it.state == JobState.COMPLETED) throw CancellationException("observed completion") } }
            observe.join(); assertEquals(JobState.COMPLETED, checksum!!.state)
            val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)).joinToString("") { "%02x".format(it) }
            assertEquals(digest, checksum.items.single().checksum!!.hex)
            assertTrue(c.jobs().ok().any { it.id == job })
            val deletion = c.confirmPermanentDelete(c.prepareDelete(id).ok()).ok()
            withTimeout(5000) { while (engine.jobs().ok().first { it.id == deletion }.state !in setOf(JobState.COMPLETED, JobState.FAILED)) delay(5) }
            assertEquals(JobState.COMPLETED, engine.jobs().ok().first { it.id == deletion }.state)
            assertFalse(Files.exists(p)); assertEquals(1, disk.deleted)
            c = reopen(); assertEquals(2, c.jobs().ok().size); assertEquals(1, disk.deleted)
            c.shutdown(); assertEquals(2, engine.jobs().ok().size) // no ownership steal/engine shutdown
        } finally { engine.shutdown() }
    } }

    @Test fun strictDefaultEngineAndUnavailablePortReturnActualUnsupportedResults() = runBlocking { fixture {
        val p = Files.writeString(user.resolve("file"), "retained")
        val c = open(); val id = c.openTab(loc(user)).ok(); c.select(id, ListingRow.Item(c.tab(id).listing.entries.single()), true).ok()
        assertEquals(FailureCode.UNSUPPORTED, c.confirmPermanentDelete(c.prepareDelete(id).ok()).failure().code)
        assertEquals(FailureCode.UNSUPPORTED, c.jobs().failure().code)
        assertEquals(FailureCode.UNSUPPORTED, c.controlJob(JobId("missing"), JobControl.Pause).failure().code)
        c.shutdown()
        val engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")))
        try {
            files = BackendFileWorkspace(registry, engine); val real = open()
            val restored = real.state.value.tabs.single().state.id
            val job = real.confirmPermanentDelete(real.prepareDelete(restored).ok()).ok()
            withTimeout(5000) { while (engine.jobs().ok().first { it.id == job }.state in setOf(JobState.QUEUED, JobState.RUNNING)) delay(5) }
            assertTrue(engine.jobs().ok().first { it.id == job }.state != JobState.COMPLETED)
            assertTrue(Files.exists(p)); assertEquals(0, disk.deleted)
        } finally { controller?.shutdown(); engine.shutdown() }
    } }

    @Test fun exactOpaqueLocationsAndEvidenceProvenanceRoundtripWithoutNormalization() = runBlocking { fixture {
        val base = Location.Remote(RemoteEndpoint(EndpointId("one"), RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443), AbsolutePath("/a%2Fb//../c"))
        val doc = Location.Document("content://provider/document/opaque%2Fa", "content://provider/tree/grant%2Fz")
        val archive = Location.Archive(Location.Archive(base, "../x"), "a//b")
        val evidence = ObjectEvidence("identity", "revision", Metadata.Synthetic(0L, "provider placeholder"), Metadata.Unknown(UnknownReason.ACCESS_DENIED))
        val record = WorkspaceRecord(listOf(SavedTab(TabId("exact"), doc, listOf(base, archive, doc), listOf(SourceObject(doc, evidence)), ViewOverrides())),
            TabId("exact"), listOf(TabId("exact")), listOf(Bookmark("archive", "not a handle", archive)))
        FileWorkspaceStore(storePath).use { it.commit(record) }
        val c = open(); assertEquals(record, c.state.value.record())
        assertTrue(c.tab(TabId("exact")).state.terminal is TerminalAvailability.Unavailable)
        assertEquals(0, disk.closedListings)
    } }

    @Test fun malformedButChecksummedRecordsAreRejectedNotReinterpreted() = runBlocking { fixture {
        val record = WorkspaceRecord()
        val good = WorkspaceCodec.encode(record); val payload = good.copyOfRange(32, good.size)
        payload[3] = 99 // unsupported schema, valid digest
        val corrupt = MessageDigest.getInstance("SHA-256").digest(payload) + payload
        Files.createDirectory(storePath); Files.write(storePath.resolve("workspace.bin"), corrupt)
        assertEquals(FailureCode.IO, WorkspaceController.open(files, FileWorkspaceStore(storePath)).failure().code)
    } }

    @Test fun visibleTabAndHistoryBoundsRejectRatherThanSilentlyTruncate() = runBlocking { fixture(WorkspaceLimits(maxTabs = 2, maxHistory = 2)) {
        val other = Files.createDirectory(user.resolve("other"))
        val c = open(); val a = c.openTab(loc(user)).ok(); val b = c.openTab(loc(other)).ok()
        assertEquals(FailureCode.INVALID_INPUT, c.show(a, listOf(a, a)).failure().code)
        assertEquals(FailureCode.INVALID_INPUT, c.openTab(loc(user)).failure().code)
        c.navigate(a, loc(other)).ok().await()
        assertEquals(FailureCode.INVALID_INPUT, c.navigate(a, loc(user)).failure().code)
        assertEquals(2, c.tab(a).state.navigation.history.size); assertEquals(loc(other), c.tab(b).state.navigation.current)
        c.closeTab(a).ok(); assertEquals(b, c.state.value.active)
    } }
    @Test fun actualJobPauseResumeAndCancelAffectDurableEngineNotWorkspaceLifetime() = runBlocking { fixture {
        Files.write(user.resolve("bytes"), ByteArray(256 * 1024) { (it % 251).toByte() })
        val engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")))
        try {
            files = BackendFileWorkspace(registry, engine)
            val c = open(); val id = c.openTab(loc(user)).ok()
            c.select(id, ListingRow.Item(c.tab(id).listing.entries.single()), true).ok()
            val source = c.revalidateSelection(id).ok()
            var entered = CompletableDeferred<Unit>(); var release = CompletableDeferred<Unit>()
            disk.beforeRead = { if (!entered.isCompleted) { entered.complete(Unit); release.await() } }
            val job = c.submit(OperationRequest.Checksum(source, ChecksumAlgorithm.SHA256)).ok(); entered.await()
            val pause = async { c.controlJob(job, JobControl.Pause).ok() }
            withTimeout(5000) { while (engine.jobs().ok().single().state != JobState.PAUSED) delay(1) }
            release.complete(Unit); pause.await()
            assertEquals(JobState.PAUSED, c.jobs().ok().single().state)
            c.controlJob(job, JobControl.Resume).ok()
            withTimeout(5000) { while (c.jobs().ok().single().state != JobState.COMPLETED) delay(1) }
            entered = CompletableDeferred(); release = CompletableDeferred()
            val cancelled = c.submit(OperationRequest.Checksum(source, ChecksumAlgorithm.SHA256)).ok(); entered.await()
            val cancel = async { c.controlJob(cancelled, JobControl.Cancel).ok() }
            withTimeout(5000) { while (engine.jobs().ok().first { it.id == cancelled }.state != JobState.CANCELLING) delay(1) }
            release.complete(Unit); cancel.await()
            assertEquals(JobState.CANCELLED, c.jobs().ok().first { it.id == cancelled }.state)
            c.shutdown(); assertEquals(2, engine.jobs().ok().size)
            assertTrue(Files.exists(user.resolve("bytes")))
        } finally { controller?.shutdown(); engine.shutdown() }
    } }

    @Test fun navigationPersistenceFailureDoesNotPublishAConfirmedLocation() = runBlocking { fixture {
        val target = Files.createDirectory(user.resolve("target"))
        val backing = FileWorkspaceStore(storePath); var failing = false
        val store = object : WorkspaceStore by backing { override fun commit(record: WorkspaceRecord) { if (failing) error("fail") else backing.commit(record) } }
        val c = open(store); val id = c.openTab(loc(user)).ok(); failing = true
        val result = c.navigate(id, loc(target)).ok().await()
        assertEquals(ListingStatus.COMPLETE, result.listing.status) // enumeration succeeded, state commit did not
        assertFalse(result.navigationCommitted); assertEquals(FailureCode.IO, result.failure!!.code)
        assertEquals(loc(user), c.tab(id).state.navigation.current)
        assertNotNull(c.state.value.unavailable)
        val reopened = reopen(); assertEquals(loc(user), reopened.tab(id).state.navigation.current)
    } }

    @Test fun concurrentSubmitWaitingOnFailedPersistenceCannotPassOwnerGate() = runBlocking { fixture {
        val p = Files.writeString(user.resolve("source"), "real bytes")
        val engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")))
        val backing = FileWorkspaceStore(storePath)
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        var failing = false
        val store = object : WorkspaceStore by backing { override fun commit(record: WorkspaceRecord) {
            if (failing) { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); error("fail") }
            backing.commit(record)
        } }
        try {
            files = BackendFileWorkspace(registry, engine); val c = open(store); c.openTab(loc(user)).ok()
            val source = SourceObject(loc(p), disk.entry(loc(p)).evidence)
            failing = true
            val settings = async { c.setDefaults(ViewSettings(showHidden = false)) }
            withContext(Dispatchers.IO) { check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            val pending = async { c.submit(OperationRequest.Checksum(listOf(source), ChecksumAlgorithm.SHA256)) }
            yield(); release.countDown()
            assertEquals(FailureCode.IO, settings.await().failure().code)
            assertEquals(FailureCode.IO, pending.await().failure().code)
            assertTrue(engine.jobs().ok().isEmpty())
        } finally { release.countDown(); controller?.shutdown(); engine.shutdown() }
    } }

    @Test fun changedDirectoryAfterEnumerationIsExplicitPartialAndDoesNotNavigate() = runBlocking { fixture {
        val target = Files.createDirectory(user.resolve("target")); Files.writeString(target.resolve("a"), "a")
        val c = open(); val id = c.openTab(loc(user)).ok()
        disk.afterList = { if (it == loc(target)) Files.writeString(target.resolve("late"), "late") }
        val result = c.navigate(id, loc(target)).ok().await()
        assertEquals(ListingStatus.PARTIAL, result.listing.status); assertFalse(result.navigationCommitted)
        assertEquals(FailureCode.CHANGED, result.listing.failures.single().code)
        assertEquals(loc(user), c.tab(id).state.navigation.current)
    } }

    @Test fun unusualRawNamesAreNeverParsedAsNavigationAndParentRemainsFirst() = runBlocking { fixture {
        val names = listOf(".hidden", "white space", "line\nbreak", "β🚀", "x".repeat(240))
        names.forEach { Files.writeString(user.resolve(it), "bytes") }
        val c = open(); val id = c.openTab(loc(user)).ok()
        assertEquals(names.toSet(), c.tab(id).listing.entries.map { it.rawName }.toSet())
        assertTrue(c.tab(id).rows(c.state.value.defaults).first() is ListingRow.Parent)
        val raw = c.tab(id).listing.entries.first { it.rawName == "line\nbreak" }
        c.select(id, ListingRow.Item(raw), true).ok()
        assertTrue(c.tab(id).isSelected(raw))
        assertEquals(loc(user.resolve("line\nbreak")), c.prepareDelete(id).ok().sources.single().location)
    } }

    @Test fun cancelledBeforeDispatchAlwaysCompletesItsHandleAndReleasesResources() = runBlocking { fixture {
        val c = open(); val id = c.openTab(loc(user)).ok()
        repeat(64) {
            val run = c.refresh(id).ok(); c.cancelScan(id).ok()
            assertTrue(run.await().listing.status in setOf(ListingStatus.COMPLETE, ListingStatus.CANCELLED))
        }
        assertEquals(0, disk.activeListings)
    } }

    @Test fun initialTabScanSurvivesAwaiterCancellationAndCountsTowardOwnerLimit() = runBlocking { fixture(WorkspaceLimits(maxTabs = 1)) {
        val c = open(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        disk.beforeList = { entered.complete(Unit); release.await() }
        val waiting = launch { c.openTab(loc(user)) }; entered.await()
        assertEquals(FailureCode.INVALID_INPUT, c.openTab(loc(user)).failure().code)
        waiting.cancelAndJoin(); assertEquals(1, disk.activeListings)
        release.complete(Unit); c.state.first { it.tabs.size == 1 }
        assertEquals(loc(user), c.state.value.tabs.single().state.navigation.current)
        assertEquals(0, disk.activeListings)
    } }

    @Test fun partialNewTabReportsObservedFactsWithoutCreatingConfirmedState() = runBlocking { fixture {
        Files.createFile(user.resolve("a")); Files.createFile(user.resolve("b")); disk.partialAfter = 1
        val c = open(); val progress = ArrayList<DirectoryListing>()
        assertEquals(FailureCode.DENIED, c.openTab(loc(user)) { progress += it }.failure().code)
        assertEquals(ListingStatus.LOADING, progress.first().status)
        assertEquals(ListingStatus.PARTIAL, progress.last().status)
        assertEquals(1, progress.last().entries.size); assertTrue(c.state.value.tabs.isEmpty())
        val reopened = reopen(); assertTrue(reopened.state.value.tabs.isEmpty())
    } }

    @Test fun staleParentLookupCannotCancelNewerPendingNavigation() = runBlocking { fixture {
        val target = Files.createDirectory(user.resolve("target")); val c = open(); val id = c.openTab(loc(user)).ok()
        val parentEntered = CompletableDeferred<Unit>(); val parentRelease = CompletableDeferred<Unit>()
        disk.beforeParent = { if (it == loc(user)) { parentEntered.complete(Unit); parentRelease.await() } }
        val oldParent = async { c.navigateParent(id) }; parentEntered.await()
        val scanEntered = CompletableDeferred<Unit>(); val scanRelease = CompletableDeferred<Unit>()
        disk.beforeList = { if (it == loc(target)) { scanEntered.complete(Unit); scanRelease.await() } }
        val newer = c.navigate(id, loc(target)).ok(); scanEntered.await()
        parentRelease.complete(Unit)
        assertEquals(FailureCode.CHANGED, oldParent.await().failure().code)
        assertEquals(loc(target), c.tab(id).state.navigation.pending!!.target)
        scanRelease.complete(Unit); assertTrue(newer.await().navigationCommitted)
    } }

    @Test fun transferUsesConfirmedDestinationWhileItsOtherNavigationIsPending() = runBlocking { fixture {
        val sourceDir = Files.createDirectory(user.resolve("source")); Files.writeString(sourceDir.resolve("file"), "real source")
        val destination = Files.createDirectory(user.resolve("destination")); val prospective = Files.createDirectory(user.resolve("prospective"))
        val engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")))
        try {
            files = BackendFileWorkspace(registry, engine); val c = open()
            val from = c.openTab(loc(sourceDir)).ok(); val to = c.openTab(loc(destination)).ok()
            c.select(from, ListingRow.Item(c.tab(from).listing.entries.single()), true).ok()
            val entered = CompletableDeferred<Unit>(); disk.beforeList = { if (it == loc(prospective)) { entered.complete(Unit); awaitCancellation() } }
            val scan = c.navigate(to, loc(prospective)).ok(); entered.await()
            val job = c.transferSelection(from, to, move = true).ok()
            val request = c.jobs().ok().first { it.id == job }.request as OperationRequest.Move
            assertEquals(loc(destination), request.destinationDirectory)
            assertEquals(loc(sourceDir.resolve("file")), request.sources.single().location)
            // Actual engine, unsupported host staging is not presented as a successful transfer.
            withTimeout(5000) { while (engine.jobs().ok().single().state in setOf(JobState.QUEUED, JobState.RUNNING)) delay(1) }
            assertTrue(engine.jobs().ok().single().state != JobState.COMPLETED)
            assertTrue(Files.exists(sourceDir.resolve("file")))
            c.cancelScan(to).ok(); scan.await()
        } finally { controller?.shutdown(); engine.shutdown() }
    } }

    @Test fun blockedProviderInspectionDoesNotHoldControllerMutexOrHideScanHandle() = runBlocking { fixture {
        val c = open(); val id = c.openTab(loc(user)).ok()
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        disk.beforeInspect = { entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
        try {
            val run = c.refresh(id).ok()
            withContext(Dispatchers.IO) { check(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
            withTimeout(1000) { c.cancelScan(id).ok() } // cannot wait for the blocked provider
            release.countDown()
            assertEquals(ListingStatus.CANCELLED, run.await().listing.status)
            assertEquals(loc(user), c.tab(id).state.navigation.current)
        } finally { release.countDown() }
    } }

    @Test fun refreshingConfirmedDirectoryMarksSupersededDestinationCancelled() = runBlocking { fixture {
        val target = Files.createDirectory(user.resolve("target")); val c = open(); val id = c.openTab(loc(user)).ok()
        val entered = CompletableDeferred<Unit>(); disk.beforeList = { if (it == loc(target)) { entered.complete(Unit); awaitCancellation() } }
        val navigation = c.navigate(id, loc(target)).ok(); entered.await()
        assertEquals(ListingStatus.COMPLETE, c.refresh(id).ok().await().listing.status)
        assertEquals(ListingStatus.CANCELLED, navigation.await().listing.status)
        assertNull(c.tab(id).state.navigation.pending)
        assertEquals(ListingStatus.CANCELLED, c.tab(id).navigationAttempt!!.status)
        assertEquals(loc(user), c.tab(id).state.navigation.current)
        val again = c.navigate(id, loc(target)).ok(); c.shutdown()
        again.await()
        assertEquals(ListingStatus.CANCELLED, c.tab(id).navigationAttempt!!.status)
        assertNull(c.tab(id).state.navigation.pending)
    } }

    @Test fun chosenDestinationReplacementIsNotSilentlyAuthorizedByTransferOrRefresh() = runBlocking { fixture {
        val from = Files.createDirectory(user.resolve("from")); Files.writeString(from.resolve("file"), "retained")
        val to = Files.createDirectory(user.resolve("to")); val engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")))
        try {
            files = BackendFileWorkspace(registry, engine); val c = open(); val a = c.openTab(loc(from)).ok(); val b = c.openTab(loc(to)).ok()
            c.select(a, ListingRow.Item(c.tab(a).listing.entries.single()), true).ok(); val identity = c.tab(b).listing.directoryIdentity
            Files.move(to, user.resolve("old-to")); Files.createDirectory(to)
            assertEquals(FailureCode.CHANGED, c.transferSelection(a, b, false).failure().code)
            val scan = c.refresh(b).ok().await()
            assertEquals(FailureCode.CHANGED, scan.listing.failures.single().code)
            assertEquals(identity, c.tab(b).listing.directoryIdentity)
            assertTrue(engine.jobs().ok().isEmpty()); assertEquals("retained", Files.readString(from.resolve("file")))
        } finally { controller?.shutdown(); engine.shutdown() }
    } }
    @Test fun restoredDestinationNeedsExplicitRefreshBeforeTransferCanReachQueue() = runBlocking { fixture {
        val from = Files.createDirectory(user.resolve("from")); Files.writeString(from.resolve("file"), "bytes")
        val to = Files.createDirectory(user.resolve("to")); val engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")))
        try {
            files = BackendFileWorkspace(registry, engine); var c = open(); val a = c.openTab(loc(from)).ok(); val b = c.openTab(loc(to)).ok()
            c.select(a, ListingRow.Item(c.tab(a).listing.entries.single()), true).ok(); c = reopen()
            assertEquals(FailureCode.UNSUPPORTED, c.transferSelection(a, b, false).failure().code)
            assertTrue(engine.jobs().ok().isEmpty()); c.refresh(b).ok().await()
            val id = c.transferSelection(a, b, false).ok()
            val request = engine.jobs().ok().first { it.id == id }.request as OperationRequest.Copy
            assertEquals(c.tab(b).listing.directoryIdentity, request.expectedDestinationDirectory!!.anchor)
            // Host fixture has no implemented bound output primitive; acceptance is not successful IO.
        } finally { controller?.shutdown(); engine.shutdown() }
    } }
    @Test fun explicitRecursivePreviewIsOwnedAndConfirmationDelegatesExactMembership() = runBlocking { fixture {
        val tree = Files.createDirectory(user.resolve("tree")); Files.writeString(tree.resolve("file"), "delete only confirmed tree")
        val outside = Files.writeString(user.resolve("outside"), "retain"); Files.createSymbolicLink(tree.resolve("link"), java.nio.file.Paths.get("../outside"))
        val engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("jobs")), JobPolicy(MutationGuarantee.CHECKED))
        try {
            files = BackendFileWorkspace(registry, engine); val c = open(); val id = c.openTab(loc(user)).ok()
            c.select(id, ListingRow.Item(c.tab(id).listing.entries.first { it.rawName == "tree" }), true).ok()
            val preview = c.prepareDelete(id, recursive = true).ok(); assertEquals(3, preview.recursiveScope!!.size)
            assertTrue(engine.jobs().ok().isEmpty()); assertTrue(Files.exists(tree))
            (preview.recursiveScope as MutableList).clear()
            assertEquals(FailureCode.CHANGED, c.confirmPermanentDelete(preview).failure().code)
            val confirmed = c.prepareDelete(id, recursive = true).ok(); val job = c.confirmPermanentDelete(confirmed).ok()
            withTimeout(5000) { while (engine.jobs().ok().single().state in setOf(JobState.QUEUED, JobState.RUNNING)) delay(1) }
            assertEquals(JobState.COMPLETED, engine.jobs().ok().first { it.id == job }.state)
            assertFalse(Files.exists(tree)); assertEquals("retain", Files.readString(outside))
        } finally { controller?.shutdown(); engine.shutdown() }
    } }

    @Test fun missingChosenDirectoryRefreshCannotForgetIdentityAndAdoptLaterReplacement() = runBlocking { fixture {
        val target = Files.createDirectory(user.resolve("target")); val c = open(); val id = c.openTab(loc(target)).ok()
        val identity = c.tab(id).listing.directoryIdentity
        Files.move(target, user.resolve("old-target"))
        assertEquals(FailureCode.NOT_FOUND, c.refresh(id).ok().await().listing.failures.single().code)
        assertEquals(identity, c.tab(id).listing.directoryIdentity)
        Files.createDirectory(target)
        assertEquals(FailureCode.CHANGED, c.refresh(id).ok().await().listing.failures.single().code)
        assertEquals(identity, c.tab(id).listing.directoryIdentity)
    } }

}
