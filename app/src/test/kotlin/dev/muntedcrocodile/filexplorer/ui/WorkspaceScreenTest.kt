package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.connections.CredentialKeys
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.workspace.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Unexpected ${failure.code}") }
class WorkspaceScreenTest {
    private class Fixture {
        val root = Files.createTempDirectory("native-workspace-")
        val private = root.resolve("private")
        val user = Files.createDirectory(root.resolve("user"))
        val destination = Files.createDirectory(user.resolve("destination"))
        val other = Files.createDirectory(user.resolve("other"))
        val disk = DiskBackend()
        val keys = object : CredentialKeys {
            override fun create(id: String): SecretKey = error("No implicit credential key")
            override fun existing(id: String): SecretKey = error("No implicit credential read")
        }
        fun owner() = ApplicationRuntimeOwner(RuntimeAssembly({ private }, { listOf(disk) }, { FileJobJournal(it.resolve("host")) }, keys))
        var owner = owner(); var model = WorkspaceScreenModel(owner)
        fun location(path: Path) = disk.location(path)
        suspend fun start(checked: Boolean = false) { model.start().join(); if (checked) model.choosePolicy(MutationGuarantee.CHECKED).join(); await { it.workspace != null } }
        suspend fun await(test: (ScreenSnapshot) -> Boolean): ScreenSnapshot = withTimeout(15_000) { while (!test(model.state.value)) delay(2); model.state.value }
        suspend fun open(path: Path): WorkspaceTab { model.dispatch(ScreenAction.Open(location(path))).join(); return await { s -> s.workspace?.tabs?.any { it.state.navigation.current == location(path) } == true }.workspace!!.tabs.last { it.state.navigation.current == location(path) } }
        suspend fun select(tab: WorkspaceTab, path: Path): SourceObject {
            val entry = tab.listing.entries.single { it.location == location(path) }
            model.dispatch(ScreenAction.Select(tab.state.id, ListingRow.Item(entry), true)).join()
            return SourceObject(entry.location, entry.evidence)
        }
        suspend fun done(): JobSnapshot = withTimeout(10_000) {
            while (true) {
                model.refreshJobs()
                val job = model.state.value.jobs.lastOrNull()
                if (job != null && job.state !in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING)) return@withTimeout job
                delay(2)
            }
            error("unreachable")
        }
        suspend fun close() { model.stopObserving(); owner.shutdown(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private suspend fun fixture(block: suspend (Fixture) -> Unit) { val f = Fixture(); try { withTimeout(40_000) { block(f) } } finally { f.close() } }
    @Test fun selectedModeAndCurrentNumericOwnerUseRealJobsAndExactOriginalEvidence() = runBlocking {
        for (modeChange in listOf(true, false)) fixture { f ->
            val file = Files.writeString(f.user.resolve("metadata"), "original bytes")
            f.start(checked = true); val tab = f.open(f.user); val selected = f.select(tab, file)
            val uid = (Files.getAttribute(file, "unix:uid") as Int).toLong(); val gid = (Files.getAttribute(file, "unix:gid") as Int).toLong()
            val action = if (modeChange) ScreenAction.SetMode(tab.state.id, listOf(selected), PosixMode(0x1A0))
                else ScreenAction.SetOwner(tab.state.id, listOf(selected), Principal(uid, null), Principal(gid, null))
            f.model.dispatch(action).join(); val job = f.done(); assertEquals(JobState.COMPLETED, job.state)
            assertEquals(selected, if (modeChange) (job.request as OperationRequest.SetMode).source else (job.request as OperationRequest.SetOwner).source)
            if (modeChange) assertEquals(0x1A0, (Files.getAttribute(file, "unix:mode") as Int) and 0xFFF)
            else { assertEquals(uid.toInt(), Files.getAttribute(file, "unix:uid")); assertEquals(gid.toInt(), Files.getAttribute(file, "unix:gid")) }
            assertEquals("original bytes", Files.readString(file))
        }
    }
    @Test fun selectionChangeCannotRetargetModeOrOwnershipAction() = runBlocking { fixture { f ->
        val file = Files.writeString(f.user.resolve("original"), "original"); val other = Files.writeString(f.user.resolve("other-file"), "other")
        f.start(checked = true); val tab = f.open(f.user); val selected = f.select(tab, file)
        f.model.dispatch(ScreenAction.Clear(tab.state.id)).join(); f.select(tab, other)
        f.model.dispatch(ScreenAction.SetMode(tab.state.id, listOf(selected), PosixMode(0x1A0))).join()
        assertEquals(FailureCode.CHANGED, f.model.state.value.failure!!.code); f.model.refreshJobs(); assertTrue(f.model.state.value.jobs.isEmpty()); assertEquals(0, f.disk.modes)
        assertEquals("original", Files.readString(file)); assertEquals("other", Files.readString(other))
    } }
    @Test fun changedSourceAtActualModeBoundaryRetainsFailureAndNeverMutatesReplacement() = runBlocking { fixture { f ->
        val file = Files.writeString(f.user.resolve("original"), "old bytes")
        f.start(checked = true); val tab = f.open(f.user); val selected = f.select(tab, file)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeMode = { entered.complete(Unit); release.await() }
        f.model.dispatch(ScreenAction.SetMode(tab.state.id, listOf(selected), PosixMode(0x1A0))).join(); entered.await()
        Files.writeString(file, "changed replacement bytes"); val before = Files.getAttribute(file, "unix:mode")
        release.complete(Unit); val job = f.done(); assertNotEquals(JobState.COMPLETED, job.state)
        assertEquals(before, Files.getAttribute(file, "unix:mode")); assertEquals(0, f.disk.modes); assertEquals("changed replacement bytes", Files.readString(file))
    } }
    @Test fun symbolicLinkStoresRawTargetWithoutReadingOrMutatingTarget() = runBlocking { fixture { f ->
        val outside = Files.writeString(f.root.resolve("outside"), "outside bytes")
        f.start(checked = true); val tab = f.open(f.user); val parent = tab.listing.directoryIdentity!!
        f.model.dispatch(ScreenAction.SymbolicLink(parent, "雪-link", "../outside")).join(); assertEquals(JobState.COMPLETED, f.done().state)
        assertEquals("../outside", Files.readSymbolicLink(f.user.resolve("雪-link")).toString()); assertEquals("outside bytes", Files.readString(outside))
    } }
    @Test fun hardLinkUsesOriginalSelectedInodeAndNeverUpgradesConditionalPolicy() = runBlocking {
        for (checked in listOf(false, true)) fixture { f ->
            val file = Files.writeString(f.user.resolve("original"), "shared bytes")
            f.start(checked); val tab = f.open(f.user); val selected = f.select(tab, file)
            f.model.dispatch(ScreenAction.HardLink(tab.state.id, listOf(selected), tab.listing.directoryIdentity!!, "alias")).join(); val job = f.done()
            assertEquals(if (checked) MutationGuarantee.CHECKED else MutationGuarantee.CONDITIONAL, f.model.state.value.policy)
            if (checked) { assertEquals(JobState.COMPLETED, job.state); assertTrue(Files.isSameFile(file, f.user.resolve("alias"))); assertEquals(2, Files.getAttribute(file, "unix:nlink")) }
            else { assertNotEquals(JobState.COMPLETED, job.state); assertFalse(Files.exists(f.user.resolve("alias"))); assertEquals(0, f.disk.links) }
        }
    }

    @Test fun requestedModelReusesActualOwnerAndDetachingCannotCancelOrReplayActualJob() = runBlocking { fixture { f ->
        assertFalse(Files.exists(f.private)); f.start(); assertEquals(0, f.disk.listedDirectories)
        val source = Files.writeString(f.user.resolve("source"), "actual content")
        val tab = f.open(f.user); val selected = f.select(tab, source)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        f.disk.beforeRead = { _, _ -> entered.complete(Unit); release.await() }
        f.model.dispatch(ScreenAction.Checksum(tab.state.id, listOf(selected), ChecksumAlgorithm.SHA256)).join(); entered.await()
        f.model.attach(); f.model.detach(); f.model.attach(); f.model.detach()
        f.model.refreshJobs(); assertEquals(1, f.model.state.value.jobs.size)
        val id = f.model.state.value.jobs.single().id
        val pausing = f.model.dispatch(ScreenAction.Control(id, JobControl.Pause))
        withTimeout(5000) { do { f.model.refreshJobs(); delay(2) } while (f.model.state.value.jobs.single().state != JobState.PAUSED) }
        assertFalse(pausing.isCompleted) // real control waits for the actual reader checkpoint
        release.complete(Unit); pausing.join()
        assertEquals(JobState.PAUSED, f.done().state)
        f.model.dispatch(ScreenAction.Control(id, JobControl.Cancel)).join()
        assertEquals(JobState.CANCELLED, f.done().state); assertEquals("actual content", Files.readString(source))
        assertEquals(1, f.model.state.value.jobs.size)
    } }
    @Test fun actualNamesRawSortParentAndMetadataProvenanceArePreserved() = runBlocking { fixture { f ->
        Files.writeString(f.user.resolve(".hidden\n\\β"), "1234567890"); Files.writeString(f.user.resolve("short"), "12")
        f.start(); val tab = f.open(f.user)
        f.model.dispatch(ScreenAction.Sort(tab.state.id, SortOrder(ListingField.SIZE))).join()
        f.await { it.workspace!!.tabs.single().state.viewOverrides.sort?.field == ListingField.SIZE }
        val rows = f.model.state.value.rows.getValue(tab.state.id)
        assertTrue(rows.first() is ListingRow.Parent)
        assertTrue(rows.filterIsInstance<ListingRow.Item>().any { it.entry.rawName == ".hidden\n\\β" })
        val files = rows.filterIsInstance<ListingRow.Item>().filter { it.entry.metadata.type.valueOrNull() == EntryType.REGULAR_FILE }
        assertEquals(listOf("short", ".hidden\n\\β"), files.map { it.entry.rawName })
        f.model.dispatch(ScreenAction.Select(tab.state.id, rows.first(), true)).join()
        assertEquals(FailureCode.INVALID_INPUT, f.model.state.value.failure!!.code)
        assertTrue(f.model.state.value.workspace!!.tabs.single().selected.isEmpty())
        val entry = files.first().entry.copy(metadata = files.first().entry.metadata.copy(owner = Metadata.Reported(Principal(12345, null)), mode = Metadata.Synthetic(PosixMode(0x180), "provider approximation")))
        assertEquals("12345", fieldText(entry, ListingField.OWNER, ViewSettings()))
        assertTrue(fieldText(entry, ListingField.MODE, ViewSettings()).contains("synthetic"))
        assertTrue(fieldText(entry, ListingField.INODE, ViewSettings()).contains("?"))
        assertEquals(".hidden\\n\\\\β", visible(files.last().entry.rawName))
        f.model.dispatch(ScreenAction.Defaults(ViewSettings(sizeFormat = SizeFormat.EXACT_BYTES))).join()
        val current = f.await { it.workspace!!.defaults.sizeFormat == SizeFormat.EXACT_BYTES }.workspace!!.tabs.single()
        assertNull(current.state.viewOverrides.sizeFormat) // header overrides sort only; other defaults stay inherited
    } }
    @Test fun incompleteOpeningAndFailedNavigationDoNotBecomeEmptySuccessOrReplaceConfirmedLocation() = runBlocking { fixture { f ->
        Files.writeString(f.other.resolve("partial"), "actual")
        f.start(); val confirmed = f.open(f.user)
        f.disk.incompleteList = true
        f.model.dispatch(ScreenAction.Navigate(confirmed.state.id, f.location(f.other))).join()
        val failed = f.await { it.workspace!!.tabs.single().navigationAttempt?.status == ListingStatus.PARTIAL }.workspace!!.tabs.single()
        assertEquals(f.location(f.user), failed.state.navigation.current); assertEquals(1, failed.navigationAttempt!!.entries.size)
        f.model.dispatch(ScreenAction.Open(f.location(f.other))).join()
        assertEquals(1, f.model.state.value.workspace!!.tabs.size)
        assertEquals(ListingStatus.PARTIAL, f.model.state.value.opening!!.status)
        assertEquals(1, f.model.state.value.opening!!.entries.size)
        assertNotNull(f.model.state.value.failure)
    } }
    @Test fun rapidSupersedingNavigationCancelsActualListingAndRetainsOnlyConfirmedTarget() = runBlocking { fixture { f ->
        f.start(); val tab = f.open(f.user); val entered = CompletableDeferred<Unit>(); val released = CompletableDeferred<Unit>()
        f.disk.beforeList = { target -> if (target == f.location(f.other)) { entered.complete(Unit); try { awaitCancellation() } finally { released.complete(Unit) } } }
        f.model.dispatch(ScreenAction.Navigate(tab.state.id, f.location(f.other))).join(); entered.await()
        f.model.dispatch(ScreenAction.Navigate(tab.state.id, f.location(f.destination))).join(); released.await()
        val state = f.await { it.workspace!!.tabs.single().state.navigation.current == f.location(f.destination) }
        assertNull(state.workspace!!.tabs.single().state.navigation.pending)
        assertFalse(state.workspace.tabs.single().state.navigation.history.contains(f.location(f.other)))
    } }
    @Test fun tenThousandActualNamesReachRecycledProjectionWithOnePendingNativeFrame() = runBlocking { fixture { f ->
        repeat(10_000) { Files.createFile(f.other.resolve(".entry-$it")) }
        f.start()
        val callbacks = LinkedBlockingQueue<() -> Unit>(); var delivered: ScreenSnapshot? = null
        val frames = LatestDelivery<ScreenSnapshot>({ callbacks.put(it) }, { delivered = it })
        val observer = launch(Dispatchers.Default) { f.model.state.collect(frames::offer) }
        val tab = f.open(f.other)
        f.await { it.rows[tab.state.id]?.size == 10_001 }
        delay(10); assertEquals(1, callbacks.size)
        callbacks.take().invoke()
        assertEquals(10_001, delivered!!.rows.getValue(tab.state.id).size)
        assertEquals(10_000, delivered!!.workspace!!.tabs.single().listing.entries.size)
        assertEquals(ListingStatus.COMPLETE, delivered!!.workspace!!.tabs.single().listing.status)
        frames.close(); observer.cancelAndJoin()
    } }
    @Test fun earlierChosenDirectoryRemainsBoundEvenWhenDestinationTabNavigatesElsewhere() = runBlocking { fixture { f ->
        val source = Files.writeString(f.user.resolve("file"), "exact transfer bytes")
        f.start(true); val from = f.open(f.user); val selected = f.select(from, source); val to = f.open(f.destination)
        val chosen = to.listing.directoryIdentity!!
        f.model.dispatch(ScreenAction.Navigate(to.state.id, f.location(f.other))).join()
        f.await { it.workspace!!.tabs.last().state.navigation.current == f.location(f.other) }
        val mutableSources = mutableListOf(selected)
        val work = f.model.dispatch(ScreenAction.Transfer(from.state.id, mutableSources, chosen, false, TransferOptions(CopyVerification.SHA256_READ_BACK, false, false)))
        mutableSources.clear(); work.join()
        assertEquals(JobState.COMPLETED, f.done().state)
        assertEquals("exact transfer bytes", Files.readString(f.destination.resolve("file")))
        assertFalse(Files.exists(f.other.resolve("file")))
        assertEquals(DirectoryBinding(chosen), (f.model.state.value.jobs.single().request as OperationRequest.Copy).expectedDestinationDirectory)
    } }
    @Test fun newPathnameOccupantNeverReceivesEarlierChosenCopyOrCreate() = runBlocking { fixture { f ->
        val source = Files.writeString(f.user.resolve("file"), "hold source")
        f.start(true); val from = f.open(f.user); val selected = f.select(from, source); val to = f.open(f.destination)
        val chosen = to.listing.directoryIdentity!!
        Files.move(f.destination, f.user.resolve("old-directory")); Files.createDirectory(f.destination)
        f.model.dispatch(ScreenAction.Transfer(from.state.id, listOf(selected), chosen, false, TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).join()
        f.model.refreshJobs()
        assertTrue(f.model.state.value.failure?.code == FailureCode.CHANGED || f.done().state == JobState.NEEDS_ATTENTION)
        f.model.dispatch(ScreenAction.Create(chosen, "new", CreationKind.EMPTY_FILE)).join()
        assertFalse(Files.exists(f.destination.resolve("file"))); assertFalse(Files.exists(f.destination.resolve("new")))
        assertEquals("hold source", Files.readString(source))
    } }
    @Test fun replacedSelectionCannotAcquireFreshConsentOrQueueOnOldDialogEvidence() = runBlocking { fixture { f ->
        val source = Files.writeString(f.user.resolve("file"), "original")
        f.start(true); val tab = f.open(f.user); val selected = f.select(tab, source)
        Files.delete(source); Files.writeString(source, "replacement with changed bytes")
        f.model.dispatch(ScreenAction.PreviewDelete(tab.state.id, listOf(selected), false)).join()
        assertEquals(FailureCode.CHANGED, f.model.state.value.failure!!.code); assertNull(f.model.state.value.deletion)
        f.model.dispatch(ScreenAction.Checksum(tab.state.id, listOf(selected), ChecksumAlgorithm.SHA256)).join()
        assertTrue(f.model.state.value.jobs.isEmpty()); assertEquals("replacement with changed bytes", Files.readString(source))
        // Controller mutation and the screen's StateFlow projection are separate tasks.
        // Await the actual stale projection, never refresh the original chosen source.
        val stale=f.await { it.workspace!!.tabs.single().selected.single().validity==SelectionValidity.STALE }
        assertEquals(SelectionValidity.STALE,stale.workspace!!.tabs.single().selected.single().validity)
    } }
    @Test fun deletePreviewDoesNothingUntilConfirmedAndDuplicateConfirmationNeverReplays() = runBlocking { fixture { f ->
        val source = Files.writeString(f.user.resolve("file"), "explicit delete")
        f.start(true); val tab = f.open(f.user); val selected = f.select(tab, source)
        f.model.dispatch(ScreenAction.PreviewDelete(tab.state.id, listOf(selected), false)).join()
        val preview = f.model.state.value.deletion!!; assertTrue(Files.exists(source)); assertTrue(f.model.state.value.jobs.isEmpty())
        f.model.dispatch(ScreenAction.ConfirmDelete(preview)).join(); assertEquals(JobState.COMPLETED, f.done().state)
        f.model.dispatch(ScreenAction.ConfirmDelete(preview)).join()
        assertEquals(FailureCode.CHANGED, f.model.state.value.failure!!.code); assertEquals(1, f.model.state.value.jobs.size)
        assertFalse(Files.exists(source))
    } }
    @Test fun recursiveConsentListsExactRootsAndSymlinkLeavesWithoutFollowingOrAutomaticConfirmation() = runBlocking { fixture { f ->
        val tree = Files.createDirectory(f.user.resolve("tree")); val outside = Files.writeString(f.user.resolve("outside"), "retain")
        Files.writeString(tree.resolve("file"), "member"); Files.createSymbolicLink(tree.resolve("link"), outside)
        f.start(true); val tab = f.open(f.user); val selected = f.select(tab, tree)
        f.model.dispatch(ScreenAction.PreviewDelete(tab.state.id, listOf(selected), true)).join()
        val preview = f.model.state.value.deletion!!
        assertEquals(setOf(f.location(tree), f.location(tree.resolve("file")), f.location(tree.resolve("link"))), preview.recursiveScope!!.map { it.location }.toSet())
        assertTrue(f.model.state.value.jobs.isEmpty()); assertEquals("retain", Files.readString(outside))
        f.model.dispatch(ScreenAction.DismissDelete).join(); assertTrue(Files.exists(tree))
    } }
    @Test fun settingsBookmarksPresetsAndTwoContextsReopenWithoutReplayingViewsOrPendingActions() = runBlocking { fixture { f ->
        f.start(); val first = f.open(f.user); val second = f.open(f.other)
        f.model.dispatch(ScreenAction.Show(first.state.id, listOf(first.state.id, second.state.id))).join()
        val format = StrftimeFormat.parse("%F %T").ok()
        f.model.dispatch(ScreenAction.Defaults(ViewSettings(timestampFormat = format, grouping = Grouping.MERGED))).join()
        f.model.dispatch(ScreenAction.BookmarkCurrent(f.location(f.user), "user")).join()
        f.model.dispatch(ScreenAction.Overrides(first.state.id, ViewSettings(timezone = TimezoneSetting.UTC, timestampFormat = format))).join()
        f.model.dispatch(ScreenAction.PresetSave("UTC", first.state.id)).join()
        f.model.dispatch(ScreenAction.Reset(first.state.id)).join()
        val inspections = f.disk.inspections; val listings = f.disk.listedDirectories
        f.model.stopObserving(); f.owner.shutdown().ok(); f.owner = f.owner(); f.model = WorkspaceScreenModel(f.owner); f.start()
        val restored = f.model.state.value.workspace!!
        assertEquals(listOf(first.state.id, second.state.id), restored.visible)
        assertEquals(f.location(f.user), restored.bookmarks.single().location); assertEquals("UTC", restored.presets.single().name)
        assertEquals(format, restored.defaults.timestampFormat); assertEquals(ViewOverrides(), restored.tabs.first().state.viewOverrides)
        assertTrue(restored.tabs.all { it.listing.status == ListingStatus.UNLOADED }); assertEquals(inspections, f.disk.inspections); assertEquals(listings, f.disk.listedDirectories)
        assertNull(f.model.state.value.deletion); assertTrue(f.model.state.value.jobs.isEmpty())
    } }
    @Test fun policyRestartDoesNotUpgradeQueuedGuaranteesAndClearsRestoredDestinationAuthority() = runBlocking { fixture { f ->
        f.start(); val tab = f.open(f.user)
        val parent = tab.listing.directoryIdentity!!
        f.model.dispatch(ScreenAction.Create(parent, "refused", CreationKind.DIRECTORY)).join(); val before = f.done()
        assertEquals(JobState.NEEDS_ATTENTION, before.state); assertFalse(Files.exists(f.user.resolve("refused")))
        f.model.choosePolicy(MutationGuarantee.CHECKED).join()
        val state = f.model.state.value
        assertEquals(MutationGuarantee.CHECKED, state.policy); assertEquals(ListingStatus.UNLOADED, state.workspace!!.tabs.single().listing.status)
        assertNull(state.workspace.tabs.single().listing.directoryIdentity); assertEquals(before.id, state.jobs.single().id)
        assertEquals(JobState.NEEDS_ATTENTION, state.jobs.single().state); assertFalse(Files.exists(f.user.resolve("refused")))
    } }
    @Test fun existingRequestedConfigurationIsReusedWhenTheWorkspaceScreenStarts() = runBlocking { fixture { f ->
        val configuration = RuntimeConfiguration(editor = dev.muntedcrocodile.filexplorer.editor.EditorLimits(8, 0))
        val original = f.owner.open(configuration).ok()
        f.model.start().join()
        assertNull(f.model.state.value.failure)
        assertNotNull(f.model.state.value.workspace)
        assertSame(original, f.owner.open(configuration).ok())
        assertEquals(configuration, f.owner.state.value.configuration)
    } }
    @Test fun explicitPolicyRestartPreservesOtherRequestedLimits() = runBlocking { fixture { f ->
        val configuration = RuntimeConfiguration(
            jobs = JobPolicy(recursiveLimits = RecursiveJobLimits(maxItems = 7)),
            editor = dev.muntedcrocodile.filexplorer.editor.EditorLimits(8, 0),
        )
        f.owner.open(configuration).ok()
        val file = Files.writeString(f.user.resolve("larger-than-chosen-limit"), "actual nine-plus bytes")
        f.model.choosePolicy(MutationGuarantee.CHECKED).join()
        val expected = configuration.copy(jobs = configuration.jobs.copy(mutationGuarantee = MutationGuarantee.CHECKED))
        assertEquals(expected, f.owner.state.value.configuration)
        val actual = f.owner.open(expected).ok().withServices { editor.open(f.location(file)).ok() }
        assertTrue(actual is dev.muntedcrocodile.filexplorer.editor.OpenedDocument.ReadOnly)
        assertEquals(dev.muntedcrocodile.filexplorer.editor.ReadOnlyReason.TOO_LARGE,
            (actual as dev.muntedcrocodile.filexplorer.editor.OpenedDocument.ReadOnly).reason)
        assertEquals(0, f.disk.listedDirectories)
        assertTrue(f.model.state.value.jobs.isEmpty())
    } }
    @Test fun remoteIdentityRetainsDistinctSharesAccountContextsAndUnambiguousIpv6Port() {
        fun remote(share: String, account: String = "account-one") = Location.Remote(RemoteEndpoint(EndpointId(account), RemoteProtocol.SMB3, "2001:db8::1", 445, share), AbsolutePath("/folder/../raw%2fname"))
        assertNotEquals(identity(remote("first")), identity(remote("second")))
        assertNotEquals(identity(remote("first")), identity(remote("first", "account-two")))
        val text = displayIdentity(remote("first"))
        assertTrue(text.contains("host: 2001:db8::1\nport: 445")); assertTrue(text.contains("share: first"))
        assertTrue(text.startsWith("/folder/../raw%2fname")); assertFalse(text.contains("2001:db8::1:445"))
    }
    @Test fun actualRawSpecialModesRenderSymbolicallyWithExactOctalInDetails() = runBlocking { fixture { f ->
        val file = Files.writeString(f.user.resolve("mode"), "bytes")
        Files.setAttribute(file, "unix:mode", 0x8000 or 0xFE4) // 07744: setuid+setgid+sticky, u=rwx,g=r,o=r
        val entry = f.disk.inspect(f.location(file)).ok()
        assertEquals(0xFE4, entry.metadata.mode.valueOrNull()!!.bits)
        assertEquals("-rwsr-Sr-T", fieldText(entry, ListingField.MODE, ViewSettings()))
        assertTrue(details(entry, ViewSettings()).contains("MODE OCTAL: 07744"))
        assertEquals("drwxrwxrwt", symbolicMode(PosixMode(0x3FF), EntryType.DIRECTORY))
        assertEquals("lrwxrwxrwx", symbolicMode(PosixMode(0x1FF), EntryType.SYMBOLIC_LINK))
        assertEquals("?---------", symbolicMode(PosixMode(0), null))
        val synthetic = entry.copy(metadata = entry.metadata.copy(mode = Metadata.Synthetic(PosixMode(0x180), "not a POSIX mode")))
        assertTrue(fieldText(synthetic, ListingField.MODE, ViewSettings()).startsWith("~-rw------- (synthetic:"))
        assertTrue(details(synthetic, ViewSettings()).contains("~0600 (synthetic:"))
    } }
    @Test fun concurrentSelectionBetweenRevalidationAndPreparationCannotPublishDifferentConsent() = runBlocking { fixture { f ->
        val first = Files.writeString(f.user.resolve("first"), "retain first")
        val second = Files.writeString(f.user.resolve("second"), "retain second")
        val entered = CompletableDeferred<Unit>(); val proceed = CompletableDeferred<Unit>()
        f.model = WorkspaceScreenModel(f.owner) { entered.complete(Unit); proceed.await() }
        f.start(true); val tab = f.open(f.user); val selected = f.select(tab, first)
        val preparing = f.model.dispatch(ScreenAction.PreviewDelete(tab.state.id, listOf(selected), false))
        entered.await()
        val runtime = f.owner.open(RuntimeConfiguration(jobs = JobPolicy(MutationGuarantee.CHECKED))).ok()
        runtime.withServices {
            workspace.clearSelection(tab.state.id).ok()
            workspace.select(tab.state.id, ListingRow.Item(tab.listing.entries.single { it.location == f.location(second) }), true).ok()
        }
        proceed.complete(Unit); preparing.join()
        assertEquals(FailureCode.CHANGED, f.model.state.value.failure!!.code); assertNull(f.model.state.value.deletion)
        assertTrue(f.model.state.value.jobs.isEmpty()); assertEquals("retain first", Files.readString(first)); assertEquals("retain second", Files.readString(second))
    } }

    @Test fun actualConflictResolutionRefusesChangedObservedDestinationAndStaleConflictId() = runBlocking { fixture { f ->
        val source = Files.writeString(f.user.resolve("file"), "original source")
        val target = Files.writeString(f.destination.resolve("file"), "prior destination")
        f.start(true); val from = f.open(f.user); val selected = f.select(from, source); val to = f.open(f.destination)
        f.model.dispatch(ScreenAction.Transfer(from.state.id, listOf(selected), to.listing.directoryIdentity!!, false, TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))).join()
        val job = f.done(); val conflict = job.conflicts.single()
        Files.writeString(target, "changed outside while consent dialog was open")
        f.model.dispatch(ScreenAction.Control(job.id, JobControl.Resolve(conflict.id, ConflictResolution.Replace))).join()
        assertEquals(JobState.NEEDS_ATTENTION, f.done().state)
        assertEquals("changed outside while consent dialog was open", Files.readString(target)); assertEquals("original source", Files.readString(source))
        f.model.dispatch(ScreenAction.Control(job.id, JobControl.Resolve(conflict.id, ConflictResolution.Replace))).join()
        assertEquals(FailureCode.CHANGED, f.model.state.value.failure!!.code)
        assertEquals(1, f.model.state.value.jobs.size)
    } }

    @Test fun closedActualJobPortIsUnavailableRatherThanSuccessfulEmptyQueue() = runBlocking { fixture { f ->
        f.start(); assertTrue(f.model.state.value.jobsLoaded); assertNull(f.model.state.value.jobsFailure)
        f.owner.shutdown().ok(); f.model.refreshJobs()
        assertEquals(FailureCode.IO, f.model.state.value.jobsFailure!!.code)
        assertEquals(FailureCode.IO, f.model.state.value.failure!!.code)
    } }

}
