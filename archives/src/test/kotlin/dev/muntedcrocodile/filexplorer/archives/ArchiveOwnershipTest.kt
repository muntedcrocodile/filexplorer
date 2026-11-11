package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Gate the caller's actual return dispatch, after real IO and owner construction completed. */
internal class DeliveryDispatcher : CoroutineDispatcher() {
    private val queue = LinkedBlockingQueue<Runnable>()
    private val wake = Runnable {}
    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }
    fun next(): Runnable {
        while (true) {
            val event = queue.poll(5, TimeUnit.SECONDS) ?: error("Caller dispatch did not arrive")
            if (event !== wake) return event
        }
    }
    fun finish(job: Job) { while (!job.isCompleted) next().run() }
    fun untilEntered(entered: Deferred<Unit>) {
        val registration = entered.invokeOnCompletion { queue.put(wake) }
        try {
            while (!entered.isCompleted) (queue.poll(5, TimeUnit.SECONDS) ?: error("Read gate did not arrive")).run()
        } finally { registration.dispose() }
    }
}

class ArchiveOwnershipTest {
    private lateinit var root: Path
    private lateinit var cache: Path
    private val workspace = DiskWorkspace()
    @Before fun setup() {
        root = Files.createTempDirectory("archive-ownership")
        cache = Files.createDirectory(root.resolve("cache"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    }
    @After fun cleanup() { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    private suspend fun input(): SourceObject = workspace.source(Files.write(root.resolve("input"), "authorized bytes".toByteArray()))
    private suspend fun archive(): SourceObject {
        ArchiveCreator(workspace, cache).create(listOf(CreationSource("file", input())), ArchiveFormat.ZIP, "archive.zip", ArchiveConsent.EXPLICIT_STAGING).use { output ->
            val location = (output.source().location as Location.Local).navigationPath.value
            return workspace.source(Files.copy(Paths.get(location), root.resolve("archive.zip")))
        }
    }
    private suspend fun open(source: SourceObject) = ArchiveService(workspace, cache).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING)
    private suspend fun member(session: ArchiveSession): ArchiveMember {
        val members = mutableListOf<ArchiveMember>(); session.list { members.add(it) }; return members.single()
    }
    private fun ownedPaths(): Set<Path> = Files.list(cache).use { it.toList().toSet() }
    private fun assertAllRemainingQuotaSlotsAvailable(baseline: Int) {
        val acquired = mutableListOf<Path>()
        try {
            repeat(32 - baseline) { acquired.add(privateDirectory(cache)) }
            try { privateDirectory(cache); fail("Live-owner cap disappeared") } catch (e: ArchiveException) { assertEquals(ArchiveCode.LIMIT, e.code) }
        } finally { acquired.forEach(CacheQuota::remove) }
    }
    private suspend fun cancelledDelivery(baseline: Set<Path>, releaseAcquisition: suspend () -> Unit, acquire: suspend () -> AutoCloseable) = coroutineScope {
        val dispatcher = DeliveryDispatcher()
        var delivered = false
        var cancelled: CancellationException? = null
        val job = launch(dispatcher) {
            try { acquire().use { delivered = true } } catch (e: CancellationException) { cancelled = e; throw e }
        }
        dispatcher.next().run() // must return while the real acquisition is still gated
        releaseAcquisition() // only now can IO complete and queue return delivery
        val returnDelivery = dispatcher.next() // IO has completed; hold result before delivery
        assertEquals(baseline.size + 1, ownedPaths().size)
        val reason = CancellationException("Controlled discarded owner")
        job.cancel(reason)
        returnDelivery.run()
        dispatcher.finish(job)
        assertFalse(delivered)
        assertEquals(reason.message, cancelled?.message)
        assertTrue(generateSequence(cancelled as Throwable?) { it.cause }.any { it === reason })
        assertEquals(baseline, ownedPaths())
        assertAllRemainingQuotaSlotsAvailable(baseline.size)
    }
    @Test fun cancelledOpenReturnReleasesSnapshotAndQuota() = runBlocking<Unit> {
        val source = archive()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val blocked = blockedReads(entered, release)
        cancelledDelivery(emptySet(), releaseAcquisition = { withTimeout(5000) { entered.await() }; release.complete(Unit) }) {
            ArchiveService(blocked, cache).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING)
        }
        open(source).use { assertEquals("file", member(it).location.memberPath) }
        assertTrue(ownedPaths().isEmpty())
    }
    @Test fun cancelledMaterializeReturnReleasesOutputButKeepsSession() = runBlocking<Unit> {
        open(archive()).use { session ->
            val member = member(session)
            val baseline = ownedPaths()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            // The actual listing callback holds the same mutex materialize needs. This
            // forces the first caller dispatch to suspend even if private IO is instant.
            val listing = launch(start = CoroutineStart.UNDISPATCHED) {
                session.list { entered.complete(Unit); release.await() }
            }
            entered.await()
            cancelledDelivery(baseline, releaseAcquisition = { release.complete(Unit); listing.join() }) { session.materialize(member) }
            session.materialize(member).use { assertNotNull(it.source().expected.objectToken) }
            assertEquals(baseline, ownedPaths())
        }
    }
    @Test fun cancelledCreateReturnReleasesCompletedOutputAndQuota() = runBlocking<Unit> {
        val source = input()
        val create: suspend () -> PrivateArchiveOutput = { ArchiveCreator(workspace, cache).create(listOf(CreationSource("file", source)), ArchiveFormat.ZIP, "output.zip", ArchiveConsent.EXPLICIT_STAGING) }
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val blocked = blockedReads(entered, release)
        cancelledDelivery(emptySet(), releaseAcquisition = { withTimeout(5000) { entered.await() }; release.complete(Unit) }) {
            ArchiveCreator(blocked, cache).create(listOf(CreationSource("file", source)), ArchiveFormat.ZIP, "output.zip", ArchiveConsent.EXPLICIT_STAGING)
        }
        create().use { assertNotNull(it.source().expected.revisionToken) }
        assertTrue(ownedPaths().isEmpty())
    }
    private suspend fun outer(): SourceObject {
        val inner = archive()
        ArchiveCreator(workspace, cache).create(listOf(CreationSource("inner.zip", inner)), ArchiveFormat.TAR, "outer.tar", ArchiveConsent.EXPLICIT_STAGING).use { output ->
            return workspace.source(Files.copy(Paths.get((output.source().location as Location.Local).navigationPath.value), root.resolve("outer.tar")))
        }
    }
    @Test fun cancelledNestedChildReturnReleasesChildAndIntermediate() = runBlocking<Unit> {
        val source = outer()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val blocked = blockedReads(entered, release)
        val selective = object : FileWorkspace by workspace {
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> =
                if (location is Location.Local && location.navigationPath.value.endsWith("/nested.container")) blocked.openRead(location, expected, offsetBytes)
                else workspace.openRead(location, expected, offsetBytes)
        }
        ArchiveService(selective, cache).open(source.location, source.expected, ArchiveFormat.TAR, ArchiveConsent.EXPLICIT_STAGING).use { session ->
            val baseline = ownedPaths(); val member = member(session)
            val dispatcher = DeliveryDispatcher()
            var delivered = false
            val job = launch(dispatcher) { session.openNested(member, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING).use { delivered = true } }
            dispatcher.untilEntered(entered) // run through materialize; child read now suspended
            release.complete(Unit)
            val childReturn = dispatcher.next() // child completed, held before delivery
            assertEquals(baseline.size + 2, ownedPaths().size)
            job.cancel(); childReturn.run(); dispatcher.finish(job)
            assertFalse(delivered); assertEquals(baseline, ownedPaths())
            assertAllRemainingQuotaSlotsAvailable(baseline.size)
            session.openNested(member, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING).use { assertEquals("file", member(it).location.memberPath) }
        }
    }
    @Test fun nestedIntermediateCleanupFailureAlsoClosesAlreadyOpenedChild() = runBlocking<Unit> {
        val source = outer()
        var intermediate: Path? = null
        var inspections = 0
        val hostile = object : FileWorkspace by workspace {
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> {
                val result = workspace.inspect(location)
                if (location is Location.Local && location.navigationPath.value.endsWith("/nested.container") && ++inspections == 2) {
                    intermediate = Paths.get(location.navigationPath.value).parent
                    Files.createDirectory(intermediate!!.resolve("unexpected"))
                    Files.write(intermediate!!.resolve("unexpected/keep"), byteArrayOf(1))
                }
                return result
            }
        }
        ArchiveService(hostile, cache).open(source.location, source.expected, ArchiveFormat.TAR, ArchiveConsent.EXPLICIT_STAGING).use { session ->
            val baseline = ownedPaths()
            try { session.openNested(member(session), ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING); fail("Cleanup failure hidden") } catch (e: ArchiveException) { assertEquals(ArchiveCode.UNSUPPORTED, e.code) }
            // Child snapshot is gone. Only the explicitly retained failed-cleanup output remains.
            assertEquals(baseline + setOf(intermediate!!), ownedPaths())
            Files.delete(intermediate!!.resolve("unexpected/keep")); Files.delete(intermediate!!.resolve("unexpected"))
            CacheQuota.remove(intermediate!!)
            assertEquals(baseline, ownedPaths())
        }
        assertTrue(ownedPaths().isEmpty())
    }
    private fun blockedReads(entered: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) = object : FileWorkspace by workspace {
        override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
            val reader = (workspace.openRead(location, expected, offsetBytes) as Outcome.Success).value
            return Outcome.Success(object : ContentReader {
                private var first = true
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (first) { first = false; entered.complete(Unit); release.await() }
                    return reader.read(buffer, offset, length)
                }
                override fun close() = reader.close()
            })
        }
    }
    @Test fun creatorFreezesAuthorizedInputsAndPasswordBeforeSuspendingSourceRead() = runBlocking<Unit> {
        val original = input()
        val replacement = workspace.source(Files.write(root.resolve("replacement"), "unauthorized".toByteArray()))
        val inputs = mutableListOf(CreationSource("authorized", original))
        val pass = "original-password".toCharArray()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val pending = async { ArchiveCreator(blockedReads(entered, release), cache, ArchiveLimits(entries = 1)).create(inputs, ArchiveFormat.ZIP, "output.zip", ArchiveConsent.EXPLICIT_STAGING, pass) }
        entered.await()
        inputs[0] = CreationSource("../unsafe", replacement)
        repeat(3) { inputs.add(CreationSource("extra$it", replacement)) }
        pass.fill('x'); release.complete(Unit)
        pending.await().use { output ->
            val source = output.source()
            ArchiveService(workspace, cache).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING, "original-password".toCharArray()).use { session ->
                val member = member(session); assertEquals("authorized", member.location.memberPath)
                session.materialize(member).use { materialized ->
                    assertEquals("authorized bytes", Files.readString(Paths.get((materialized.source().location as Location.Local).navigationPath.value)))
                }
            }
        }
        assertTrue(pass.all { it == 'x' }) // owned copies were wiped, caller storage was not
    }
    @Test fun openOwnsPasswordBeforeStagingReadSuspends() = runBlocking<Unit> {
        val original = input()
        ArchiveCreator(workspace, cache).create(listOf(CreationSource("file", original)), ArchiveFormat.ZIP, "encrypted.zip", ArchiveConsent.EXPLICIT_STAGING, "original-password".toCharArray()).use { output ->
            val source = output.source(); val pass = "original-password".toCharArray()
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            val pending = async { ArchiveService(blockedReads(entered, release), cache).open(source.location, source.expected, ArchiveFormat.ZIP, ArchiveConsent.EXPLICIT_STAGING, pass) }
            entered.await(); pass.fill('x'); release.complete(Unit)
            pending.await().use { session -> session.materialize(member(session)).close() }
            assertTrue(pass.all { it == 'x' })
        }
    }
}
