package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.nio.channels.FileChannel
import java.nio.file.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.SecretKey

/** Stage3 SOURCE/COMPILE checkpoint. Live execution requires a separately assigned original
 * cd9 window AND the additional explicit opt-in below. No Android Local/SQLite/UI proof.
 * Default production RuntimeRemotes gate is unchanged; only this test opts in.
 */
class RuntimeOwnedOperationsFixtureTest {
    companion object {
        private val retained = CopyOnWriteArrayList<Fixture>()
        private val golden = "FileXplorer protocol fixture v1\n".toByteArray(Charsets.UTF_8)
        private val edited = "Explicit private immutable editor input β\n".toByteArray(Charsets.UTF_8)
    }
    private class Fixture(val state: Path, val protocol: RemoteProtocol) {
        val privateRoot = Files.createTempDirectory("runtime-owned-operations-")
        val disk = DiskBackend() // UNCHANGED strong host backend; never an observed Local source.
        val engines = ArrayList<DurableJobEngine>()
        val notes = ArrayList<String>()
        val inputs = ArrayList<Pair<Path, ByteArray>>()
        var store: Connections? = null
        var remotes: RuntimeRemotes? = null
        var primaryFailure: Throwable? = null // Also holds any early retained-owner marker.
        lateinit var registry: BackendRegistry
        lateinit var files: FileWorkspace
        lateinit var engine: DurableJobEngine
        lateinit var profile: SavedConnection
        lateinit var root: Location.Remote
        var route: RemoteRouteHandle? = null
        val snapshots = ArrayList<JobSnapshot>()
        val cases = ArrayList<Pair<Path, Set<String>>>()
        val kind get() = when(protocol) {
            RemoteProtocol.SFTP -> ObservedPathInterpretation.SFTP_PATH_RESOLUTION
            RemoteProtocol.SMB3 -> ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE
            else -> ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION
        }
        val diskRoot get() = state.resolve("data/" + when(protocol) { RemoteProtocol.SFTP -> "sftp-only"; RemoteProtocol.SMB3 -> "smb"; else -> "webdav" })
    }
    private fun <T> Outcome<T>.ok(): T = when(this) { is Outcome.Success -> value; is Outcome.Failed -> throw AssertionError("Actual operation refused: ${failure.code}") }
    private fun <T> ConnectionResult<T>.ok(): T = when(this) { is ConnectionResult.Success -> value; is ConnectionResult.Failed -> throw AssertionError("Actual connection refused: $code") }
    private fun sha(bytes: ByteArray) = Digest(ChecksumAlgorithm.SHA256, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
    private fun names(directory: Path): Set<String> = Files.newDirectoryStream(directory).use { it.map { p -> p.fileName.toString() }.toSet() }
    private fun setupCase(f: Fixture, operation: String): Pair<Path, String> {
        val name = ".stage3-$operation-${UUID.randomUUID()}"
        return Files.createDirectory(f.diskRoot.resolve(name)) to name
    }
    private fun caseLocation(f: Fixture, name: String) = f.root.copy(path = AbsolutePath(f.root.path.value.trimEnd('/') + "/" + name + if(f.protocol == RemoteProtocol.HTTPS_WEBDAV) "/" else ""))
    private suspend fun list(f: Fixture, location: Location): List<DirectoryEntry> {
        val entries = ArrayList<DirectoryEntry>(); var complete = false
        f.files.list(location) { event -> when(event) {
            is ListingEvent.Entries -> { require(entries.size + event.entries.size <= 10000); entries += event.entries }
            is ListingEvent.Incomplete -> throw AssertionError("Actual listing incomplete: ${event.failure.code}")
            is ListingEvent.Totals -> complete = true
        } }.ok()
        check(complete) { "Actual fixture listing did not establish completion" }
        return entries
    }
    private suspend fun chosenParent(f: Fixture, location: Location): ObservedPathDirectory {
        list(f, location) // Explicit complete preview BEFORE freezing this request's authority.
        return f.files.inspect(location).ok().let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
    }
    private fun consent(f: Fixture, sources: List<ObservedPathSource>, parent: ObservedPathDirectory) =
        ObservedPathConsent(sources.toList(), parent, Instant.now(), ObservedPathLimits(1, 1024 * 1024, 10000), f.kind)
    private suspend fun source(f: Fixture, location: Location): ObservedPathSource = f.files.inspect(location).ok().let {
        ObservedPathSource(it.location, PathObservation.from(it), f.kind)
    }
    private suspend fun openEngine(f: Fixture) {
        val actual = DurableJobEngine.open(f.registry, FileJobJournal(f.privateRoot.resolve("journal")), JobPolicy(),
            onOwnerOpened = { f.engines += it; f.engine = it })
        assertSame(f.engine, actual)
        f.files = BackendFileWorkspace(f.registry, actual)
    }
    private suspend fun prepare(f: Fixture) {
        val keys = object : CredentialKeys {
            override fun create(id: String): SecretKey = error("No implicit saved credential key")
            override fun existing(id: String): SecretKey = error("No implicit saved credential key")
        }
        val store = Connections.open(f.privateRoot.resolve("connections"), keys).ok(); f.store = store
        val spec = ConnectionSpec(f.protocol, if(f.protocol == RemoteProtocol.HTTPS_WEBDAV) "localhost" else "127.0.0.1",
            when(f.protocol) { RemoteProtocol.SFTP -> 22223; RemoteProtocol.SMB3 -> 24445; else -> 24443 },
            share = if(f.protocol == RemoteProtocol.SMB3) "files" else null, authentication = Authentication.PASSWORD,
            sshPins = if(f.protocol == RemoteProtocol.SFTP) listOf(Files.readString(f.state.resolve("trust/sftp-only-host.pub"))) else emptyList(),
            privateCa = if(f.protocol == RemoteProtocol.HTTPS_WEBDAV) Files.readAllBytes(f.state.resolve("trust/ca.crt")) else null)
        val saved = store.create(spec, TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
        val password = Files.readString(f.state.resolve("secrets/password")).trim().toCharArray()
        try { ConnectionCredentials("fixture", password, if(f.protocol == RemoteProtocol.SMB3) "FIXTURE" else "").use {
            f.profile = store.replaceCredentials(saved.id, saved.revision, it, remember = false).ok()
        } } finally { password.fill('\u0000') }
        val remotes = RuntimeRemotes(store, ownedMutationRouting = true); f.remotes = remotes
        f.route = remotes.connect(f.profile.context).ok()
        val endpoint = RemoteEndpoint(f.profile.context.endpointId, f.protocol, spec.host, spec.port, spec.share)
        f.root = Location.Remote(endpoint, AbsolutePath(if(f.protocol == RemoteProtocol.SFTP) "/data" else "/"))
        assertEquals(RemoteRoutePhase.ACTIVE, remotes.states.value.getValue(f.route!!).phase)
        f.registry = BackendRegistry(listOf(f.disk) + remotes.backends)
        openEngine(f)
    }
    private suspend fun terminal(f: Fixture, request: OperationRequest): JobSnapshot = coroutineScope {
        val frozen = request.freezeObservedPath()
        val id = f.files.submit(frozen).ok() // Actual ID exists only AFTER durable admission.
        val final = CompletableDeferred<JobSnapshot>()
        val observer = launch {
            f.files.observeJob(id) { snapshot ->
                assertEquals(id, snapshot.id); assertEquals(frozen, snapshot.request)
                if(snapshot.state !in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING)) final.complete(snapshot)
            }.ok()
        }
        try { withTimeout(30000) { final.await() }.also {
            assertEquals(it, f.files.jobs().ok().single { job -> job.id == id }); f.snapshots += it
        } } finally { observer.cancelAndJoin() } // Does NOT cancel/control/resubmit the actual job.
    }
    private suspend fun demonstratedSmbAttention(f: Fixture, job: JobSnapshot, outputDisk: Path): Boolean {
        if(f.protocol != RemoteProtocol.SMB3 || job.state != JobState.NEEDS_ATTENTION) return false
        val request = job.request; val item = job.items.single(); val choice = request.observedPathConsent()!!
        val failures = job.failures + item.failures
        if(failures.none { it.code in setOf(FailureCode.CHANGED, FailureCode.AMBIGUOUS_OUTCOME, FailureCode.UNSUPPORTED) }) return false
        val mismatches = ArrayList<Failure>()
        val demonstrated = ArrayList<String>()
        for(original in choice.sources) {
            val now = f.files.inspect(original.location).ok()
            val mismatch = if(request is OperationRequest.ReplaceContent) observedWriteResultMismatch(now, original)
                else observedPathMismatch(now, original, afterRead = true)
            mismatch?.let { mismatches += it; demonstrated += if(request is OperationRequest.ReplaceContent) "original-target-own-write-invariants" else "original-source-full-after-read" }
        }
        // A post-write observation is useful only when an actual completed write receipt
        // exists, not a pre-truncate capture whose size/mtime we intentionally changed.
        val result = item.observedPathResult
        if(result != null && ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE in result.checks) result.actual?.let { original ->
            observedPathMismatch(f.files.inspect(original.location).ok(), original, afterRead = true)?.let { mismatches += it; demonstrated += "recorded-final-output-after-read" }
        }
        val exists = Files.exists(outputDisk, LinkOption.NOFOLLOW_LINKS)
        val attempts = f.remotes!!.states.value.values.flatMap { it.attempts }
        if(!exists && attempts.none { it.actual != null }) choice.parent?.let { original ->
            val now = f.files.inspect(original.location).ok()
            observedPathMismatch(now, ObservedPathSource(original.location, original.expected), afterRead = true)?.let { mismatches += it; demonstrated += "pre-effect-original-parent" }
        }
        if(mismatches.isEmpty()) return false
        // An unrelated unsupported port is not excused by a later changed observation.
        if(failures.none { failed -> mismatches.any { it.code == failed.code } || failed.code == FailureCode.AMBIGUOUS_OUTCOME }) return false
        if(exists) {
            val actual = item.destination ?: return false
            if(attempts.none { it.operationId == "${job.id.value}:${item.id.value}" && it.actual == actual }) return false
        }
        assertFalse(item.checkpoint?.sourceDeletionConfirmed == true)
        f.notes += "ATTENTION protocol=SMB3 job=${job.id.value} codes=${failures.map { it.code }.distinct()} demonstratedFullFactMismatch=$demonstrated completionClaim=false"
        return true
    }
    private suspend fun verify(f: Fixture, job: JobSnapshot, expected: ByteArray, caseDir: Path, rawName: String): Boolean {
        val output = caseDir.resolve(rawName)
        assertEquals(job.request, f.files.jobs().ok().single { it.id == job.id }.request)
        if(job.state != JobState.COMPLETED) {
            if(!demonstratedSmbAttention(f, job, output)) throw AssertionError("Unexpected actual job outcome: ${job.state}; codes=${(job.failures + job.items.flatMap { it.failures }).map { it.code }.distinct()}")
            val expectedNames = if(Files.exists(output, LinkOption.NOFOLLOW_LINKS)) setOf(rawName) else emptySet()
            assertEquals(expectedNames, names(caseDir)); f.cases += caseDir to expectedNames
            return false // Stop this adapter's dependent effects; never refresh/resubmit.
        }
        val item = job.items.single(); assertEquals(ItemState.COMPLETED, item.state)
        val result = item.observedPathResult ?: throw AssertionError("Actual job omitted observed result")
        val verification = result.verification ?: throw AssertionError("Actual completed job omitted readback SHA")
        assertEquals(sha(expected), verification.digest); assertEquals(expected.size.toLong(), verification.readBackBytes)
        assertEquals(item.destination, verification.destination.location)
        assertEquals(result.actual!!.location, verification.destination.location); assertEquals(rawName, result.actual!!.expected.rawName)
        assertEquals(f.kind, result.actual!!.interpretation); assertEquals(ObservedPathDurability.NOT_CONFIRMED, result.durability)
        assertTrue(ObservedPathCheck.DESTINATION_SHA256_READ_BACK in result.checks); assertFalse(item.checkpoint?.sourceDeletionConfirmed == true)
        val required = when(f.protocol) {
            RemoteProtocol.SFTP -> setOf(ObservedPathCheck.SFTP_PATH_RESOLUTION_ACCEPTED, ObservedPathCheck.SFTP_REQUEST_PATH_ATTRIBUTION,
                ObservedPathCheck.SFTP_OPEN_HANDLE_REGULAR_FILE_CHECKED)
            RemoteProtocol.SMB3 -> setOf(ObservedPathCheck.SMB_NON_REPARSE_DISK_FILE_CHECKED)
            RemoteProtocol.HTTPS_WEBDAV -> setOf(ObservedPathCheck.DAV_NON_COLLECTION_REPRESENTATION_CHECKED, ObservedPathCheck.SINGLE_REQUEST_CONDITIONAL_CREATE)
        }
        assertTrue("Actual protocol eligibility checks missing from final job result", result.checks.containsAll(required))
        assertEquals(f.profile.context.endpointId, (verification.destination.location as Location.Remote).endpoint.id)
        assertTrue("Actual output bytes differ", expected.contentEquals(Files.readAllBytes(output))); assertEquals(setOf(rawName), names(caseDir))
        if(f.protocol == RemoteProtocol.HTTPS_WEBDAV) assertEquals(expected.size.toLong(), result.streamedBodyBytesWritten) else assertNull(result.streamedBodyBytesWritten)
        f.cases += caseDir to setOf(rawName)
        f.notes += "COMPLETED protocol=${f.protocol} job=${job.id.value} bytes=${expected.size} sha=${verification.digest.hex} exactNamespace=true durability=NOT_CONFIRMED"
        return true
    }
    private suspend fun jobs(f: Fixture) {
        val (createDisk, createName) = setupCase(f, "create")
        val createParent = chosenParent(f, caseLocation(f, createName))
        val create = OperationRequest.Create(createParent.location, "empty β.txt", CreationKind.EMPTY_FILE,
            observedPath = consent(f, emptyList(), createParent)).freezeObservedPath()
        if(!verify(f, terminal(f, create), byteArrayOf(), createDisk, "empty β.txt")) return

        val (copyDisk, copyName) = setupCase(f, "copy")
        val original = list(f, f.root).single { it.rawName == "hello.txt" }.let { ObservedPathSource(it.location, PathObservation.from(it), f.kind) }
        val copyParent = chosenParent(f, caseLocation(f, copyName))
        val copy = OperationRequest.Copy(listOf(SourceObject(original.location, original.expected.evidence)), copyParent.location,
            TransferOptions(CopyVerification.SHA256_READ_BACK, preserveModificationTime = false, preservePosixMode = false),
            observedPath = consent(f, listOf(original), copyParent)).freezeObservedPath()
        if(!verify(f, terminal(f, copy), golden, copyDisk, original.expected.rawName)) return
        assertTrue("Original source bytes changed", golden.contentEquals(Files.readAllBytes(f.diskRoot.resolve("hello.txt"))))
        if(f.protocol == RemoteProtocol.HTTPS_WEBDAV) return // No destructive DAV replacement authority.

        val (replaceDisk, replaceName) = setupCase(f, "replace")
        val targetPath = Files.write(replaceDisk.resolve("target.txt"), "original owned target\n".toByteArray())
        val parent = chosenParent(f, caseLocation(f, replaceName))
        val target = list(f, parent.location).single { it.rawName == targetPath.fileName.toString() }.let { ObservedPathSource(it.location, PathObservation.from(it), f.kind) }
        val input = f.privateRoot.resolve("immutable-editor-input")
        FileChannel.open(input, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { fd ->
            val bytes = java.nio.ByteBuffer.wrap(edited); while(bytes.hasRemaining()) check(fd.write(bytes) > 0); fd.force(true)
        }
        Files.setPosixFilePermissions(input, java.nio.file.attribute.PosixFilePermissions.fromString("r--------"))
        FileChannel.open(f.privateRoot, StandardOpenOption.READ).use { it.force(true) }
        f.inputs += input to edited.copyOf()
        val inputLocation = f.disk.location(input); val before = f.files.inspect(inputLocation).ok().evidence
        val replace = OperationRequest.ReplaceContent(SourceObject(target.location, target.expected.evidence), inputLocation, requireAtomic = false,
            observedPath = consent(f, listOf(target), parent)).freezeObservedPath()
        verify(f, terminal(f, replace), edited, replaceDisk, "target.txt")
        assertEquals(before, f.files.inspect(inputLocation).ok().evidence); assertTrue("Private input bytes changed", edited.contentEquals(Files.readAllBytes(input)))
    }
    private suspend fun reconstruct(f: Fixture) {
        val expected = f.snapshots.toList()
        f.engine.shutdown(); val closed = f.engine.inspectOwnerCustody(1000).ok()
        assertTrue(closed.quiescent); assertTrue(closed.journalCloseConfirmed)
        val byteSnapshots = f.cases.associate { (path, _) -> path to names(path).associateWith { Files.readAllBytes(path.resolve(it)) } }
        openEngine(f) // Same real journal/registry/actual route; no new request or inferred consent.
        val restored = f.files.jobs().ok()
        assertEquals(expected.map { it.id }, restored.map { it.id })
        for(before in expected) {
            val after = restored.single { it.id == before.id }
            assertEquals(before.request, after.request); assertEquals(before.state, after.state); assertEquals(before.items, after.items)
        }
        f.engine.shutdown()
        val reopenedClosed = f.engine.inspectOwnerCustody(1000).ok()
        assertTrue(reopenedClosed.quiescent); assertTrue(reopenedClosed.journalCloseConfirmed)
        for((path, contents) in byteSnapshots) {
            assertEquals(contents.keys, names(path)); for((name, bytes) in contents) assertTrue("Reopened namespace bytes changed", bytes.contentEquals(Files.readAllBytes(path.resolve(name))))
        }
        f.notes += "REOPEN sameJournal=true jobs=${expected.size} exactRequestsAndResults=true noResubmit=true"
    }
    private suspend fun close(f: Fixture): Throwable? = withContext(NonCancellable) {
        var problem: Throwable? = null; var hold = false
        for(engine in f.engines.asReversed()) try {
            engine.shutdown(); val custody = engine.inspectOwnerCustody(1000).ok()
            if(!custody.quiescent || !custody.journalCloseConfirmed) { hold = true; problem = AssertionError("Actual job owner remains unclosed") }
        } catch(error: Throwable) { hold = true; if(problem == null) problem = error }
        val remotes = f.remotes
        val attempts = remotes?.states?.value?.values?.any { it.attempts.isNotEmpty() } == true
        if(remotes != null) {
            try { remotes.shutdown() } catch(error: RemoteRouteException) {
                hold = true
                if(!attempts && problem == null) problem = error
            }
            // This inspects original retained holders without choosing/reconnecting a route.
            // Empty owned IO says NOTHING about legacy root/list/strong/stage client safety.
            for(port in remotes.backends) {
                when(val io = (port as OwnedIoInspection).inspectOwnedIo(1000)) {
                    is Outcome.Failed -> { hold = true; if(problem == null) problem = AssertionError("Actual IO custody inspection failed") }
                    is Outcome.Success -> if(io.value.truncated || io.value.entries.isNotEmpty()) {
                        hold = true; if(problem == null) problem = AssertionError("Actual remote IO remains retained")
                    }
                }
            }
            val states = remotes.states.value
            if(states.isNotEmpty()) {
                hold = true
                if(attempts && states.values.any { it.phase != RemoteRoutePhase.CLOSED_HELD } && problem == null)
                    problem = AssertionError("Unexpected route retirement phase")
                f.notes += "ROUTE_OWNER held=true phases=${states.values.map { it.phase }.distinct()} attemptsRetained=$attempts noGlobalCloseClaim=true"
            } else if(attempts && problem == null) problem = AssertionError("Mutation attempt custody silently disappeared")
        }
        f.store?.let { store ->
            try {
                store.close()
                if(hold && problem == null) problem = AssertionError("Connections released despite retained actual route")
            } catch(error: ConnectionException) {
                val expectedConflict = hold && error.code == ConnectionCode.CONFLICT
                hold = true
                if(!expectedConflict && problem == null) problem = error
                f.notes += "CONNECTIONS held=true code=${error.code} privateRootRetained=true"
            }
        }
        for((input, expected) in f.inputs) try {
            if(!Files.isRegularFile(input, LinkOption.NOFOLLOW_LINKS) || !Files.readAllBytes(input).contentEquals(expected)) {
                hold = true; if(problem == null) problem = AssertionError("Immutable private input changed or disappeared")
            }
        } catch(error: Exception) { hold = true; if(problem == null) problem = error }
        // Keep entire concrete owner graph/private journal and immutable inputs on held M0
        // claims, even when every actual job completed. This is not a job failure/adoption.
        if(hold || problem != null || f.primaryFailure != null) retained.addIfAbsent(f)
        else try { Files.walk(f.privateRoot).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
            catch(error: Exception) { retained.addIfAbsent(f); problem = error }
        problem
    }
    private suspend fun run(protocol: RemoteProtocol) {
        Assume.assumeTrue("Separate Stage3 live assignment required", System.getenv("FILEXPLORER_OWNED_OPERATIONS_STAGE3") == "explicit-assigned")
        val supplied = System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Original owned fixture state required", !supplied.isNullOrEmpty())
        val state = Paths.get(supplied!!)
        require(state == Paths.get("/work/filexplorer-a/test-fixtures/protocols/.state"))
        require(Files.isRegularFile(state.resolve("initialized"), LinkOption.NOFOLLOW_LINKS))
        val f = Fixture(state, protocol); var primary: Throwable? = null
        try { prepare(f); jobs(f); reconstruct(f) }
        catch(error: Throwable) { primary = error; f.primaryFailure = error; f.notes += "STOP class=${error.javaClass.simpleName} noRefreshOrFallback=true"; throw error }
        finally {
            var cleanup = try { close(f) } catch(error: Throwable) { retained.addIfAbsent(f); error }
            try { Files.write(Paths.get("/tmp/filexplorer-stage3-${protocol.name.lowercase()}-result.txt"), f.notes) }
            catch(error: Exception) { retained.addIfAbsent(f); if(cleanup == null) cleanup = error }
            if(cleanup != null) { if(primary == null) throw cleanup else primary.addSuppressed(IllegalStateException("Actual owner retained; no cleanup acknowledgement")) }
        }
    }
    @Test fun actualSftpRouteJournalCreateCopyReplace() = runBlocking { run(RemoteProtocol.SFTP) }
    @Test fun actualSmbRouteJournalCreateCopyReplaceOrDemonstratedAttention() = runBlocking { run(RemoteProtocol.SMB3) }
    @Test fun actualDavRouteJournalCreateAndCopyOnly() = runBlocking { run(RemoteProtocol.HTTPS_WEBDAV) }
}
