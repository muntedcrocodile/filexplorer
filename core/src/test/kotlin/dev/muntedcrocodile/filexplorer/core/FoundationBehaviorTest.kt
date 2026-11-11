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
        shell = if (shellAvailable) ShellSessionState.Live(session, ShellBoundary.BUSY, ownerFacts) else ShellSessionState.Absent,
    )

    private val ownerFacts = ShellOwner(session, 1, 1, OwnerRole.ACTIVE)
    private class Issuer : NavigationAuthority, OwnerAuthority, InitialAttachmentAuthority {
        val initial = java.util.IdentityHashMap<InitialAttachmentToken, InitialAttachmentFacts>()
        override suspend fun initialAttachment(tab: TabId, lease: SessionLease, expected: Location): Outcome<InitialAttachmentToken> = denied()
        override fun resolveInitial(token: InitialAttachmentToken, tab: TabId, expected: Location): Outcome<InitialAttachmentFacts> = initial[token]?.takeIf { it.tab == tab }?.let { Outcome.Success(it) } ?: denied()
        val commits = java.util.IdentityHashMap<NavigationCommitToken, NavigationCommitFacts>()
        val observations = java.util.IdentityHashMap<ObservationToken, CwdObservation>()
        private fun denied() = Outcome.Failed(Failure(FailureCode.DENIED, "foreign token"))
        override fun resolve(token: NavigationCommitToken, tab: TabId, request: NavigationRequestId): Outcome<NavigationCommitFacts> =
            commits[token]?.takeIf { it.tab == tab && it.request == request }?.let { Outcome.Success(it) } ?: denied()
        override fun resolve(token: ObservationToken): Outcome<CwdObservation> = observations[token]?.let { Outcome.Success(it) } ?: denied()
        override fun resolve(token: OwnerReceiptToken, request: OwnerRequest): Outcome<OwnerReceipt> = denied()
    }
    private fun confirmed(tab: TabState, sessionId: SessionId, sequence: Long, actual: Location,
        requestId: NavigationRequestId? = null, mappedBinding: ShellBinding? = null): NavigationTransition {
        val previous = (tab.shell as? ShellSessionState.Live)?.owner ?: return NavigationTransition(tab)
        val old = (tab.terminal as? TerminalAvailability.Available)?.binding ?: return NavigationTransition(tab)
        if (old is ShellBinding.Ssh && mappedBinding == null) return NavigationTransition(tab)
        val binding = mappedBinding ?: (actual as? Location.Local)?.let { ShellBinding.Local(it) } ?: return NavigationTransition(tab)
        val path = when (binding) { is ShellBinding.Local -> binding.directory.navigationPath; is ShellBinding.Ssh -> binding.mappedShellPath }
        val observation = CwdObservation(NativePosition(previous.copy(session = sessionId), sequence, 1), AddressEvidence.Known(path, path, binding))
        val issuer = Issuer(); val ingress = TerminalNavigationIngress(issuer, issuer)
        if (requestId == null) {
            val token = object : ObservationToken {}; issuer.observations[token] = observation
            return ingress.observed(tab, token)
        }
        val token = object : NavigationCommitToken {}
        issuer.commits[token] = NavigationCommitFacts(tab.id, requestId, previous.copy(session = sessionId), actual,
            TerminalAvailability.Available(binding), ShellSessionState.Live(sessionId, ShellBoundary.BUSY, previous.copy(session = sessionId)), observation, 0)
        return ingress.confirmed(tab, token)
    }
    private fun contextConfirmed(tab: TabState, id: NavigationRequestId, previousSessionId: SessionId, sequence: Long,
        terminal: TerminalAvailability, shell: ShellSessionState): NavigationTransition {
        val source = (tab.shell as? ShellSessionState.Live)?.owner ?: return NavigationTransition(tab)
        val issuer = Issuer(); val token = object : NavigationCommitToken {}
        issuer.commits[token] = NavigationCommitFacts(tab.id, id, source.copy(session = previousSessionId), tab.navigation.pending!!.target, terminal, shell, null, 0)
        return TerminalNavigationIngress(issuer, issuer).confirmed(tab, token)
    }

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
        assertEquals(pending, confirmed(pending, SessionId("old"), 1, target, request).tab)
        assertEquals(pending, confirmed(pending, session, 1, target, NavigationRequestId("other")).tab)
        assertEquals(pending, confirmed(pending, session, 1, local("/wrong"), request).tab)
        val result = confirmed(pending, session, 1, target, request).tab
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
        val result = confirmed(pending, session, 10, local("/from-shell"))
        assertEquals(local("/from-shell"), result.tab.navigation.current)
        assertTrue(result.effects.first() is NavigationEffect.CancelPending)
        assertEquals(result.tab, confirmed(result.tab, session, 11, local("/pending"), request).tab)
        assertEquals(result.tab, confirmed(result.tab, session, 9, local("/stale")).tab)
    }

    @Test fun `session replacement invalidates pending requests without replaying or changing location`() {
        val pending = TabNavigation.request(tab(), request, local("/next")).tab
        val result = TabNavigation.sessionChanged(pending, ShellSessionState.Live(SessionId("new"), ShellBoundary.SAFE))
        assertNull(result.tab.navigation.pending)
        assertEquals(pending.navigation.current, result.tab.navigation.current)
        assertEquals(result.tab, confirmed(result.tab, session, 2, local("/next"), request).tab)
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
        assertEquals(pending, confirmed(pending, session, 1, target, request).tab)
        assertEquals(pending, contextConfirmed(pending, request, SessionId("old"), 1, unavailable, ShellSessionState.Absent).tab)
        assertEquals(pending, contextConfirmed(pending, request, session, 1, unavailable, pending.shell).tab)
        val result = contextConfirmed(pending, request, session, 1, unavailable, ShellSessionState.Absent).tab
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
        assertEquals(initial, confirmed(initial, session, 1, target).tab)
        val mapped = ShellBinding.Ssh(target, AbsolutePath("/real-root/next"))
        val result = confirmed(initial, session, 1, target, mappedBinding = mapped).tab
        assertEquals(target, result.navigation.current)
        assertEquals(TerminalAvailability.Available(mapped), result.terminal)
        val other = target.copy(endpoint = endpoint.copy(id = EndpointId("other-account")))
        assertEquals(initial, confirmed(initial, session, 1, other, mappedBinding = ShellBinding.Ssh(other, AbsolutePath("/real-root/next"))).tab)
    }

    @Test fun `ordinary boundary state update cannot reset monotonic shell sequence`() {
        val confirmed = confirmed(tab(), session, 10, local("/next")).tab
        val busy = TabNavigation.sessionChanged(confirmed, ShellSessionState.Live(session, ShellBoundary.BUSY)).tab
        assertEquals(10L, busy.navigation.lastShellSequence)
        assertEquals(busy, confirmed(busy, session, 9, local("/stale")).tab)
    }

    @Test fun `reattaching a surviving session retains its sequence and rejects old reports`() {
        val confirmed = confirmed(tab(), session, 10, local("/next")).tab
        val disconnected = TabNavigation.sessionChanged(confirmed, ShellSessionState.Disconnected(session, true)).tab
        val reattached = TabNavigation.sessionChanged(disconnected, ShellSessionState.Live(session, ShellBoundary.SAFE)).tab
        assertEquals(10L, reattached.navigation.lastShellSequence)
        assertEquals(reattached, confirmed(reattached, session, 9, local("/stale")).tab)
    }

    @Test fun `terminal probe cannot attach a shell mapped to another directory`() {
        val initial = tab(false)
        val unrelated = TerminalAvailability.Available(ShellBinding.Local(local("/unrelated")))
        val live = ShellSessionState.Live(session, ShellBoundary.SAFE)
        assertEquals(initial, TabNavigation.terminalProbed(initial, unrelated, live).tab)
        val correct = TerminalAvailability.Available(ShellBinding.Local(initial.navigation.current as Location.Local))
        assertEquals(initial, TabNavigation.terminalProbed(initial, correct, live).tab) // bare facts cannot attach a shell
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
    @Suppress("DEPRECATION")
    @Test fun `legacy cwd boundary and probe facts cannot authorize navigation`() {
        val pending = TabNavigation.request(tab(), request, local("/next")).tab
        assertEquals(pending, TabNavigation.shellConfirmed(pending, session, 10, local("/next"), request).tab)
        assertEquals(pending, TabNavigation.contextConfirmed(pending, request, session, 10, pending.terminal, pending.shell).tab)
        assertEquals(tab(false), TabNavigation.terminalProbed(tab(false), tab().terminal, tab().shell).tab)
    }
    @Test fun `injected issuer rejects lookalike foreign and retired observation tokens`() {
        val actual = Issuer(); val foreign = Issuer(); val ingress = TerminalNavigationIngress(actual, actual)
        val token = object : ObservationToken { override fun equals(other: Any?) = true; override fun hashCode() = 0 }
        val path = AbsolutePath("/actual")
        val fact = CwdObservation(NativePosition(ownerFacts, 4, 2), AddressEvidence.Known(path, path, ShellBinding.Local(local("/actual"))))
        foreign.observations[token] = fact
        assertEquals(tab(), ingress.observed(tab(), token).tab)
        actual.observations[object : ObservationToken {}] = fact
        assertEquals(tab(), ingress.observed(tab(), token).tab)
        actual.observations[token] = fact
        assertEquals(local("/actual"), ingress.observed(tab(), token).tab.navigation.current)
        actual.observations.remove(token)
        assertEquals(tab(), ingress.observed(tab(), token).tab)
    }
    @Test fun `tagged cwd is observation only and never a SAFE or CD acknowledgement`() {
        val pending = TabNavigation.request(tab(), request, local("/next")).tab
        val actual = Issuer(); val token = object : ObservationToken {}; val path = AbsolutePath("/next")
        actual.observations[token] = CwdObservation(NativePosition(ownerFacts, 2, 7), AddressEvidence.Known(path, path, ShellBinding.Local(local("/next"))), 1)
        val seen = TerminalNavigationIngress(actual, actual).observed(pending, token).tab
        assertEquals(pending.navigation.current, seen.navigation.current)
        assertEquals(pending.navigation.pending, seen.navigation.pending)
        assertEquals(ShellBoundary.BUSY, (seen.shell as ShellSessionState.Live).boundary)
        assertEquals(2L, seen.navigation.lastObservedShell!!.at.sequence)
    }

    @Test fun `unchanged untagged observations retain queued navigation and selection`() {
        val pending = TabNavigation.request(tab(), request, local("/next")).tab
        val issuer = Issuer(); val ingress = TerminalNavigationIngress(issuer, issuer)
        val path = AbsolutePath("/storage")
        var current = pending
        for (sequence in 1L..2L) {
            val token = object : ObservationToken {}
            issuer.observations[token] = CwdObservation(NativePosition(ownerFacts, sequence, sequence + 1),
                AddressEvidence.Known(path, path, ShellBinding.Local(local("/storage"))))
            val result = ingress.observed(current, token)
            assertEquals(pending.navigation.pending, result.tab.navigation.pending)
            assertEquals(pending.navigation.history, result.tab.navigation.history)
            assertEquals(pending.selection, result.tab.selection)
            assertEquals(pending.shell, result.tab.shell)
            assertTrue(result.effects.isEmpty())
            current = result.tab
        }
        assertEquals(2L, current.navigation.lastShellSequence)
    }

    @Test fun `final CD authority can commit the exact tagged observation already delivered`() {
        val pending = TabNavigation.request(tab(), request, local("/next")).tab
        val issuer = Issuer(); val ingress = TerminalNavigationIngress(issuer, issuer)
        val path = AbsolutePath("/next"); val binding = ShellBinding.Local(local("/next"))
        val observation = CwdObservation(NativePosition(ownerFacts, 2, 7), AddressEvidence.Known(path, path, binding), 1)
        val observedToken = object : ObservationToken {}; issuer.observations[observedToken] = observation
        val seen = ingress.observed(pending, observedToken).tab
        assertEquals(pending.navigation.current, seen.navigation.current)
        val final = object : NavigationCommitToken {}
        val facts = NavigationCommitFacts(pending.id, request, ownerFacts, local("/next"),
            TerminalAvailability.Available(binding), pending.shell, observation, 0)
        issuer.commits[final] = facts.copy(lastObserved = observation.copy(operationId = 99))
        assertEquals(seen, ingress.confirmed(seen, final).tab)
        issuer.commits[final] = facts
        val committed = ingress.confirmed(seen, final).tab
        assertEquals(local("/next"), committed.navigation.current)
        assertNull(committed.navigation.pending)
        assertTrue(committed.selection.locations.isEmpty())
        assertEquals(ShellBoundary.BUSY, (committed.shell as ShellSessionState.Live).boundary)
        assertEquals(committed, ingress.confirmed(committed, final).tab)
        val newer = object : ObservationToken {}
        issuer.observations[newer] = observation.copy(at = NativePosition(ownerFacts, 3, 8))
        val advanced = ingress.observed(seen, newer).tab
        assertEquals(advanced, ingress.confirmed(advanced, final).tab)
    }

    @Test fun `changed physical mapping at the same address invalidates pending authority`() {
        val path = AbsolutePath("/storage"); val binding = ShellBinding.Local(local("/storage"))
        val before = CwdObservation(NativePosition(ownerFacts, 1, 1),
            AddressEvidence.Known(path, AbsolutePath("/physical-before"), binding))
        val initial = tab().copy(navigation = tab().navigation.copy(lastShellSequence = 1, lastObservedShell = before))
        val pending = TabNavigation.request(initial, request, local("/next")).tab
        val issuer = Issuer(); val token = object : ObservationToken {}
        issuer.observations[token] = CwdObservation(NativePosition(ownerFacts, 2, 2),
            AddressEvidence.Known(path, AbsolutePath("/physical-after"), binding))
        val result = TerminalNavigationIngress(issuer, issuer).observed(pending, token)
        assertEquals(initial.navigation.current, result.tab.navigation.current)
        assertEquals(initial.navigation.history, result.tab.navigation.history)
        assertNull(result.tab.navigation.pending)
        assertTrue(result.tab.selection.locations.isEmpty())
        assertTrue(result.effects.single() is NavigationEffect.CancelPending)
    }

    @Test fun `initial attach requires actual issuer and absent tab and never mints SAFE`() {
        val issuer = Issuer(); val token = object : InitialAttachmentToken {}; val lease = object : SessionLease {}
        val initial = tab(false); val path = AbsolutePath("/storage")
        val observation = CwdObservation(NativePosition(ownerFacts, 1, 1), AddressEvidence.Known(path, path, ShellBinding.Local(local("/storage"))))
        val fact = InitialAttachmentFacts(initial.id, lease, observation, ShellSessionState.Live(session, ShellBoundary.SAFE, ownerFacts))
        issuer.initial[token] = fact
        val ingress = TerminalNavigationIngress(issuer, issuer)
        val attached = ingress.attached(initial, token).tab
        assertEquals(ShellBoundary.BUSY, (attached.shell as ShellSessionState.Live).boundary)
        assertEquals(TerminalAvailability.Available(ShellBinding.Local(local("/storage"))), attached.terminal)
        assertEquals(initial, TerminalNavigationIngress(Issuer(), Issuer()).attached(initial, token).tab)
        assertEquals(attached, ingress.attached(attached, token).tab)
        assertEquals(initial.copy(shell = ShellSessionState.Disconnected(session, true)), ingress.attached(initial.copy(shell = ShellSessionState.Disconnected(session, true)), token).tab)
        issuer.initial.remove(token); assertEquals(initial, ingress.attached(initial, token).tab)
    }
    @Test fun `initial attach rejects pending retained mismatched id tab and mapping facts`() {
        val issuer = Issuer(); val token = object : InitialAttachmentToken {}; val lease = object : SessionLease {}; val initial = tab(false)
        val path = AbsolutePath("/storage")
        val observation = CwdObservation(NativePosition(ownerFacts, 1, 1), AddressEvidence.Known(path, path, ShellBinding.Local(local("/storage"))))
        val good = InitialAttachmentFacts(initial.id, lease, observation, ShellSessionState.Live(session, ShellBoundary.BUSY, ownerFacts))
        val ingress = TerminalNavigationIngress(issuer, issuer)
        for (bad in listOf(good.copy(tab = TabId("other")), good.copy(shell = good.shell.copy(id = SessionId("foreign"))),
            good.copy(observation = observation.copy(address = AddressEvidence.Known(path, path, ShellBinding.Local(local("/wrong"))))),
            good.copy(observation = observation.copy(at = observation.at.copy(owner = ownerFacts.copy(role = OwnerRole.RETAINED))), shell = good.shell.copy(owner = ownerFacts.copy(role = OwnerRole.RETAINED))))) {
            issuer.initial[token] = bad; assertEquals(initial, ingress.attached(initial, token).tab)
        }
        issuer.initial[token] = good
        val pending = TabNavigation.request(initial, request, local("/next")).tab
        assertEquals(pending, ingress.attached(pending, token).tab)
    }

}
