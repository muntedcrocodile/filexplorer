package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*

class SearchBehaviorTest {
    private fun <T> value(outcome: Outcome<T>): T = when (outcome) { is Outcome.Success -> outcome.value; is Outcome.Failed -> error(outcome.failure.message) }
    private class Fixture : AutoCloseable {
        val path = Files.createTempDirectory("filexplorer-search-")
        val disk = DiskFixture()
        val workspace: FileWorkspace = BackendFileWorkspace(BackendRegistry(listOf(disk)))
        val root get() = disk.location(path)
        fun file(name: String, bytes: ByteArray = name.toByteArray()): Location = disk.location(Files.write(path.resolve(name), bytes))
        fun directory(name: String) = disk.location(Files.createDirectory(path.resolve(name)))
        override fun close() { path.toFile().deleteRecursively() }
    }
    private data class Run(val summary: SearchSummary, val events: List<SearchEvent>) {
        val matches get() = events.filterIsInstance<SearchEvent.Match>().map { it.value }
        val issues get() = events.filterIsInstance<SearchEvent.Incomplete>().map { it.issue }
    }
    private suspend fun run(f: Fixture, request: SearchRequest = SearchRequest(f.root), workspace: FileWorkspace = f.workspace): Run {
        val events = mutableListOf<SearchEvent>()
        return Run(value(SearchService(workspace).search(request) { events += it }), events)
    }
    @Test fun rawNamesHiddenUnicodeGlobRegexAndAddressesAreExact() = runBlocking { Fixture().use { f ->
        val names = listOf(".hidden.txt", "raw\nname.txt", "β😀.txt", "literal[1].txt", "long-" + "x".repeat(180) + ".txt", "other.log")
        val locations = names.associateWith { f.file(it) }
        val glob = run(f, SearchRequest(f.root, NameQuery.Glob("*.txt")))
        assertTrue(glob.summary.complete); assertEquals(names.dropLast(1).toSet(), glob.matches.map { it.entry.rawName }.toSet())
        for (match in glob.matches) assertEquals(locations[match.entry.rawName], match.entry.location)
        assertEquals(setOf("literal[1].txt"), run(f, SearchRequest(f.root, NameQuery.Glob("literal\\[?\\].txt"))).matches.map { it.entry.rawName }.toSet())
        assertEquals(setOf("other.log"), run(f, SearchRequest(f.root, NameQuery.Regex("other\\.log"))).matches.map { it.entry.rawName }.toSet())
        assertTrue(run(f, SearchRequest(f.root, NameQuery.Regex("log"))).matches.isEmpty()) // whole raw name, not substring
        assertEquals(1, run(f, SearchRequest(f.root, NameQuery.Literal("\n"))).matches.size)
        assertEquals(0, f.disk.reads)
    } }
    @Test fun filenameRegexNeverWindowsOversizedNamesIntoFalseNoMatch() = runBlocking { Fixture().use { f ->
        val file = f.file("actual")
        f.disk.transform = { entry -> if (entry.location == file) entry.copy(rawName = "x".repeat(5000) + "needle") else entry }
        val result = run(f, SearchRequest(f.root, NameQuery.Regex(".*needle")))
        assertFalse(result.summary.complete); assertTrue(result.matches.isEmpty()); assertTrue(result.issues.any { it.code == SearchIssueCode.OVERSIZED_NAME })
        val accepted = run(f, SearchRequest(f.root, NameQuery.Regex(".*needle"), limits = SearchLimits(maxRawNameUnits = 6000)))
        assertTrue(accepted.summary.complete); assertEquals(file, accepted.matches.single().entry.location)
        assertTrue(SearchService(f.workspace).search(SearchRequest(f.root, NameQuery.Regex("(a)\\1"))) { } is Outcome.Failed)
        assertTrue(SearchService(f.workspace).search(SearchRequest(f.root, NameQuery.Regex("a{1000}"))) { } is Outcome.Failed)
    } }
    @Test fun traversalIgnoresNameFiltersForDirectoriesAndNeverFollowsLinkCycles() = runBlocking { Fixture().use { f ->
        val directory = f.directory("subdirectory")
        val child = f.disk.location(Files.write(f.disk.path(directory).resolve("found.txt"), "data".toByteArray()))
        Files.createSymbolicLink(f.path.resolve("cycle"), f.path)
        Files.write(f.path.resolve("archive.zip"), byteArrayOf(1, 2, 3))
        val result = run(f, SearchRequest(f.root, NameQuery.Glob("*.txt")))
        assertTrue(result.summary.complete); assertEquals(listOf(child), result.matches.map { it.entry.location }); assertEquals(2, result.summary.listedDirectories)
        assertEquals(0, f.disk.reads)
    } }
    @Test fun rawMetadataUnknownAndSyntheticPoliciesDoNotInventNumericMatches() = runBlocking { Fixture().use { f ->
        val known = f.file("known", ByteArray(17))
        val unknown = f.file("unknown", ByteArray(7))
        val synthetic = f.file("synthetic", ByteArray(23))
        f.disk.transform = { entry -> when (entry.location) {
            unknown -> entry.copy(metadata = entry.metadata.copy(sizeBytes = unknown(), owner = Metadata.Reported(Principal(null, "name only"))))
            synthetic -> entry.copy(metadata = entry.metadata.copy(sizeBytes = Metadata.Synthetic(23, "fixture emulated value")))
            else -> entry
        } }
        val default = run(f, SearchRequest(f.root, filters = MetadataFilters(minimumBytes = 10)))
        assertFalse(default.summary.complete); assertEquals(listOf(known), default.matches.map { it.entry.location })
        val explicit = run(f, SearchRequest(f.root, filters = MetadataFilters(minimumBytes = 10, unknown = UnknownFilter.INCLUDE_AS_UNKNOWN, synthetic = SyntheticFilter.USE_RAW_SYNTHETIC)))
        assertTrue(explicit.summary.complete); assertEquals(3, explicit.matches.size)
        assertTrue(FilterFact.UNKNOWN_INCLUDED in explicit.matches.single { it.entry.location == unknown }.filterFacts)
        assertTrue(FilterFact.SYNTHETIC_USED in explicit.matches.single { it.entry.location == synthetic }.filterFacts)
        val owner = run(f, SearchRequest(f.root, NameQuery.Literal("unknown"), MetadataFilters(ownerId = 42)))
        assertFalse(owner.summary.complete); assertTrue(owner.issues.any { it.code == SearchIssueCode.UNKNOWN_METADATA })
        val excluded = run(f, SearchRequest(f.root, filters = MetadataFilters(minimumBytes = 10, unknown = UnknownFilter.EXCLUDE)))
        assertTrue(excluded.summary.complete); assertEquals(listOf(known), excluded.matches.map { it.entry.location })
    } }
    @Test fun partialDeniedAndChangedListingsRemainExplicitlyIncomplete() = runBlocking { Fixture().use { f ->
        repeat(8) { f.file("file-$it") }
        f.disk.partialAfter = 2
        val partial = run(f)
        assertEquals(2, partial.matches.size); assertFalse(partial.summary.complete); assertTrue(partial.issues.any { it.failure?.code == FailureCode.DENIED })
        f.disk.incompleteSuccess = true
        assertFalse(run(f).summary.complete) // explicit Incomplete is retained even if provider returns Success
        f.disk.partialAfter = null
        val trailingFailure = object : FileWorkspace by f.workspace {
            override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
                f.workspace.list(location, emit); throw java.io.IOException("Injected trailing enumeration failure")
            }
        }
        assertFalse(run(f, workspace = trailingFailure).summary.complete)
        f.disk.denied += f.root
        assertFalse(run(f).summary.complete)
        f.disk.denied.clear()
        f.disk.afterList = { directory -> if (directory == f.root) Files.write(f.path.resolve("external"), byteArrayOf(1)) }
        assertTrue(run(f).issues.any { it.code == SearchIssueCode.CHANGED_SOURCE })
    } }
    @Test fun depthItemResultDirectoryPendingAndAddressBudgetsAreVisible() = runBlocking { Fixture().use { f ->
        val a = f.directory("a"); f.directory("b"); Files.write(f.disk.path(a).resolve("child"), byteArrayOf(1))
        for ((limits, expected) in listOf(
            SearchLimits(maxDepth = 0) to SearchIssueCode.DEPTH_LIMIT,
            SearchLimits(maxItems = 1) to SearchIssueCode.ITEM_LIMIT,
            SearchLimits(maxResults = 1) to SearchIssueCode.RESULT_LIMIT,
            SearchLimits(maxDirectories = 1) to SearchIssueCode.DIRECTORY_LIMIT,
            SearchLimits(maxPendingDirectories = 1) to SearchIssueCode.PENDING_LIMIT,
            SearchLimits(maxTrackedAddressUnits = 1) to SearchIssueCode.ADDRESS_MEMORY_LIMIT)) {
            val result = run(f, SearchRequest(f.root, limits = limits))
            assertFalse(result.summary.complete); assertTrue(result.issues.any { it.code == expected })
        }
    } }
    @Test fun backendParentBoundaryAndRepeatedDirectoryIdentityCannotEscapeTraversal() = runBlocking { Fixture().use { f ->
        val child = f.directory("child")
        val outside = object : FileWorkspace by f.workspace {
            override suspend fun parent(location: Location): Outcome<ParentNavigation> = Outcome.Success(ParentNavigation.Boundary(BoundaryKind.PROVIDER_GRANT, "Fixture boundary"))
        }
        val blocked = run(f, workspace = outside)
        assertFalse(blocked.summary.complete); assertTrue(blocked.matches.isEmpty()); assertTrue(blocked.issues.any { it.code == SearchIssueCode.OUTSIDE_BOUNDARY })
        val rootEvidence = f.disk.entry(f.root).evidence
        f.disk.transform = { entry -> if (entry.location == child) entry.copy(evidence = entry.evidence.copy(objectToken = rootEvidence.objectToken)) else entry }
        val repeated = run(f)
        assertFalse(repeated.summary.complete); assertEquals(1, repeated.summary.listedDirectories); assertTrue(repeated.issues.any { it.code == SearchIssueCode.REPEATED_DIRECTORY })
    } }
    @Test fun tenThousandDirectoryResultsStreamInOrderWithRealBackpressure() = runBlocking { Fixture().use { f ->
        repeat(10_000) { f.directory("directory-$it") }
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var matches = 0
        val observedOrder = mutableListOf<Location>()
        val limits = SearchLimits(maxDirectories = 10_001, maxPendingDirectories = 10_000, maxResults = 10_000, maxItems = 10_000)
        val result = async {
            SearchService(f.workspace).search(SearchRequest(f.root, limits = limits)) { event ->
                if (event is SearchEvent.Match) { matches++; observedOrder += event.value.entry.location; if (matches == 1) { entered.complete(Unit); release.await() } }
            }
        }
        withTimeout(10_000) { entered.await() }
        assertEquals(1, matches); assertTrue(f.disk.listedEntries <= 64)
        release.complete(Unit)
        val summary = value(withTimeout(30_000) { result.await() })
        assertTrue(summary.complete); assertEquals(10_000L, summary.matchedItems); assertEquals(10_001, summary.listedDirectories); assertEquals(10_000, matches)
        assertEquals(f.disk.listingOrder, observedOrder)
    } }
    @Test fun utf8Utf16BomAndCrossBufferLiteralFindsExactOffsetsWithoutWholeLines() = runBlocking { Fixture().use { f ->
        val body = "x".repeat(8190) + "β😀needle" + "tail".repeat(1000)
        val encodings = listOf("UTF-8" to byteArrayOf(), "UTF-8" to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
            "UTF-16LE" to byteArrayOf(0xFF.toByte(), 0xFE.toByte()), "UTF-16BE" to byteArrayOf(0xFE.toByte(), 0xFF.toByte()))
        for ((encoding, bom) in encodings) {
            val file = f.file("text", bom + body.toByteArray(java.nio.charset.Charset.forName(encoding)))
            f.disk.maxRead = 3
            val result = run(f, SearchRequest(f.root, NameQuery.Literal("text"), content = LiteralContentQuery("β😀needle")))
            assertTrue(result.summary.complete); val match = result.matches.single()
            assertEquals(file, match.entry.location); assertEquals(8190L, match.content!!.firstUtf16Offset)
            assertTrue(match.content.observedBytes > 0); assertEquals(match.entry.evidence.objectToken, match.content.verifiedSource.evidence.objectToken)
        }
    } }
    @Test fun noMatchRequiresEofAndActualBytesIgnoreFalselySmallMetadata() = runBlocking { Fixture().use { f ->
        val file = f.file("text", "x".repeat(10_000).toByteArray())
        f.disk.transform = { entry -> if (entry.location == file) entry.copy(metadata = entry.metadata.copy(sizeBytes = Metadata.Reported(1))) else entry }
        val budget = run(f, SearchRequest(f.root, content = LiteralContentQuery("missing", maxBytesPerFile = 100, maxTotalBytes = 100)))
        assertFalse(budget.summary.complete); assertTrue(budget.matches.isEmpty()); assertEquals(100L, budget.summary.observedContentBytes)
        assertTrue(budget.issues.any { it.code == SearchIssueCode.CONTENT_BUDGET })
        val complete = run(f, SearchRequest(f.root, content = LiteralContentQuery("missing", maxBytesPerFile = 10_001)))
        assertTrue(complete.summary.complete); assertTrue(complete.matches.isEmpty()); assertEquals(10_000L, complete.summary.observedContentBytes)
        val exact = run(f, SearchRequest(f.root, content = LiteralContentQuery("missing", maxBytesPerFile = 10_000)))
        assertFalse(exact.summary.complete) // exact cap is not proof of EOF
    } }
    @Test fun malformedEncodingBinaryAndChangedContentNeverBecomeCompleteNoMatch() = runBlocking { Fixture().use { f ->
        val location = f.file("invalid", byteArrayOf(0xC3.toByte(), 0x28))
        assertTrue(run(f, SearchRequest(f.root, content = LiteralContentQuery("needle"))).issues.any { it.code == SearchIssueCode.CONTENT_ENCODING })
        Files.write(f.disk.path(location), byteArrayOf(65, 0, 66))
        assertFalse(run(f, SearchRequest(f.root, content = LiteralContentQuery("needle"))).summary.complete)
        Files.write(f.disk.path(location), "original".toByteArray())
        var changed = false
        f.disk.beforeRead = { if (!changed) { changed = true; Files.write(f.disk.path(location), "needle changed".toByteArray()) } }
        val result = run(f, SearchRequest(f.root, content = LiteralContentQuery("needle")))
        assertFalse(result.summary.complete); assertTrue(result.matches.isEmpty()); assertTrue(result.issues.any { it.code == SearchIssueCode.CHANGED_SOURCE })
    } }
    @Test fun weakContentEvidenceRefusesBeforeReadAndStillAllowsNameObservations() = runBlocking { Fixture().use { f ->
        f.file("file", "needle".toByteArray()); f.disk.weak = true
        assertTrue(run(f).summary.complete)
        val content = run(f, SearchRequest(f.root, content = LiteralContentQuery("needle")))
        assertFalse(content.summary.complete); assertTrue(content.issues.any { it.code == SearchIssueCode.WEAK_CONTENT_EVIDENCE }); assertEquals(0, f.disk.reads)
    } }
    @Test fun remotePermissionAndTransferBudgetsAreExplicitAndKeepExactQualifiedAddresses() = runBlocking { Fixture().use { f ->
        val local = f.file("remote-file", "x".repeat(200).toByteArray())
        val endpoint = RemoteEndpoint(EndpointId("account-one"), RemoteProtocol.SFTP, "fixture.invalid", 22)
        val root = Location.Remote(endpoint, AbsolutePath("/scope")); val remote = Location.Remote(endpoint, AbsolutePath("/scope/remote-file"))
        val mapped = object : FileWorkspace by f.workspace {
            fun local(location: Location) = when (location) { root -> f.root; remote -> local; else -> error("Unexpected fixture handle") }
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = Outcome.Success(f.disk.entry(local(location)).copy(location = location))
            override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> = f.workspace.list(local(location)) { event ->
                emit(if (event is ListingEvent.Entries) ListingEvent.Entries(event.entries.map { it.copy(location = remote) }) else event)
            }
            override suspend fun parent(location: Location): Outcome<ParentNavigation> = Outcome.Success(ParentNavigation.Available(root))
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
                assertNotNull(expected); return f.workspace.openRead(local(location), expected, offsetBytes)
            }
        }
        val denied = run(f, SearchRequest(root, content = LiteralContentQuery("needle")), mapped)
        assertTrue(denied.issues.any { it.code == SearchIssueCode.CONTENT_PERMISSION }); assertEquals(0, f.disk.reads)
        val budget = run(f, SearchRequest(root, content = LiteralContentQuery("needle", permission = ContentPermission.AllowRemoteCost(40))), mapped)
        assertFalse(budget.summary.complete); assertEquals(40L, budget.summary.observedRemoteContentBytes); assertEquals(40L, budget.summary.observedContentBytes)
        Files.write(f.disk.path(local), "needle".toByteArray())
        val positive = run(f, SearchRequest(root, content = LiteralContentQuery("needle", permission = ContentPermission.AllowRemoteCost(100))), mapped)
        assertTrue(positive.summary.complete); assertEquals(remote, positive.matches.single().entry.location); assertEquals(6L, positive.summary.observedRemoteContentBytes)
    } }
    @Test fun immediateAndActiveCancellationPropagateWithoutFinishedOrReadLeaks() = runBlocking { Fixture().use { f ->
        f.file("content", "x".repeat(200_000).toByteArray())
        var events = 0
        val immediate = launch(start = CoroutineStart.LAZY) { SearchService(f.workspace).search(SearchRequest(f.root)) { events++ } }
        immediate.cancelAndJoin(); assertEquals(0, events)
        val entered = CompletableDeferred<Unit>(); var closed = false; var finished = false
        f.disk.beforeRead = { entered.complete(Unit); awaitCancellation() }; f.disk.afterReadClose = { closed = true }
        val active = launch { SearchService(f.workspace).search(SearchRequest(f.root, content = LiteralContentQuery("missing"))) { if (it is SearchEvent.Finished) finished = true } }
        withTimeout(10_000) { entered.await() }; active.cancelAndJoin()
        assertTrue(closed); assertFalse(finished)
    } }
    @Test fun callerFailuresAreNotConvertedIntoCompleteOrBackendFailures() = runBlocking { Fixture().use { f ->
        f.file("file")
        val sentinel = IllegalStateException("caller sentinel")
        try { SearchService(f.workspace).search(SearchRequest(f.root)) { if (it is SearchEvent.Match) throw sentinel }; fail("Caller failure must propagate") }
        catch (actual: IllegalStateException) { assertEquals(sentinel.message, actual.message) } // coroutine stacktrace recovery may copy the exception
    } }
    @Test fun hugeSingleLineStreamsToLateLiteralWithBoundedReadRequests() = runBlocking { Fixture().use { f ->
        val prefixBytes = 4 * 1024 * 1024
        val file = f.file("huge-line", ByteArray(prefixBytes) { 'x'.code.toByte() } + "needle".toByteArray())
        val result = run(f, SearchRequest(f.root, content = LiteralContentQuery("needle")))
        assertTrue(result.summary.complete); assertEquals(file, result.matches.single().entry.location)
        assertEquals(prefixBytes.toLong(), result.matches.single().content!!.firstUtf16Offset)
        assertTrue(f.disk.largestReadRequest <= 8192)
        assertEquals(prefixBytes + 6L, result.summary.observedContentBytes)
    } }
    @Test fun contentFileAndAggregateByteBudgetsAreIncompleteRatherThanNegativeMatches() = runBlocking { Fixture().use { f ->
        f.file("one", "xxxxxxxx".toByteArray()); f.file("two", "xxxxxxxx".toByteArray())
        val files = run(f, SearchRequest(f.root, content = LiteralContentQuery("missing"), limits = SearchLimits(maxContentFiles = 1)))
        assertFalse(files.summary.complete); assertEquals(1, files.summary.contentFiles)
        assertEquals(8L, files.summary.observedContentBytes); assertTrue(files.issues.any { it.code == SearchIssueCode.CONTENT_BUDGET })
        val bytes = run(f, SearchRequest(f.root, content = LiteralContentQuery("missing", maxBytesPerFile = 100, maxTotalBytes = 10)))
        assertFalse(bytes.summary.complete); assertEquals(10L, bytes.summary.observedContentBytes)
        assertTrue(bytes.issues.any { it.code == SearchIssueCode.CONTENT_BUDGET })
    } }
    @Test fun backendParentAliasNeedsPositiveIdentityProofWithoutRewritingRawAddresses() = runBlocking { Fixture().use { f ->
        val file = f.file("child")
        val spelledRoot = Location.Local(AbsolutePath(f.path.toString() + "/"))
        val result = run(f, SearchRequest(spelledRoot))
        assertTrue(result.summary.complete); assertEquals(listOf(file), result.matches.map { it.entry.location })
        val unrelated = Files.createDirectory(f.path.resolve("unrelated"))
        val wrong = object : FileWorkspace by f.workspace {
            override suspend fun parent(location: Location): Outcome<ParentNavigation> = Outcome.Success(ParentNavigation.Available(f.disk.location(unrelated)))
        }
        assertFalse(run(f, SearchRequest(spelledRoot), wrong).summary.complete)
    } }
}
