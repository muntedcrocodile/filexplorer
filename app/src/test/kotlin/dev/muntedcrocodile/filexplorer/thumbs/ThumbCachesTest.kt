// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ThumbCachesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val codec = FakeCodec()
    private var clock = 1_000_000L

    private fun disk(root: File = File(tmp.root, "thumbs"), cap: Long = 3_000, block: Long = 1) =
        DiskThumbCache(root, cap, codec, now = { clock }, blockBytes = block)

    // Memory LRU

    @Test fun memoryBudgetIsAnEighthOfTheHeapCappedAt48MiB() {
        assertEquals(16L * 1024 * 1024, MemoryThumbCache.budget(128L * 1024 * 1024))
        assertEquals(48L * 1024 * 1024, MemoryThumbCache.budget(512L * 1024 * 1024))
        assertEquals(48L * 1024 * 1024, MemoryThumbCache.CAP_BYTES)
    }

    @Test fun memoryLruEvictsByBytesLeastRecentlyUsedFirst() {
        val cache = MemoryThumbCache(3_000, codec::byteCount)
        val (a, b, c, d) = listOf(key("a"), key("b"), key("c"), key("d"))
        cache.put(a, codec.bitmap(1_000))
        cache.put(b, codec.bitmap(1_000))
        cache.put(c, codec.bitmap(1_000))
        assertNotNull(cache.get(a)) // a is now most recent
        cache.put(d, codec.bitmap(1_000))
        assertEquals(listOf(c, a, d), cache.keys())
        assertEquals(3_000, cache.usedBytes())

        // One large bitmap pushes out as many bytes as it needs, oldest first.
        val big = key("big")
        cache.put(big, codec.bitmap(2_500))
        assertEquals(listOf(big), cache.keys())
        assertEquals(2_500, cache.usedBytes())

        // Larger than the whole budget: never stored, nothing else evicted.
        cache.put(key("huge"), codec.bitmap(3_001))
        assertEquals(listOf(big), cache.keys())
    }

    @Test fun memoryPeekDoesNotRefreshRecency() {
        val cache = MemoryThumbCache(2_000, codec::byteCount)
        cache.put(key("a"), codec.bitmap(1_000))
        cache.put(key("b"), codec.bitmap(1_000))
        assertNotNull(cache.peek(key("a")))
        cache.put(key("c"), codec.bitmap(1_000))
        assertNull(cache.peek(key("a")))
    }

    @Test fun memoryRemoveScopeKeepsOtherScopes() {
        val cache = MemoryThumbCache(10_000, codec::byteCount)
        cache.put(key("a", scope = "conn1"), codec.bitmap())
        cache.put(key("b", scope = "conn2"), codec.bitmap())
        cache.put(key("c"), codec.bitmap())
        cache.removeScope("conn1")
        assertEquals(listOf(key("b", scope = "conn2"), key("c")), cache.keys())
        assertEquals(2_000, cache.usedBytes())
    }

    // Disk LRU

    @Test fun diskCapIsEnforcedAndLeastRecentlyUsedGoesFirst() {
        val cache = disk()
        val bitmaps = (0..3).map { codec.bitmap(diskBytes = 1_000) }
        val (a, b, c, d) = listOf(key("a"), key("b"), key("c"), key("d"))
        assertTrue(cache.put(a, bitmaps[0]))
        clock += 1_000; cache.put(b, bitmaps[1])
        clock += 1_000; cache.put(c, bitmaps[2])
        clock += 1_000; assertSame(bitmaps[0], cache.get(a))
        clock += 1_000; cache.put(d, bitmaps[3])

        assertTrue(cache.usedBytes() <= 3_000)
        assertEquals(listOf(c, a, d).map { DiskThumbCache.relPath(it, "webp") }, cache.paths())
        assertNull(cache.get(b))
        assertFalse(File(tmp.root, "thumbs/" + DiskThumbCache.relPath(b, "webp")).exists())
        assertEquals(3_000, filesUnder(File(tmp.root, "thumbs")).sumOf { it.length() })
    }

    @Test fun diskRecencySurvivesARestart() {
        val root = File(tmp.root, "thumbs")
        val first = disk(root)
        val (a, b, c, d) = listOf(key("a"), key("b"), key("c"), key("d"))
        first.put(a, codec.bitmap(diskBytes = 1_000))
        clock += 1_000; first.put(b, codec.bitmap(diskBytes = 1_000))
        clock += 1_000; first.put(c, codec.bitmap(diskBytes = 1_000))
        clock += 1_000; assertNotNull(first.get(a))

        val second = disk(root)
        assertEquals(3_000, second.usedBytes())
        clock += 1_000; second.put(d, codec.bitmap(diskBytes = 1_000))
        assertNull(second.get(b))
        assertNotNull(second.get(a))
        assertNotNull(second.get(c))
    }

    @Test fun capCountsWholeFilesystemBlocks() {
        val root = File(tmp.root, "thumbs")
        val cache = disk(root, cap = 3 * 4096L, block = 4096)
        cache.put(key("a"), codec.bitmap(diskBytes = 100))
        assertEquals(4096, cache.usedBytes())
        cache.put(key("b"), codec.bitmap(diskBytes = 4097))
        assertEquals(3 * 4096L, cache.usedBytes())
        cache.put(key("c"), codec.bitmap(diskBytes = 10)) // evicts a, the oldest
        assertEquals(listOf(key("b"), key("c")).map { DiskThumbCache.relPath(it, "webp") }, cache.paths())
        assertEquals(3 * 4096L, disk(root, cap = 3 * 4096L, block = 4096).usedBytes())
        assertEquals(4096L, DiskThumbCache.BLOCK_BYTES)
    }

    /** Stores a thumbnail, lets [damage] rewrite its file, and expects a miss that a reload repairs. */
    private fun assertDropped(damage: (ByteArray) -> ByteArray) {
        val root = tmp.newFolder()
        val cache = disk(root)
        val k = key("a")
        val picture = codec.bitmap(diskBytes = 1_000)
        assertTrue(cache.put(k, picture))
        val file = File(root, DiskThumbCache.relPath(k, "webp"))
        val good = file.readBytes()
        val bad = damage(good.copyOf())
        assertFalse(bad.contentEquals(good))
        file.writeBytes(bad)
        val decodes = codec.decodes.get()

        val restarted = disk(root) // power loss: the next process finds the file
        assertNull(restarted.get(k))
        assertEquals("a damaged file must not reach the decoder", decodes, codec.decodes.get())
        assertFalse(file.exists())
        assertEquals(0, restarted.usedBytes())

        assertTrue(restarted.put(k, picture))
        assertSame(picture, restarted.get(k))
    }

    @Test fun aTruncatedFileIsDropped() {
        for (length in listOf(0, 1, DiskThumbCache.TRAILER_BYTES, 500, 999)) assertDropped { it.copyOf(length) }
    }

    @Test fun aFullLengthFileWithAZeroedTailIsDropped() {
        // Everything, a tail block, the whole trailer, or the checksum alone.
        for (zeroed in listOf(1_000, 600, DiskThumbCache.TRAILER_BYTES, 4)) {
            assertDropped { file -> file.also { it.fill(0, it.size - zeroed) } }
        }
    }

    @Test fun aZeroedBlockBeforeAnIntactChecksumIsDropped() {
        assertDropped { file -> file.also { it.fill(0, 300, 700) } }
    }

    @Test fun aFileFromBeforeTheChecksumIsAMissAndIsReplaced() {
        assertDropped { file -> file.copyOf(file.size - DiskThumbCache.TRAILER_BYTES) }
    }

    @Test fun capIsASingleSixtyFourMiBConstant() {
        assertEquals(64L * 1024 * 1024, DiskThumbCache.CAP_BYTES)
    }

    @Test fun corruptDiskFileIsAMissAndIsDeleted() {
        val cache = disk()
        val k = key("a")
        cache.put(k, codec.bitmap(diskBytes = 500))
        val file = File(tmp.root, "thumbs/" + DiskThumbCache.relPath(k, "webp"))
        file.writeText("garbage")
        assertNull(cache.get(k))
        assertFalse(file.exists())
        assertEquals(0, cache.usedBytes())

        // Unreadable (a directory where the file should be) is a miss too.
        cache.put(k, codec.bitmap(diskBytes = 500))
        file.delete(); file.mkdirs()
        assertNull(cache.get(k))
        assertEquals(0, cache.usedBytes())
    }

    @Test fun failedDecodeKeepsAFileAnotherWriterReplacedMeanwhile() {
        val cache = disk()
        val k = key("a")
        cache.put(k, codec.bitmap(diskBytes = 500))
        val file = File(tmp.root, "thumbs/" + DiskThumbCache.relPath(k, "webp"))
        val replacement = codec.bitmap(diskBytes = 600)
        codec.beforeDecode = {
            codec.beforeDecode = null
            clock += 1_000
            assertTrue(cache.put(k, replacement)) // a writer replaces the file mid-decode
            false // and this reader cannot decode the one it read
        }
        assertNull(cache.get(k))
        assertTrue(file.exists())
        assertEquals(600, cache.usedBytes())
        assertSame(replacement, cache.get(k))
    }

    @Test fun clearScopeRemovesExactlyThatScopeAndClearAllRemovesEverything() {
        val root = File(tmp.root, "thumbs")
        val cache = disk(root, cap = 100_000)
        val one = key("x", scope = "conn1")
        val two = key("x", scope = "conn2")
        val local = key("x")
        listOf(one, two, local).forEach { cache.put(it, codec.bitmap(diskBytes = 100)) }

        cache.clearScope("conn1")
        assertNull(cache.get(one))
        assertNotNull(cache.get(two))
        assertNotNull(cache.get(local))
        assertFalse(File(root, DiskThumbCache.sha256("conn1")).exists())
        assertEquals(200, cache.usedBytes())

        cache.clearAll()
        assertNull(cache.get(two))
        assertNull(cache.get(local))
        assertEquals(0, cache.usedBytes())
        assertTrue(filesUnder(root).isEmpty())
    }

    @Test fun diskHoldsOnlyHashedNamesAndUsesLosslessForAlpha() {
        val root = File(tmp.root, "thumbs")
        val cache = disk(root, cap = 100_000)
        val k = ThumbKey("conn-secret-host", "/home/alice/Private Photo.jpg", 10, 20, "etag", 96)
        cache.put(k, codec.bitmap(alpha = true, diskBytes = 100))
        val files = filesUnder(root)
        assertEquals(1, files.size)
        val rel = files.single().relativeTo(root).path
        assertTrue(rel, Regex("[0-9a-f]{64}/[0-9a-f]{64}\\.png").matches(rel))
        assertFalse(rel.contains("alice") || rel.contains("Photo") || rel.contains("secret"))

        // Re-storing the key with an opaque bitmap replaces the png.
        cache.put(k, codec.bitmap(alpha = false, diskBytes = 100))
        assertEquals(listOf(DiskThumbCache.relPath(k, "webp")), cache.paths())
        assertEquals(1, filesUnder(root).size)
    }

    @Test fun writesGoThroughATempFileAndStraysAreCleanedOnOpen() {
        val root = File(tmp.root, "thumbs")
        val scopeDir = File(root, DiskThumbCache.sha256("local")).apply { mkdirs() }
        File(scopeDir, "${"a".repeat(64)}.webp.tmp7").writeText("partial")
        File(scopeDir, "plain-name.webp").writeText("stranger")
        File(root, "not-a-scope").mkdirs()
        val cache = disk(root)
        assertEquals(0, cache.usedBytes())
        assertTrue(filesUnder(root).isEmpty())

        cache.put(key("a"), codec.bitmap(diskBytes = 100))
        assertTrue(filesUnder(root).none { it.name.contains(".tmp") })
    }

    @Test fun invalidatedWriteIsDropped() {
        val cache = disk()
        assertFalse(cache.put(key("a"), codec.bitmap(diskBytes = 100)) { false })
        assertEquals(0, cache.usedBytes())
        assertTrue(filesUnder(File(tmp.root, "thumbs")).isEmpty())
    }

    @Test fun oversizedThumbnailIsNotStored() {
        val cache = disk(cap = 1_000)
        cache.put(key("a"), codec.bitmap(diskBytes = 500))
        assertFalse(cache.put(key("b"), codec.bitmap(diskBytes = 1_001)))
        assertNotNull(cache.get(key("a")))
    }

    private fun filesUnder(root: File) = root.walkTopDown().filter { it.isFile }.toList()
}
