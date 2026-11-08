package dev.muntedcrocodile.filexplorer.core

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class FoundationBehaviorTest {
    private fun local(path: String) = Location.Local(AbsolutePath(path))
    private fun entry(name: String, bytes: Long? = null, directory: Boolean = false) = DirectoryEntry(
        local("/storage/$name"), name,
        EntryMetadata(
            type = Metadata.Reported(if (directory) EntryType.DIRECTORY else EntryType.REGULAR_FILE),
            sizeBytes = bytes?.let { Metadata.Reported(it) } ?: unknown(),
        ), ObjectEvidence(null, null),
    )
    private val boundary = ParentNavigation.Boundary(BoundaryKind.FILESYSTEM_ROOT, "Filesystem root")
    private fun names(rows: List<ListingRow>) = rows.filterIsInstance<ListingRow.Item>().map { it.entry.rawName }
    private val session = SessionId("live-1")
    private val request = NavigationRequestId("request-1")
    private fun tab(shellAvailable: Boolean = true) = TabState(
        TabId("one"), NavigationState(local("/storage")), Selection(setOf(local("/storage/a"))),
        terminal = if (shellAvailable) TerminalAvailability.Available(ShellBinding.Local(local("/storage")))
            else TerminalAvailability.Unavailable(ShellUnavailableReason.NO_FILESYSTEM_SHELL, "Provider has no shell"),
        shell = if (shellAvailable) ShellSessionState.Live(session, ShellBoundary.BUSY) else ShellSessionState.Absent,
    )

    @Test fun `pending navigation leaves both views selection and history at confirmed location`() {
        val initial = tab()
        val result = TabNavigation.request(initial, request, local("/storage/next"))
        assertEquals(initial.navigation.current, result.tab.navigation.current)
        assertEquals(initial.navigation.history, result.tab.navigation.history)
        assertEquals(initial.selection, result.tab.selection)
        assertEquals(local("/storage/next"), result.tab.navigation.pending!!.target)
        assertTrue(result.effects.single() is NavigationEffect.CoordinateAtShellBoundary)
        // BUSY does not disable or replace the live session; user input remains independent.
        assertEquals(initial.shell, result.tab.shell)
    }

    @Test fun `only correlated acknowledgement from current shell commits directory change`() {
        val initial = tab()
        val target = local("/storage/next")
        val pending = TabNavigation.request(initial, request, target).tab
        assertEquals(pending, TabNavigation.explorerConfirmed(pending, request, target).tab)
        assertEquals(pending, TabNavigation.shellConfirmed(pending, SessionId("old"), 1, target, request).tab)
        assertEquals(pending, TabNavigation.shellConfirmed(pending, session, 1, target, NavigationRequestId("other")).tab)
        assertEquals(pending, TabNavigation.shellConfirmed(pending, session, 1, local("/wrong"), request).tab)
        val result = TabNavigation.shellConfirmed(pending, session, 1, target, request).tab
        assertEquals(target, result.navigation.current)
        assertNull(result.navigation.pending)
        assertEquals(listOf(initial.navigation.current, target), result.navigation.history)
        assertTrue(result.selection.locations.isEmpty())
    }

    @Test fun `failed navigation retains last shared state and next request can proceed`() {
        val initial = tab()
        val pending = TabNavigation.request(initial, request, local("/denied")).tab
        val failure = Failure(FailureCode.DENIED, "Access denied", local("/denied"))
        val failed = TabNavigation.failed(pending, request, failure).tab
        assertEquals(initial.navigation.current, failed.navigation.current)
        assertEquals(initial.navigation.history, failed.navigation.history)
        assertEquals(initial.selection, failed.selection)
        assertEquals(failure, failed.navigation.lastFailure)
        assertNotNull(TabNavigation.request(failed, NavigationRequestId("two"), local("/allowed")).tab.navigation.pending)
    }

    @Test fun `genuine shell cwd update cancels pending explorer change and rejects late ack`() {
        val pending = TabNavigation.request(tab(), request, local("/pending")).tab
        val result = TabNavigation.shellConfirmed(pending, session, 10, local("/from-shell"))
        assertEquals(local("/from-shell"), result.tab.navigation.current)
        assertTrue(result.effects.first() is NavigationEffect.CancelPending)
        assertEquals(result.tab, TabNavigation.shellConfirmed(result.tab, session, 11, local("/pending"), request).tab)
        assertEquals(result.tab, TabNavigation.shellConfirmed(result.tab, session, 9, local("/stale")).tab)
    }

    @Test fun `session replacement invalidates pending requests without replaying or changing location`() {
        val pending = TabNavigation.request(tab(), request, local("/next")).tab
        val result = TabNavigation.sessionChanged(pending, ShellSessionState.Live(SessionId("new"), ShellBoundary.SAFE))
        assertNull(result.tab.navigation.pending)
        assertEquals(pending.navigation.current, result.tab.navigation.current)
        assertEquals(result.tab, TabNavigation.shellConfirmed(result.tab, session, 2, local("/next"), request).tab)
        assertTrue(result.effects.single() is NavigationEffect.CancelPending)
    }

    @Test fun `unavailable shell uses validated explorer navigation without fake shell`() {
        val initial = tab(false)
        val target = Location.Document("content://provider/document/opaque%3A1", "content://provider/tree/opaque")
        val pending = TabNavigation.request(initial, request, target)
        assertTrue(pending.effects.single() is NavigationEffect.ValidateExplorerDirectory)
        assertEquals(initial.navigation.current, pending.tab.navigation.current)
        val confirmed = TabNavigation.explorerConfirmed(pending.tab, request, target).tab
        assertEquals(target, confirmed.navigation.current)
        assertEquals(ShellSessionState.Absent, confirmed.shell)
    }

    @Test fun `starting or dead shell cannot silently fall back to explorer-only navigation`() {
        val initial = tab().copy(shell = ShellSessionState.Starting)
        val result = TabNavigation.request(initial, request, local("/next"))
        assertNull(result.tab.navigation.pending)
        assertEquals(initial.navigation.current, result.tab.navigation.current)
        assertEquals(FailureCode.DISCONNECTED, result.tab.navigation.lastFailure!!.code)
    }

    @Test fun `default listing includes hidden entries keeps parent separate and groups directories first`() {
        val entries = listOf(entry("z-dir", directory = true), entry(".hidden"), entry("a-file"))
        val rows = ListingView.rows(entries, boundary, ViewSettings())
        assertTrue(rows.first() is ListingRow.Parent)
        assertEquals(listOf("z-dir", ".hidden", "a-file"), names(rows))
        assertEquals(3, rows.filterIsInstance<ListingRow.Item>().size)
    }

    @Test fun `size sorting uses exact bytes even when display rounds to same value`() {
        val smaller = entry("z", 1_500_000)
        val larger = entry("a", 1_510_000)
        assertEquals(formatSize(smaller.metadata.sizeBytes.valueOrNull()!!, SizeFormat.DECIMAL), formatSize(larger.metadata.sizeBytes.valueOrNull()!!, SizeFormat.DECIMAL))
        val settings = ViewSettings(grouping = Grouping.MERGED, sort = SortOrder(ListingField.SIZE))
        assertEquals(listOf("z", "a", "unknown"), names(ListingView.rows(listOf(larger, entry("unknown"), smaller), boundary, settings)))
        assertEquals(listOf("a", "z", "unknown"), names(ListingView.rows(listOf(smaller, entry("unknown"), larger), boundary, settings.copy(sort = SortOrder(ListingField.SIZE, SortDirection.DESCENDING)))))
    }

    @Test fun `group order is independent of sort direction and files first and merged are available`() {
        val entries = listOf(entry("a-dir", 0, true), entry("b-file", 10), entry("z-dir", 0, true))
        val descending = ViewSettings(sort = SortOrder(ListingField.NAME, SortDirection.DESCENDING))
        assertEquals(listOf("z-dir", "a-dir", "b-file"), names(ListingView.rows(entries, boundary, descending)))
        assertEquals(listOf("b-file", "z-dir", "a-dir"), names(ListingView.rows(entries, boundary, descending.copy(grouping = Grouping.FILES_FIRST))))
        assertEquals(listOf("z-dir", "b-file", "a-dir"), names(ListingView.rows(entries, boundary, descending.copy(grouping = Grouping.MERGED))))
    }

    @Test fun `byte formats handle large files binary decimal rounding and exact properties`() {
        assertEquals("1.5 MB", formatSize(1_500_000, SizeFormat.DECIMAL))
        assertEquals("1.0 MiB", formatSize(1_048_576, SizeFormat.BINARY))
        assertEquals("5368709120 B", formatSize(5_368_709_120, SizeFormat.EXACT_BYTES))
        assertEquals("5.4 GB", formatSize(5_368_709_120, SizeFormat.DECIMAL))
        assertEquals("1.0 MB", formatSize(999_999, SizeFormat.DECIMAL))
        assertEquals("0 B", formatSize(0, SizeFormat.DECIMAL))
        assertEquals("9.2 EB", formatSize(Long.MAX_VALUE, SizeFormat.DECIMAL))
    }

    @Test fun `default time formatting has real timezone conversion and UTC option`() {
        val instant = Instant.parse("2026-01-01T01:02:03Z")
        val hawaii = ZoneId.of("Pacific/Honolulu")
        assertEquals("31/12/2025 - 15:02:03", ViewSettings().formatTimestamp(instant, hawaii))
        assertEquals("01/01/2026 - 01:02:03", ViewSettings(timezone = TimezoneSetting.UTC).formatTimestamp(instant, hawaii))
    }

    @Test fun `invalid strftime retains last valid format and preview uses exact accepted format`() {
        val settings = ViewSettings().editTimestampFormat("%F %T %%").settings
        assertEquals("2026-02-03 04:05:06 %", settings.formatTimestamp(Instant.parse("2026-02-03T04:05:06Z"), ZoneId.of("UTC")))
        for (invalid in listOf("%Q", "%", "%s", "%_d", "")) {
            val edited = settings.editTimestampFormat(invalid)
            assertEquals(settings, edited.settings)
            assertNotNull(edited.error)
        }
    }

    @Test fun `presets capture all settings while reset restores inheritance`() {
        val global = ViewSettings()
        val configured = global.copy(sizeFormat = SizeFormat.BINARY, timezone = TimezoneSetting.UTC, showHidden = false)
        val overrides = ViewPreset("Technical", configured).applyToTab()
        assertEquals(configured, overrides.resolve(global.copy(sizeFormat = SizeFormat.EXACT_BYTES)))
        assertEquals(global, ViewOverrides().resolve(global))
        assertEquals(configured, ViewOverrides(sizeFormat = SizeFormat.BINARY, timezone = TimezoneSetting.UTC, showHidden = false).resolve(global))
    }

    @Test fun `opaque document archive and endpoint identities survive without display normalization`() {
        val uri = "content://provider/tree/primary%3Aroot/document/primary%3Aroot%2Fodd%25name"
        val document = Location.Document(uri, "content://provider/tree/primary%3Aroot")
        assertEquals(uri, document.documentUri)
        assertNotEquals(local("/a/../b"), local("/b"))
        val endpoint = RemoteEndpoint(EndpointId("account-a"), RemoteProtocol.SFTP, "example.test", 22)
        assertNotEquals(Location.Remote(endpoint, AbsolutePath("/x")), Location.Remote(endpoint.copy(id = EndpointId("account-b")), AbsolutePath("/x")))
        val archive = Location.Archive(document, "../unsafe\nmember")
        assertEquals("../unsafe\nmember", archive.memberPath)
        assertEquals(document, archive.container)
    }

    @Test fun `unknown and synthetic metadata retain distinct provenance and do not grant actions`() {
        val synthetic = Metadata.Synthetic(PosixMode(0x1FF), "Provider projection")
        val metadata = EntryMetadata(mode = synthetic)
        assertTrue(metadata.sizeBytes is Metadata.Unknown)
        assertEquals("Provider projection", (metadata.mode as Metadata.Synthetic).explanation)
        assertTrue(LocationCapabilities(emptyMap())[Capability.CHMOD] is CapabilitySupport.Unavailable)
        assertNotEquals(Metadata.Reported(0L), metadata.sizeBytes)
    }

    @Test fun `modifier latches survive composition then modify exactly next key`() {
        val latched = ModifierLatches().toggleControl().toggleAlt()
        val composing = TerminalInput.Compose("c", 1, 1)
        assertEquals(latched to composing, latched.apply(composing))
        val (cleared, input) = latched.apply(TerminalInput.CommitText("c"))
        assertEquals(ModifierLatches(), cleared)
        assertEquals(Modifiers(control = true, alt = true), (input as TerminalInput.CommitText).modifiers)
        assertEquals(Modifiers(), (cleared.apply(TerminalInput.Key(TerminalKey.UP)).second as TerminalInput.Key).modifiers)
    }

    @Test fun `cross-context confirmation disables old shell and requires correlated safe boundary`() {
        val target = Location.Document("content://provider/document/id", "content://provider/tree/root");
        val pending = TabNavigation.request(tab(), request, target).tab
        val unavailable = TerminalAvailability.Unavailable(ShellUnavailableReason.NO_FILESYSTEM_SHELL, "Document URI")
        assertEquals(pending, TabNavigation.shellConfirmed(pending, session, 1, target, request).tab)
        assertEquals(pending, TabNavigation.contextConfirmed(pending, request, SessionId("old"), 1, unavailable, ShellSessionState.Absent).tab)
        assertEquals(pending, TabNavigation.contextConfirmed(pending, request, session, 1, unavailable, pending.shell).tab)
        val result = TabNavigation.contextConfirmed(pending, request, session, 1, unavailable, ShellSessionState.Absent).tab
        assertEquals(target, result.navigation.current)
        assertEquals(unavailable, result.terminal)
        assertEquals(ShellSessionState.Absent, result.shell)
    }

    @Test fun `SSH shell reports require explicit path mapping and same endpoint`() {
        val endpoint = RemoteEndpoint(EndpointId("remote"), RemoteProtocol.SFTP, "example.test", 22)
        val start = Location.Remote(endpoint, AbsolutePath("/sftp-root"))
        val target = Location.Remote(endpoint, AbsolutePath("/sftp-root/next"))
        val initial = tab().copy(navigation = NavigationState(start), terminal = TerminalAvailability.Available(
            ShellBinding.Ssh(start, AbsolutePath("/real-root")),
        ))
        assertEquals(initial, TabNavigation.shellConfirmed(initial, session, 1, target).tab)
        val mapped = ShellBinding.Ssh(target, AbsolutePath("/real-root/next"))
        val result = TabNavigation.shellConfirmed(initial, session, 1, target, mappedBinding = mapped).tab
        assertEquals(target, result.navigation.current)
        assertEquals(TerminalAvailability.Available(mapped), result.terminal)
        val other = target.copy(endpoint = endpoint.copy(id = EndpointId("other-account")))
        assertEquals(initial, TabNavigation.shellConfirmed(initial, session, 1, other, mappedBinding = ShellBinding.Ssh(other, AbsolutePath("/real-root/next"))).tab)
    }

    @Test fun `ordinary boundary state update cannot reset monotonic shell sequence`() {
        val confirmed = TabNavigation.shellConfirmed(tab(), session, 10, local("/next")).tab
        val busy = TabNavigation.sessionChanged(confirmed, ShellSessionState.Live(session, ShellBoundary.BUSY)).tab
        assertEquals(10L, busy.navigation.lastShellSequence)
        assertEquals(busy, TabNavigation.shellConfirmed(busy, session, 9, local("/stale")).tab)
    }

    @Test fun `reattaching a surviving session retains its sequence and rejects old reports`() {
        val confirmed = TabNavigation.shellConfirmed(tab(), session, 10, local("/next")).tab
        val disconnected = TabNavigation.sessionChanged(confirmed, ShellSessionState.Disconnected(session, true)).tab
        val reattached = TabNavigation.sessionChanged(disconnected, ShellSessionState.Live(session, ShellBoundary.SAFE)).tab
        assertEquals(10L, reattached.navigation.lastShellSequence)
        assertEquals(reattached, TabNavigation.shellConfirmed(reattached, session, 9, local("/stale")).tab)
    }

    @Test fun `terminal probe cannot attach a shell mapped to another directory`() {
        val initial = tab(false)
        val unrelated = TerminalAvailability.Available(ShellBinding.Local(local("/unrelated")))
        val live = ShellSessionState.Live(session, ShellBoundary.SAFE)
        assertEquals(initial, TabNavigation.terminalProbed(initial, unrelated, live).tab)
        val correct = TerminalAvailability.Available(ShellBinding.Local(initial.navigation.current as Location.Local))
        assertEquals(correct, TabNavigation.terminalProbed(initial, correct, live).tab.terminal)
    }

    @Test fun `numeric metadata sorts numerically without converting to display strings`() {
        val twenty = entry("twenty").let { it.copy(metadata = it.metadata.copy(owner = Metadata.Reported(Principal(20, null)), inode = Metadata.Reported(java.math.BigInteger("20")))) }
        val hundred = entry("hundred").let { it.copy(metadata = it.metadata.copy(owner = Metadata.Reported(Principal(100, null)), inode = Metadata.Reported(java.math.BigInteger("100")))) }
        for (field in listOf(ListingField.OWNER, ListingField.INODE)) {
            val settings = ViewSettings(sort = SortOrder(field))
            assertEquals(listOf("twenty", "hundred"), names(ListingView.rows(listOf(hundred, twenty), boundary, settings)))
        }
    }

    @Test fun `raw control characters remain operation identity through listing sorting`() {
        val unusual = entry("name\nwith\ttabs", 10)
        val item = ListingView.rows(listOf(unusual), boundary, ViewSettings()).filterIsInstance<ListingRow.Item>().single()
        assertEquals(unusual.location, item.entry.location)
        assertEquals("name\nwith\ttabs", item.entry.rawName)
    }
}
