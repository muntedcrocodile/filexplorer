// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ThumbnailPipelineTest {
    @get:Rule val tmp = TemporaryFolder()

    private val codec = FakeCodec()
    private val memory = MemoryThumbCache(1_000_000, codec::byteCount)
    private val disk by lazy { DiskThumbCache(File(tmp.root, "thumbs"), 1_000_000, codec, blockBytes = 1) }

    private fun TestScope.pipeline(
        vararg sources: ThumbnailSource,
        parallelism: Int = 3,
        mem: MemoryThumbCache = memory,
        // Not backgroundScope: advanceUntilIdle() ignores background-only work.
        scope: CoroutineScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
    ) = ThumbnailPipeline(mem, disk, scope, parallelism).also { p -> sources.forEach(p::register) }

    private fun ready(state: ThumbState) = (state as ThumbState.Ready).bitmap

    @Test fun nonRegularEntriesAreIconsWithoutAskingAnySource() = runTest {
        val source = FakeSource(accepts = { true })
        val p = pipeline(source)
        val expected = mapOf(
            EntryType.DIRECTORY to ThumbnailPipeline.FOLDER,
            EntryType.SYMLINK to ThumbnailPipeline.LINK,
            EntryType.FIFO to ThumbnailPipeline.SPECIAL_FILE,
            EntryType.SOCKET to ThumbnailPipeline.SPECIAL_FILE,
            EntryType.CHAR_DEVICE to ThumbnailPipeline.SPECIAL_FILE,
            EntryType.BLOCK_DEVICE to ThumbnailPipeline.SPECIAL_FILE,
            EntryType.OTHER to ThumbnailPipeline.SPECIAL_FILE,
        )
        for ((type, reason) in expected) {
            val request = p.request(localFile("x", type = type), 96)
            assertEquals(ThumbState.Icon(reason), request.state.value)
            request.release()
        }
        // A symlink to a regular file is still a link, not a preview.
        val link = localFile("l", type = EntryType.SYMLINK).copy(targetType = EntryType.FILE)
        assertEquals(ThumbState.Icon(ThumbnailPipeline.LINK), p.request(link, 96).state.value)
        advanceUntilIdle()
        assertEquals(0, source.planCalls.get())
        assertTrue(source.started.isEmpty())
        assertEquals(0, p.loading.value)
    }

    @Test fun keyChangesWithSizeMtimeVersionAndPx() = runTest {
        val base = localFile("a.jpg", size = 100, modified = 1_000)
        val plain = FakeSource()
        val k = ThumbnailPipeline.keyFor(plain, base, 96)
        assertEquals(ThumbKey(ThumbKey.SCOPE_LOCAL, "/sdcard/DCIM/a.jpg", 100, 1_000, null, 96), k)
        val variants = listOf(
            ThumbnailPipeline.keyFor(plain, base.copy(size = 101), 96),
            ThumbnailPipeline.keyFor(plain, base.copy(modified = 1_001), 96),
            ThumbnailPipeline.keyFor(plain, base, 48),
            ThumbnailPipeline.keyFor(FakeSource(version = "etag-2"), base, 96),
        )
        for (v in variants) {
            assertNotEquals(k, v)
            assertNotEquals(DiskThumbCache.relPath(k, "webp"), DiskThumbCache.relPath(v, "webp"))
        }
        assertEquals("etag-2", variants.last().version)

        // A changed size or mtime misses every cache and loads again.
        plain.loader = { _, _ -> codec.bitmap() }
        val p = pipeline(plain)
        p.request(base, 96).also { advanceUntilIdle() }.release()
        p.request(base, 96).release()
        assertEquals(1, plain.started.size)
        p.request(base.copy(size = 101), 96).also { advanceUntilIdle() }.release()
        p.request(base.copy(modified = 2_000), 96).also { advanceUntilIdle() }.release()
        p.request(base, 48).also { advanceUntilIdle() }.release()
        assertEquals(4, plain.started.size)
    }

    @Test fun duplicateRequestsShareOneLoad() = runTest {
        val gate = CompletableDeferred<Unit>()
        val bitmap = codec.bitmap()
        val source = FakeSource(loader = { _, _ -> gate.await(); bitmap })
        val p = pipeline(source)
        val first = p.request(localFile("a.jpg"), 96)
        val second = p.request(localFile("a.jpg"), 96)
        runCurrent()
        assertEquals(ThumbState.Loading, second.state.value)
        assertEquals(1, p.loading.value)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("a.jpg"), source.started)
        assertSame(bitmap, ready(first.state.value))
        assertSame(bitmap, ready(second.state.value))
        assertEquals(0, p.loading.value)
    }

    /** A waiting write keeps its bitmap, so a slow disk must not let them pile up. */
    @Test fun onlySomeFinishedThumbnailsWaitForASlowDisk() = runBlocking {
        val loaded = CompletableDeferred<Unit>()
        val diskReady = CountDownLatch(1)
        codec.beforeEncode = { check(diskReady.await(10, TimeUnit.SECONDS)) }
        val source = FakeSource(loader = { _, _ -> loaded.await(); codec.bitmap(diskBytes = 100) })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val p = ThumbnailPipeline(memory, disk, scope, loadParallelism = 100).also { it.register(source) }
            val requests = (1..100).map { p.request(localFile("p$it.jpg"), 96) }
            suspend fun unfinished(count: Int) = withTimeout(5000) { while (scope.coroutineContext.job.children.count() != count) delay(5) }
            withTimeout(5000) { while (source.started.size < 100) delay(5) }
            loaded.complete(Unit)
            unfinished(ThumbnailPipeline.MAX_PENDING_WRITES)
            requests.forEach { ready(it.state.value) } // all of them are shown
            diskReady.countDown()
            unfinished(0)
            assertEquals(ThumbnailPipeline.MAX_PENDING_WRITES, disk.paths().size)
        } finally {
            diskReady.countDown()
            scope.cancel()
        }
    }

    @Test fun cancelledRequestStopsTheSourceAndLeavesCachesEmpty() = runTest {
        val gate = CompletableDeferred<Unit>()
        val source = FakeSource(loader = { _, _ -> gate.await(); codec.bitmap() })
        val p = pipeline(source)
        val request = p.request(localFile("a.jpg"), 96)
        runCurrent()
        assertEquals(listOf("a.jpg"), source.started)
        request.release()
        request.release() // idempotent
        advanceUntilIdle()
        assertEquals(listOf("a.jpg"), source.cancelled)
        assertTrue(memory.keys().isEmpty())
        assertTrue(disk.paths().isEmpty())
        assertEquals(0, p.loading.value)
        assertEquals(0, p.failed.value)

        // Not remembered as failed: the next request loads afresh.
        source.loader = { _, _ -> codec.bitmap() }
        val again = p.request(localFile("a.jpg"), 96)
        assertEquals(ThumbState.Loading, again.state.value)
        advanceUntilIdle()
        assertTrue(again.state.value is ThumbState.Ready)
    }

    @Test fun cancelledLoadThatIgnoresCancellationStillCachesNothing() = runTest {
        val gate = CompletableDeferred<Unit>()
        val source = FakeSource(loader = { _, _ -> withContext(NonCancellable) { gate.await(); codec.bitmap() } })
        val p = pipeline(source)
        val request = p.request(localFile("a.jpg"), 96)
        runCurrent()
        request.release()
        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue(memory.keys().isEmpty())
        assertTrue(disk.paths().isEmpty())
        assertEquals(ThumbState.Loading, request.state.value)
    }

    @Test fun sharedLoadIsCancelledOnlyWhenTheLastRequesterReleases() = runTest {
        val gate = CompletableDeferred<Unit>()
        val source = FakeSource(loader = { _, _ -> gate.await(); codec.bitmap() })
        val p = pipeline(source)
        val first = p.request(localFile("a.jpg"), 96)
        val second = p.request(localFile("a.jpg"), 96)
        runCurrent()
        first.release()
        runCurrent()
        assertTrue(source.cancelled.isEmpty())
        second.release()
        runCurrent()
        assertEquals(listOf("a.jpg"), source.cancelled)
    }

    @Test fun failedKeysStayFailedUntilRetryFailed() = runTest {
        var fail = true
        val source = FakeSource(loader = { _, _ -> if (fail) error("decoder broke at /secret/path") else codec.bitmap() })
        val p = pipeline(source)
        val request = p.request(localFile("a.jpg"), 96)
        advanceUntilIdle()
        assertEquals(ThumbState.Failed(ThumbnailPipeline.LOAD_FAILED), request.state.value)
        assertEquals(1, p.failed.value)
        request.release()
        assertEquals(0, p.failed.value) // only keys still requested count

        fail = false
        val again = p.request(localFile("a.jpg"), 96)
        advanceUntilIdle()
        assertTrue(again.state.value is ThumbState.Failed)
        assertEquals(1, source.started.size)
        assertEquals(1, p.failed.value)

        p.retryFailed()
        assertEquals(ThumbState.Loading, again.state.value)
        advanceUntilIdle()
        assertTrue(again.state.value is ThumbState.Ready)
        assertEquals(2, source.started.size)
        assertEquals(0, p.failed.value)
    }

    @Test fun noPreviewAfterAllIsARememberedIcon() = runTest {
        val source = FakeSource(loader = { _, _ -> null })
        val p = pipeline(source)
        p.request(localFile("a.bin"), 96).also { advanceUntilIdle() }.let {
            assertEquals(ThumbState.Icon(ThumbnailPipeline.NO_PREVIEW), it.state.value)
            it.release()
        }
        assertEquals(ThumbState.Icon(ThumbnailPipeline.NO_PREVIEW), p.request(localFile("a.bin"), 96).state.value)
        assertEquals(1, source.started.size)
        assertEquals(0, p.failed.value)
    }

    @Test fun sourcesAreAskedInOrderAndSkipIsAnIconWithoutLoading() = runTest {
        val skipper = FakeSource(accepts = { it.name.endsWith(".big") }, planOf = { SourcePlan.Skip("Over 25 MB") })
        val loader = FakeSource(accepts = { true }, loader = { _, _ -> codec.bitmap() })
        val p = pipeline(skipper, loader)
        assertEquals(ThumbState.Icon("Over 25 MB"), p.request(localFile("x.big"), 96).state.value)
        val photo = p.request(localFile("x.jpg"), 96)
        advanceUntilIdle()
        assertTrue(photo.state.value is ThumbState.Ready)
        assertEquals(listOf("x.jpg"), loader.started)
        assertTrue(skipper.started.isEmpty())

        val none = pipeline(FakeSource(accepts = { false }))
        assertEquals(ThumbState.Icon(ThumbnailPipeline.NO_PREVIEW), none.request(localFile("x.jpg"), 96).state.value)
    }

    @Test fun hitsComeFromMemoryThenDiskWithoutTheSource() = runTest {
        val bitmap = codec.bitmap()
        val source = FakeSource(loader = { _, _ -> bitmap })
        pipeline(source).let { p ->
            p.request(localFile("a.jpg"), 96).also { advanceUntilIdle() }.release()
            val hit = p.request(localFile("a.jpg"), 96)
            assertSame(bitmap, ready(hit.state.value)) // synchronous memory hit
            assertSame(bitmap, ready(p.peek(localFile("a.jpg"), 96)!!))
        }
        assertEquals(1, disk.paths().size)

        val cold = pipeline(source, mem = MemoryThumbCache(1_000_000, codec::byteCount))
        val fromDisk = cold.request(localFile("a.jpg"), 96)
        assertEquals(ThumbState.Loading, fromDisk.state.value)
        advanceUntilIdle()
        assertSame(bitmap, ready(fromDisk.state.value))
        assertEquals(1, source.started.size)
        assertEquals(1, codec.decodes.get())
    }

    @Test fun clearScopeAndClearAllRemoveExactlyTheRightEntries() = runTest {
        val local = FakeSource(loader = { _, _ -> codec.bitmap(diskBytes = 100) })
        val remotes = ConcurrentHashMap<String, FakeSource>()
        for (conn in listOf("conn1", "conn2")) {
            remotes[conn] = FakeSource(
                scope = conn,
                accepts = { (it.location as? Location.Remote)?.connectionId == conn },
                loader = { _, _ -> codec.bitmap(diskBytes = 100) },
            )
        }
        val p = pipeline(local, remotes.getValue("conn1"), remotes.getValue("conn2"))
        val entries = listOf(localFile("l.jpg"), remoteFile("conn1", "a.jpg"), remoteFile("conn1", "b.jpg"), remoteFile("conn2", "a.jpg"))
        entries.forEach { p.request(it, 96).also { advanceUntilIdle() }.release() }
        assertEquals(4, memory.keys().size)
        assertEquals(400, p.usedBytes())

        p.clearScope("conn1")
        assertEquals(listOf(ThumbKey.SCOPE_LOCAL, "conn2"), memory.keys().map { it.scope })
        assertEquals(200, p.usedBytes())
        val kept = listOf(entries[0], entries[3]).map { DiskThumbCache.relPath(p.keyOf(it, 96)!!, "webp") }.toSet()
        assertEquals(kept, disk.paths().toSet())

        p.clearAll()
        assertTrue(memory.keys().isEmpty())
        assertEquals(0, p.usedBytes())
        assertTrue(File(tmp.root, "thumbs").walkTopDown().none { it.isFile })
    }

    @Test fun clearScopeForgetsThatScopesFailuresAndReloadsItsVisibleTiles() = runTest {
        var fail = true
        val remote = FakeSource(scope = "conn1", accepts = { true }, loader = { _, _ -> if (fail) error("x") else codec.bitmap() })
        val p = pipeline(remote)
        val tile = p.request(remoteFile("conn1", "a.jpg"), 96)
        advanceUntilIdle()
        assertEquals(1, p.failed.value)
        fail = false
        p.clearScope("conn1")
        advanceUntilIdle()
        assertTrue(tile.state.value is ThumbState.Ready)
        assertEquals(0, p.failed.value)
    }

    @Test fun queuedLoadsRunNewestFirstWithinTheParallelLimit() = runTest {
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val source = FakeSource(loader = { e, _ -> gates.getOrPut(e.name) { CompletableDeferred() }.await(); codec.bitmap() })
        val p = pipeline(source, parallelism = 1)
        val requests = listOf("a", "b", "c", "d").map { p.request(localFile(it), 96).also { runCurrent() } }
        assertEquals(listOf("a"), source.started)
        assertEquals(4, p.loading.value)
        fun finish(name: String) { gates.getOrPut(name) { CompletableDeferred() }.complete(Unit); runCurrent() }
        finish("a")
        assertEquals(listOf("a", "d"), source.started)

        // A queued tile that scrolled away never reaches the source.
        requests[2].release()
        runCurrent()
        finish("d")
        finish("b")
        assertEquals(listOf("a", "d", "b"), source.started)
        assertTrue(source.cancelled.isEmpty())
        assertEquals(0, p.loading.value)
    }

    @Test fun keysWithoutModifiedOrVersionStayInMemoryOnly() = runTest {
        val bitmap = codec.bitmap()
        val unversioned = FakeSource(loader = { _, _ -> bitmap })
        val p = pipeline(unversioned)
        val noMtime = localFile("a.jpg", modified = null)
        p.request(noMtime, 96).also { advanceUntilIdle() }.release()
        assertSame(bitmap, ready(p.request(noMtime, 96).state.value))
        assertTrue(disk.paths().isEmpty())

        val versioned = FakeSource(version = "etag-1", loader = { _, _ -> bitmap })
        pipeline(versioned).request(localFile("b.jpg", modified = null), 96).also { advanceUntilIdle() }.release()
        assertEquals(1, disk.paths().size)
        pipeline(unversioned).request(localFile("c.jpg"), 96).also { advanceUntilIdle() }.release()
        assertEquals(2, disk.paths().size)
    }

    @Test fun selfLimitingSourcesBypassTheLocalLimiter() = runTest {
        val gate = CompletableDeferred<Bitmap?>()
        val source = SelfLimitingFakeSource { _, _ -> gate.await() }
        val p = pipeline(source, parallelism = 1)
        listOf("a", "b", "c").forEach { p.request(localFile(it), 96) }
        runCurrent()
        assertEquals(listOf("a", "b", "c"), source.started)
        gate.complete(null)
    }
}
