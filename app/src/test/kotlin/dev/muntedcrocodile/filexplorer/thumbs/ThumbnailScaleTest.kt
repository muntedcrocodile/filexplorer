// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.thumbs.sources.Sampling
import dev.muntedcrocodile.filexplorer.thumbs.sources.keyFor as localKey
import dev.muntedcrocodile.filexplorer.ui.grid.PerfProbe
import dev.muntedcrocodile.filexplorer.ui.grid.syntheticListing
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.IdentityHashMap
import kotlin.coroutines.CoroutineContext

/** The pipeline under a fling over 10k and 50k entries, and the grid's worst-case bitmap memory. */
class ThumbnailScaleTest {
    /** Never runs anything: a fling faster than any load. */
    private object Stalled : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = Unit
    }

    /** A 1080 px wide phone: four 264 px tiles per row, about 7 rows on screen plus a prefetched one. */
    private val px = 264
    private val columns = 4
    private val window = 8 * columns
    private val files: (Int) -> List<Entry> = { n -> syntheticListing(n).filter { !it.isDirectory } }

    private class SizedCodec(private val fake: FakeCodec = FakeCodec()) : ThumbCodec by fake {
        private val bytes = IdentityHashMap<Bitmap, Int>()
        @Synchronized fun bitmap(size: Int): Bitmap = FakeBitmaps.new().also { bytes[it] = size }
        @Synchronized override fun byteCount(bitmap: Bitmap): Int = bytes.getValue(bitmap)
    }

    /** Scrolls a [window]-tile viewport one row at a time from top to bottom, as the grid does. */
    private fun fling(p: ThumbnailPipeline, entries: List<Entry>, eachRow: (List<ThumbRequest>) -> Unit = {}) {
        val live = ArrayDeque<ThumbRequest>()
        for (row in entries.chunked(columns)) {
            for (e in row) { p.peek(e, px); live += p.request(e, px) }
            while (live.size > window) live.removeFirst().release()
            eachRow(live)
        }
        live.forEach { it.release() }
    }

    @Test fun flingCostPerTile() {
        for (n in listOf(10_000, 50_000)) {
            val entries = files(n)
            val source = LocalKeySource()
            PerfProbe.measure("fling, loads never finish, per tile n=$n", per = entries.size, warmup = 3, runs = 5) {
                val p = ThumbnailPipeline(MemoryThumbCache(1, { 1 }), null, CoroutineScope(SupervisorJob() + Stalled))
                p.register(source)
                fling(p, entries)
                assertEquals(0, p.loading.value)
            }
        }
        val one = files(100)[3]
        val key = ThumbnailPipeline.keyFor(LocalKeySource(), one, px)
        PerfProbe.measure("disk cache path, per lookup", per = 200, warmup = 20) {
            repeat(200) { DiskThumbCache.relPath(key, "webp"); DiskThumbCache.relPath(key, "png") }
        }
        PerfProbe.measure("before: disk cache path with String.format, per lookup", per = 200, warmup = 20) {
            fun hash(text: String) = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
            repeat(200) { for (ext in listOf("webp", "png")) "${hash(key.scope)}/${hash(DiskThumbCache.cacheName(key))}.$ext".length }
        }
        PerfProbe.measure("before: thumbnail key identity as JSON, per tile", per = 200, warmup = 20) {
            repeat(200) { one.location.toJson().toString() }
        }
        PerfProbe.measure("local thumbnail key, per tile", per = 200, warmup = 20) {
            repeat(200) { localKey(ThumbKey.SCOPE_LOCAL, one, px) }
        }
    }

    private class LocalKeySource : ThumbnailSource {
        override fun plan(entry: Entry) = SourcePlan.Try
        override fun keyOf(entry: Entry, px: Int) = localKey(ThumbKey.SCOPE_LOCAL, entry, px)
        override suspend fun load(entry: Entry, px: Int): Bitmap? = null
    }

    @Test fun liveRequestsFollowTheViewportNotTheFolder() {
        for (n in listOf(10_000, 50_000)) {
            val entries = files(n)
            val source = FakeSource()
            val p = ThumbnailPipeline(MemoryThumbCache(1, { 1 }), null, CoroutineScope(SupervisorJob() + Stalled))
            p.register(source)
            var most = 0
            fling(p, entries) { most = maxOf(most, p.loading.value) }
            assertEquals(window, most)
            assertEquals(0, p.loading.value)
            assertTrue("tiles that left before their load ran must not load", source.started.isEmpty())
        }
    }

    /** The status-line counts are maintained per event; they must equal a recount of what is requested. */
    @Test fun countsStayRightThroughChurn() {
        val codec = FakeCodec()
        val random = java.util.Random(7)
        val gates = HashMap<String, kotlinx.coroutines.CompletableDeferred<Bitmap?>>()
        val source = FakeSource(loader = { e, _ -> gates.getOrPut(e.name) { kotlinx.coroutines.CompletableDeferred() }.await() })
        val p = ThumbnailPipeline(MemoryThumbCache(5_000, codec::byteCount), null, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), loadParallelism = 64)
        p.register(source)
        val entries = files(100).take(60)
        val live = ArrayList<Pair<String, ThumbRequest>>()
        fun check(step: Int) {
            val states = live.distinctBy { it.first }.map { it.second.state.value }
            assertEquals("loading at $step", states.count { it == ThumbState.Loading }, p.loading.value)
            assertEquals("failed at $step", states.count { it is ThumbState.Failed }, p.failed.value)
        }
        repeat(5_000) { step ->
            when (random.nextInt(20)) {
                in 0..8 -> entries[random.nextInt(entries.size)].let { live += it.name to p.request(it, px) }
                in 9..14 -> if (live.isNotEmpty()) live.removeAt(random.nextInt(live.size)).second.release()
                in 15..17 -> gates.keys.toList().takeIf { it.isNotEmpty() }?.let { names ->
                    val gate = gates.remove(names[random.nextInt(names.size)])!!
                    when (random.nextInt(3)) {
                        0 -> gate.complete(codec.bitmap())
                        1 -> gate.complete(null)
                        else -> gate.completeExceptionally(java.io.IOException("x"))
                    }
                }
                18 -> p.retryFailed()
                else -> if (random.nextInt(10) == 0) p.clearAll()
            }
            check(step)
        }
        live.forEach { it.second.release() }
        assertEquals(0, p.loading.value)
        assertEquals(0, p.failed.value)
    }

    @Test fun bitmapMemoryStaysWithinBudgetPlusViewport() {
        val square = px * px * 2 // RGB_565
        assertEquals(139_392, square)
        val photo = Sampling.plan(4000, 3000, px).let { it.cropWidth * it.cropHeight * 2 }
        val worstOpaque = Sampling.plan(8_000, 1_000, px).let { it.cropWidth * it.cropHeight * 2 }
        val worstAlpha = worstOpaque * 2 // ARGB_8888
        // Heap limits of small, common and large phones; they set the cache budget (bitmaps are native memory).
        for (heapMb in listOf(128, 256, 512)) {
            val budget = MemoryThumbCache.budget(heapMb * 1024L * 1024)
            for ((label, bytes) in listOf("square" to square, "4:3 photo" to photo, "4:1 opaque" to worstOpaque, "4:1 alpha" to worstAlpha)) {
                val codec = SizedCodec()
                val memory = MemoryThumbCache(budget, codec::byteCount)
                val source = FakeSource(loader = { _, _ -> codec.bitmap(bytes) })
                val p = ThumbnailPipeline(memory, null, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
                p.register(source)
                var peak = 0L
                var cachePeak = 0L
                val entries = files(10_000)
                fling(p, entries) { live ->
                    cachePeak = maxOf(cachePeak, memory.usedBytes())
                    val held = IdentityHashMap<Bitmap, Unit>()
                    live.forEach { r -> (r.state.value as? ThumbState.Ready)?.let { held[it.bitmap] = Unit } }
                    memory.keys().forEach { k -> memory.peek(k)?.let { held.remove(it) } }
                    // On screen but already evicted from the cache: held on top of its budget.
                    peak = maxOf(peak, memory.usedBytes() + held.size.toLong() * bytes)
                }
                PerfProbe.note("bitmaps heap=%d MiB budget=%.0f MiB %-10s %4d KiB each, %4d cached, peak %.1f MiB, viewport %.1f MiB".format(
                    heapMb, budget / 1048576.0, label, bytes / 1024, budget / bytes, peak / 1048576.0, window * bytes / 1048576.0))
                assertTrue(cachePeak <= budget)
                assertTrue("$label at $heapMb MiB", peak <= budget + window.toLong() * bytes)
                assertTrue("$label at $heapMb MiB: $peak", peak <= heapMb * 1024L * 1024 / 3)
            }
        }
    }
}
