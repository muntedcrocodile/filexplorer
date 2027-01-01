// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class LifoLimiterTest {
    @Test fun neverExceedsPermitsAndServesNewestWaiterFirst() = runTest {
        val limiter = LifoLimiter(2)
        val order = mutableListOf<Int>()
        val gate = CompletableDeferred<Unit>()
        var peak = 0
        repeat(5) { i ->
            launch {
                limiter.withPermit {
                    order += i
                    peak = maxOf(peak, limiter.running)
                    gate.await()
                }
            }
            runCurrent()
        }
        assertEquals(listOf(0, 1), order)
        assertEquals(3, limiter.queued)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(0, 1, 4, 3, 2), order)
        assertEquals(2, peak)
        assertEquals(0, limiter.running)
    }

    @Test fun callersCancelledWhileAcquiringDoNotLeakPermits() = runTest {
        val limiter = LifoLimiter(2)
        repeat(10) {
            launch { coroutineContext.job.cancel(); limiter.withPermit { } }
            advanceUntilIdle()
        }
        assertEquals(0, limiter.running)
        var ran = 0
        repeat(2) { launch { limiter.withPermit { ran++ } } }
        advanceUntilIdle()
        assertEquals(2, ran)
        assertEquals(0, limiter.running)
    }

    @Test fun cancelledWaitersDoNotLeakPermits() = runTest {
        val limiter = LifoLimiter(1)
        val gate = CompletableDeferred<Unit>()
        val holder = launch { limiter.withPermit { gate.await() } }
        runCurrent()
        val waiters = List(3) { launch { limiter.withPermit { } }.also { runCurrent() } }
        waiters.forEach { it.cancel() }
        runCurrent()
        assertEquals(0, limiter.queued)
        gate.complete(Unit)
        holder.join()
        assertEquals(0, limiter.running)
        var ran = false
        launch { limiter.withPermit { ran = true } }
        advanceUntilIdle()
        assertEquals(true, ran)
    }

    @Test fun aWaiterCancelledRightAfterItGotThePermitPassesItOn() = runTest {
        val limiter = LifoLimiter(1)
        val gate = CompletableDeferred<Unit>()
        val ran = mutableListOf<String>()
        lateinit var chosen: Job
        launch { limiter.withPermit { gate.await() }; chosen.cancel() } // the chosen one has not resumed yet
        runCurrent()
        launch { limiter.withPermit { ran += "next" } }
        runCurrent()
        chosen = launch { limiter.withPermit { ran += "chosen" } }
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("next"), ran)
        assertEquals(0, limiter.running)
    }

    @Test fun neverExceedsPermitsAcrossThreads() = runBlocking {
        val limiter = LifoLimiter(2)
        val now = AtomicInteger()
        val peak = AtomicInteger()
        (1..60).map { i ->
            launch(Dispatchers.Default) {
                limiter.withPermit {
                    peak.accumulateAndGet(now.incrementAndGet(), ::maxOf)
                    delay(Random(i).nextLong(1, 4))
                    now.decrementAndGet()
                }
            }
        }.joinAll()
        assertEquals(2, peak.get())
        assertEquals(0, limiter.running)
        assertEquals(0, limiter.queued)
    }
}
