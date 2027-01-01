// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.thumbs.FakeCodec
import dev.muntedcrocodile.filexplorer.thumbs.MemoryThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.ThumbLoad
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailSource
import dev.muntedcrocodile.filexplorer.thumbs.ThumbPlans
import dev.muntedcrocodile.filexplorer.thumbs.ThumbRequest
import dev.muntedcrocodile.filexplorer.thumbs.ThumbState
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailPipeline
import dev.muntedcrocodile.filexplorer.thumbs.localFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** The remote source inside the real pipeline: what a tile shows, and what Refresh asks again. */
class RemoteSourcePipelineTest {
    @get:Rule val tmp = TemporaryFolder()

    private val codec = FakeCodec()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = MutableStateFlow<List<JobSnapshot>>(emptyList())

    /** Whether the connection is usable without prompting. */
    @Volatile private var signedIn = true
    private val borrows = AtomicInteger()
    private val borrower = object : IdleSessionBorrower {
        override suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T? {
            borrows.incrementAndGet()
            return if (signedIn) block { _, offset -> FakeFile(bytes(100)).open(offset) } else null
        }
    }

    /** False: the server's PDFs cannot be rendered (no preview after all). */
    @Volatile private var renders = true
    private val decoders = object : RemoteDecoders<Bitmap> {
        override fun imageSize(bytes: ByteArray): Pair<Int, Int>? = null
        override fun decodeImage(bytes: ByteArray, px: Int, orientation: Int) = codec.bitmap()
        override fun decodeImageFile(file: File, px: Int) = codec.bitmap()
        override fun videoFrame(source: BlockReader, px: Int): Bitmap? = null
        override fun pdfPage(file: File, px: Int): Bitmap? = if (renders) codec.bitmap() else null
    }

    private val refreshes = AtomicInteger()
    private val source by lazy {
        RemoteThumbnailSource(
            RemoteThumbFetcher(borrower, JobPressure(jobs), decoders, PrivateTempFiles(File(tmp.root, "staging"))),
            RemoteThumbScopes(File(tmp.root, "scopes.json")), { true }, { refreshes.incrementAndGet() },
        )
    }

    private val pipeline by lazy {
        ThumbnailPipeline(MemoryThumbCache(1_000_000, codec::byteCount), null, scope).apply {
            register(object : ThumbnailSource {
                override fun owns(location: Location) = location is Location.Local
                override suspend fun load(load: ThumbLoad) = codec.bitmap()
            })
            register(source)
        }
    }

    @After fun stop() = scope.cancel()

    private fun remote(name: String) = Entry(Location.Remote("a", "/m/$name", "A", "fa"), name, EntryType.FILE, size = 100)

    private suspend fun ThumbRequest.settled(): ThumbState = withTimeout(5000) { state.first { it != ThumbState.Loading } }

    @Test fun remoteLoadsWaitingForAJobDoNotHoldUpLocalThumbnails() = runBlocking {
        jobs.value = listOf(jobOn("a"))
        // More waiting remote tiles than the pipeline has load permits.
        val waiting = (1..ThumbnailPipeline.LOAD_PARALLELISM * 3).map { pipeline.request(remote("r$it.pdf"), 64) }
        assertTrue(pipeline.request(localFile("here.jpg"), 64).settled() is ThumbState.Ready)
        assertTrue(waiting.all { it.state.value == ThumbState.Loading })
        jobs.value = emptyList()
        for (request in waiting) assertTrue(request.settled() is ThumbState.Ready)
    }

    @Test fun aTileWithoutAUsableSessionIsAnIconUntilRefreshAfterSigningIn() = runBlocking {
        signedIn = false
        val shown = pipeline.request(remote("a.pdf"), 64)
        assertEquals(ThumbState.Icon(ThumbPlans.NO_PREVIEW), shown.settled())
        assertEquals(0, pipeline.failed.value)
        // Scrolling away and back shows the remembered icon without asking again.
        val gone = pipeline.request(remote("b.pdf"), 64).also { it.settled() }
        gone.release()
        val asked = borrows.get()
        val back = pipeline.request(remote("b.pdf"), 64)
        assertEquals(ThumbState.Icon(ThumbPlans.NO_PREVIEW), back.state.value)
        assertEquals(asked, borrows.get())
        // The user signs in and presses Refresh: tiles on screen and remembered ones load.
        signedIn = true
        back.release()
        pipeline.retryFailed()
        assertEquals(1, refreshes.get())
        assertTrue(withTimeout(5000) { shown.state.first { it is ThumbState.Ready } } is ThumbState.Ready)
        assertTrue(pipeline.request(remote("b.pdf"), 64).settled() is ThumbState.Ready)
    }

    @Test fun refreshDoesNotFetchAFileWithNoPreviewAgain() = runBlocking {
        renders = false
        val shown = pipeline.request(remote("a.pdf"), 64)
        assertEquals(ThumbState.Icon(ThumbPlans.NO_PREVIEW), shown.settled())
        pipeline.retryFailed()
        assertEquals(ThumbState.Icon(ThumbPlans.NO_PREVIEW), shown.state.value)
        assertEquals(1, borrows.get())
    }
}
