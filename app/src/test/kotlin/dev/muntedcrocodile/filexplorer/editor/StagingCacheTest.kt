// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StagingCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun coalescePinAndClearEvenDuringCopy() = runBlocking {
        val root = tmp.newFolder()
        var time = System.currentTimeMillis()
        val cache = StagingCache(root, 32) { time }
        val first = cache.Batch()
        val second = cache.Batch()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val writer = async(Dispatchers.IO) {
            first.stage("v1", "same", 4) {
                entered.countDown()
                assertTrue(resume.await(10, TimeUnit.SECONDS))
                "data".byteInputStream()
            }
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val part = root.walk().single { it.isFile }
        assertTrue(part.name.endsWith(".part"))
        val reader = async(start = CoroutineStart.UNDISPATCHED) {
            second.stage("v1", "same", 4) { error("duplicate copy") }
        }
        time += 2 * StagingCache.GRACE_MS
        assertEquals(0L, cache.sweep())
        assertTrue(part.exists())
        resume.countDown()
        val file = writer.await()
        assertEquals(file, reader.await())
        assertFalse(part.exists())
        first.finish(false)
        assertEquals(0L, cache.sweep())
        assertEquals("data", file.readText())
        second.finish(true)
        val next = cache.Batch()
        val newer = next.stage("v1", "same", 4) { "next".byteInputStream() }
        assertNotEquals(file, newer)
        assertEquals("data", file.readText())
        next.finish(false)
        assertFalse(newer.exists())
        val restarted = StagingCache(root, 32) { time }
        assertEquals(0L, restarted.sweep())
        time += StagingCache.GRACE_MS
        assertEquals(4L, restarted.sweep())
        assertFalse(file.exists())
    }

    @Test fun quotaGrowthAndDeclinedMultiShare() = runBlocking {
        val cache = StagingCache(tmp.newFolder(), 8)
        val batch = cache.Batch()
        val file = batch.stage("a", "../test", null) { "1234".byteInputStream() }
        assertEquals(".._test", file.name)
        for ((key, expected) in listOf("growth" to 2L, "unknown" to null, "large" to 6L)) {
            try {
                batch.stage(key, "name", expected) { "12345".byteInputStream() }
                fail("Must reject $key")
            } catch (_: IOException) {
                assertEquals(4L, cache.size())
            }
        }
        batch.finish(false)
        assertEquals(0L, cache.size())
    }

    @Test fun onlyPublicResolvedPathsCanBeStaged() {
        assertTrue(Opener.allowedLocal("/storage/emulated/0/Download/image.png"))
        assertFalse(Opener.allowedLocal("/data/user/0/app/files/drafts/private"))
        assertFalse(Opener.allowedLocal("/proc/self/fd/4"))
        assertFalse(Opener.allowedLocal("/storage/emulated/0/Android/data/app/private"))
    }
}
