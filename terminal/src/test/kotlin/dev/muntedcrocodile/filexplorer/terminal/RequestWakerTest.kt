// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.terminal.ShellProtocol.Message
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestWakerTest {
    private val woken = LinkedBlockingQueue<Int>()
    private val waker = RequestWaker { woken.add(it) }
    private val worker = thread { waker.run() }

    @After fun stop() {
        waker.close()
        worker.join(2000)
        assertFalse(worker.isAlive)
    }

    private fun wakes() = woken.poll(2, TimeUnit.SECONDS)
    private fun assertSilent() {
        Thread.sleep(50)
        woken.clear()
        assertNull(woken.poll(150, TimeUnit.MILLISECONDS))
    }

    @Test fun wakesOnlyAnIdleShellThatNamedItsProcess() {
        waker.requested(1)
        waker.handle(Message.Idle)
        assertSilent()
        waker.handle(Message.Ready("1", 42))
        assertEquals(42, wakes())
        waker.handle(Message.Busy)
        assertSilent()
        waker.handle(Message.Idle)
        assertEquals(42, wakes())
    }

    @Test fun repeatsMoreAndMoreRarelyUntilTheNewestRequestIsAnswered() {
        waker.handle(Message.Ready("1", 42))
        waker.handle(Message.Idle)
        waker.requested(1)
        waker.requested(2)
        assertNotNull(wakes())
        waker.handle(Message.CdSkipped(1))
        assertNotNull(wakes())
        Thread.sleep(1200)
        assertTrue("${woken.size} signals in 1.2 s", woken.size in 1..8)
        waker.handle(Message.CdOk(2, "/x"))
        assertSilent()
    }

    @Test fun aRequestThatNeverReachedTheShellIsForgotten() {
        waker.handle(Message.Ready("1", 42))
        waker.handle(Message.Idle)
        waker.requested(1)
        waker.dropped(1)
        assertSilent()
    }

    @Test fun inputMakesItLookAgainSoon() {
        waker.handle(Message.Ready("1", 42))
        waker.handle(Message.Idle)
        waker.requested(1)
        Thread.sleep(600) // the pause between two signals is now over half a second
        woken.clear()
        waker.inputSent()
        assertNotNull(woken.poll(300, TimeUnit.MILLISECONDS))
    }
}
