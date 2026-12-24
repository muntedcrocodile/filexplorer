// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheClearTest {
    @Test fun clearRunsBothClearsThenMeasures() = runBlocking {
        val calls = mutableListOf<String>()
        val usage = CacheClear.run(true,
            clearStaging = { calls += "staging" }, stagingSize = { calls += "stagingSize"; 0 },
            clearThumbnails = { calls += "thumbs" }, thumbnailBytes = { calls += "thumbBytes"; 0 })
        assertEquals(listOf("staging", "thumbs", "stagingSize", "thumbBytes"), calls)
        assertEquals(CacheUsage(0, 0), usage)
    }

    @Test fun measuringClearsNothing() = runBlocking {
        val calls = mutableListOf<String>()
        val usage = CacheClear.run(false,
            clearStaging = { calls += "staging" }, stagingSize = { 10 },
            clearThumbnails = { calls += "thumbs" }, thumbnailBytes = { 20 })
        assertTrue(calls.isEmpty())
        assertEquals(CacheUsage(10, 20), usage)
    }

    @Test fun thumbnailsClearEvenWhenStagingClearFails() = runBlocking {
        var thumbs = false
        val result = runCatching {
            CacheClear.run(true, clearStaging = { error("busy") }, stagingSize = { 0 },
                clearThumbnails = { thumbs = true }, thumbnailBytes = { 0 })
        }
        assertTrue(result.isFailure)
        assertTrue(thumbs)
    }

    @Test fun everyStepRunsOffTheCallersThread() = runBlocking {
        val caller = Thread.currentThread()
        val steps = mutableMapOf<String, Thread>()
        CacheClear.run(true,
            clearStaging = { steps["staging"] = Thread.currentThread() }, stagingSize = { steps["stagingSize"] = Thread.currentThread(); 0 },
            clearThumbnails = { steps["thumbs"] = Thread.currentThread() }, thumbnailBytes = { steps["thumbBytes"] = Thread.currentThread(); 0 })
        assertEquals(setOf("staging", "stagingSize", "thumbs", "thumbBytes"), steps.keys)
        assertFalse(steps.values.any { it === caller })
    }
}
