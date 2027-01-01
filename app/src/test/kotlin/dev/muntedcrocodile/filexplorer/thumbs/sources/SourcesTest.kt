// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.graphics.Bitmap
import android.os.CancellationSignal
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.FileDescriptor
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import dev.muntedcrocodile.filexplorer.thumbs.MemoryThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.ThumbLoaders
import dev.muntedcrocodile.filexplorer.thumbs.ThumbState
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailPipeline
import dev.muntedcrocodile.filexplorer.thumbs.loadOf
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SourcesTest {
    private val local = Location.Local("/storage/emulated/0/DCIM/a.jpg")
    private val doc = Location.Document("content://com.android.externalstorage.documents/tree/primary%3ADCIM", "primary:DCIM/a.jpg")

    private fun entry(loc: Location, name: String = "a.jpg", type: EntryType = EntryType.FILE, mime: String? = null) =
        Entry(loc, name, type, size = 1234, modified = 5678, mimeType = mime)

    /** Records every decoder call; produces no bitmaps (android.jar stubs). */
    private class FakeDecoders : ThumbDecoders {
        /** Loads run in parallel, and adding to a plain list at the same time can throw. */
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        var textLines: List<String>? = null
        var imageFailure: Exception? = null
        override fun image(fd: FileDescriptor, px: Int): Bitmap? { calls += "image:$px"; imageFailure?.let { throw it }; return null }
        override fun video(fd: FileDescriptor, px: Int): Bitmap? { calls += "video:$px"; return null }
        override fun audioArt(fd: FileDescriptor, px: Int): Bitmap? { calls += "audio:$px"; return null }
        override fun pdf(fd: FileDescriptor, px: Int): Bitmap? { calls += "pdf:$px"; return null }
        override fun apkIcon(fd: FileDescriptor, px: Int): Bitmap? { calls += "apk:$px"; return null }
        override fun textTile(lines: List<String>, px: Int): Bitmap { calls += "text:$px"; textLines = lines; throw TextRendered() }
        override fun fit(bitmap: Bitmap, px: Int): Bitmap { calls += "fit"; return bitmap }
    }

    /** Stands in for a rendered tile (Bitmap cannot be constructed on the JVM). */
    private class TextRendered : RuntimeException()

    private class FakeFile(private val bytes: ByteArray) : OpenedFile {
        override val fd = FileDescriptor()
        var closed = false
        val heads = ArrayList<Int>()
        override fun readHead(max: Int): ByteArray { heads += max; return bytes.copyOf(minOf(max, bytes.size)) }
        override fun close() { closed = true }
    }

    // ---------------------------------------------------------------- local load

    @Test fun localLoadDispatchesByKindOverTheOpenedDescriptor() = runBlocking {
        val dec = FakeDecoders()
        val opened = ArrayList<String>()
        val files = ArrayList<FakeFile>()
        val s = LocalThumbnailSource(dec, { path -> opened += path; FakeFile(ByteArray(0)).also { files += it } }, Dispatchers.Unconfined)
        for (n in listOf("a.jpg", "a.mkv", "a.pdf", "a.apk", "a.opus")) {
            assertNull(s.load(loadOf(entry(Location.Local("/d/$n"), n), 128)))
        }
        assertEquals(listOf("image:128", "video:128", "pdf:128", "apk:128", "audio:128"), dec.calls)
        assertEquals(listOf("/d/a.jpg", "/d/a.mkv", "/d/a.pdf", "/d/a.apk", "/d/a.opus"), opened)
        assertTrue(files.all { it.closed })
    }

    @Test fun localLoadSkipsWhenTheFileIsNoLongerRegularAtOpen() = runBlocking {
        val dec = FakeDecoders()
        val s = LocalThumbnailSource(dec, { null }, Dispatchers.Unconfined)
        assertNull(s.load(loadOf(entry(local), 128)))
        assertNull(s.load(loadOf(entry(Location.Local("/d/a.txt"), "a.txt"), 128)))
        assertEquals(emptyList<String>(), dec.calls)
    }

    @Test fun localTextReadsABoundedHead() = runBlocking {
        val dec = FakeDecoders()
        val file = FakeFile(("line\r\n".repeat(2000)).toByteArray())
        val s = LocalThumbnailSource(dec, { file }, Dispatchers.Unconfined)
        assertThrows(TextRendered::class.java) { runBlocking { s.load(loadOf(entry(local, "log.txt"), 96)) } }
        assertEquals(listOf(TextHead.MAX_BYTES), file.heads)
        assertEquals(List(12) { "line" }, dec.textLines)
        assertTrue(file.closed)
    }

    @Test fun emptyTextFileHasNoPreview() = runBlocking {
        val dec = FakeDecoders()
        val s = LocalThumbnailSource(dec, { FakeFile("\n\n".toByteArray()) }, Dispatchers.Unconfined)
        assertNull(s.load(loadOf(entry(local, "empty.md"), 96)))
        assertNull(LocalThumbnailSource(dec, { FakeFile(ByteArray(0)) }, Dispatchers.Unconfined).load(loadOf(entry(local, "e.txt"), 96)))
        assertEquals(emptyList<String>(), dec.calls)
    }

    @Test fun decodeFailuresPropagate() = runBlocking {
        val dec = FakeDecoders().apply { imageFailure = IOException("corrupt") }
        val file = FakeFile(ByteArray(0))
        val s = LocalThumbnailSource(dec, { file }, Dispatchers.Unconfined)
        assertThrows(IOException::class.java) { runBlocking { s.load(loadOf(entry(local), 64)) } }
        assertTrue(file.closed)
    }

    // ---------------------------------------------------------------- document source

    private class FakeAccess(
        val thumb: () -> Bitmap? = { null },
        val file: FakeFile? = FakeFile(ByteArray(0)),
        val head: ByteArray = ByteArray(0),
    ) : DocumentAccess {
        val calls = ArrayList<String>()
        override fun providerThumbnail(doc: Location.Document, px: Int, signal: CancellationSignal): Bitmap? { calls += "thumb:$px"; return thumb() }
        override fun openRegular(doc: Location.Document, signal: CancellationSignal): OpenedFile? { calls += "open"; return file }
        override fun readHead(doc: Location.Document, max: Int, signal: CancellationSignal): ByteArray { calls += "head:$max"; return head }
    }

    @Test fun documentFallsBackToTheDescriptorWhenTheProviderHasNoThumbnail() = runBlocking {
        val dec = FakeDecoders()
        val file = FakeFile(ByteArray(0))
        val access = FakeAccess(file = file)
        val s = DocumentThumbnailSource(access, dec, Dispatchers.Unconfined)
        assertNull(s.load(loadOf(entry(doc, "a.jpg"), 200)))
        assertEquals(listOf("thumb:200", "open"), access.calls)
        assertEquals(listOf("image:200"), dec.calls)
        assertTrue(file.closed)
    }

    @Test fun documentFallsBackWhenTheProviderThrows() = runBlocking {
        val dec = FakeDecoders()
        val access = FakeAccess(thumb = { throw UnsupportedOperationException("no thumbnails") })
        val s = DocumentThumbnailSource(access, dec, Dispatchers.Unconfined)
        assertNull(s.load(loadOf(entry(doc, "a.pdf"), 64)))
        assertEquals(listOf("thumb:64", "open"), access.calls)
        assertEquals(listOf("pdf:64"), dec.calls)
    }

    @Test fun documentStreamsAreNotDecoded() = runBlocking {
        val dec = FakeDecoders()
        val access = FakeAccess(file = null) // provider handed out a pipe
        val s = DocumentThumbnailSource(access, dec, Dispatchers.Unconfined)
        assertNull(s.load(loadOf(entry(doc, "a.mp4"), 64)))
        assertEquals(emptyList<String>(), dec.calls)
    }

    @Test fun documentTextUsesABoundedHeadAndNoProviderThumbnail() = runBlocking {
        val dec = FakeDecoders()
        val access = FakeAccess(head = "a,b\r\n1,2\r\n".toByteArray())
        val s = DocumentThumbnailSource(access, dec, Dispatchers.Unconfined)
        assertThrows(TextRendered::class.java) { runBlocking { s.load(loadOf(entry(doc, "t.csv"), 96)) } }
        assertEquals(listOf("head:${TextHead.MAX_BYTES}"), access.calls)
        assertEquals(listOf("a,b", "1,2"), dec.textLines)
    }

    @Test fun stalledDocumentLoadsDoNotDelayLocalLoads() = runBlocking {
        val release = CountDownLatch(1)
        val providerCalls = AtomicInteger()
        // A provider whose thumbnail read blocks and ignores interruption (an appfuse-style fd).
        val stalled = object : DocumentAccess {
            override fun providerThumbnail(doc: Location.Document, px: Int, signal: CancellationSignal): Bitmap? {
                providerCalls.incrementAndGet()
                while (true) {
                    try { if (release.await(10, TimeUnit.SECONDS)) return null } catch (_: InterruptedException) { }
                }
            }
            override fun openRegular(doc: Location.Document, signal: CancellationSignal): OpenedFile? = null
            override fun readHead(doc: Location.Document, max: Int, signal: CancellationSignal) = ByteArray(0)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pipeline = ThumbnailPipeline(MemoryThumbCache(1_000_000) { 1 }, null, scope, ThumbLoaders(
                local = LocalThumbnailSource(FakeDecoders(), { FakeFile(ByteArray(0)) })::load,
                document = DocumentThumbnailSource(stalled, FakeDecoders())::load,
                remote = { null },
            ))
            val docs = (1..5).map { pipeline.request(entry(Location.Document(doc.treeUri, "primary:d$it.jpg"), "d$it.jpg"), 96) }
            withTimeout(5_000) { while (providerCalls.get() < ThumbLoaders.DOCUMENT_PERMITS) delay(10) }
            val locals = (1..6).map { pipeline.request(entry(Location.Local("/d/l$it.jpg"), "l$it.jpg"), 96) }
            withTimeout(5_000) { locals.forEach { r -> r.state.first { it !is ThumbState.Loading } } }
            assertTrue(locals.all { it.state.value is ThumbState.Icon })
            assertTrue(docs.all { it.state.value is ThumbState.Loading })
            assertEquals(ThumbLoaders.DOCUMENT_PERMITS, providerCalls.get())
            docs.forEach { it.release() }
            locals.forEach { it.release() }
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    // ---------------------------------------------------------------- cancellation wiring

    @Test fun cancellationSignalsTheBlockingCall() = runBlocking {
        val started = CountDownLatch(1)
        val signalled = CountDownLatch(1)
        val job = async(Dispatchers.Default) {
            blockingCancellable(Dispatchers.IO, onCancel = { signalled.countDown() }) {
                started.countDown()
                // A provider call that only returns once cancelled (or interrupted).
                try { signalled.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
            }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(signalled.await(0, TimeUnit.SECONDS))
    }

    @Test fun normalCompletionDoesNotSignal() = runBlocking {
        var cancelled = false
        assertEquals(42, blockingCancellable(Dispatchers.IO, onCancel = { cancelled = true }) { 42 })
        assertEquals(false, cancelled)
    }
}
