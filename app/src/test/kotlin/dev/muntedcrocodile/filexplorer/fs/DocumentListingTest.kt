// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import android.content.ContentResolver
import android.database.Cursor
import android.os.OperationCanceledException
import android.provider.DocumentsContract.Document
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class DocumentListingTest {
    private val dir = Location.Document("content://provider/tree/root", "root")
    private fun at(row: Int) = Location.Document(dir.treeUri, "id-$row")

    /** A folder of [rows] generated files. [onRow] runs before each row is delivered. */
    private inner class Provider(val rows: Int, val onRow: (Int) -> Unit = {}) : ChildQuery {
        var stoppable: Boolean? = null
        var opened = 0
        var read = 0
        var closed = 0
        @Volatile var stops = 0
        var onStop = {}
        var onOpen: () -> Cursor? = { cursor() }
        val fs = DocumentFileSystem(object : ContentResolver(null) {}) { _, mayStop -> stoppable = mayStop; this }

        override fun open(columns: Array<String>): Cursor? { opened++; return onOpen() }
        override fun stop() { stops++; onStop() }

        fun cursor(delivered: Int = rows): Cursor =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
                when (method.name) {
                    "moveToNext" -> if (read == delivered) false else { read++; onRow(read); true }
                    "getCount" -> rows
                    "getString" -> when (args[0] as Int) {
                        0 -> "id-$read"
                        1 -> "name $read"
                        else -> "text/plain"
                    }
                    "isNull" -> (args[0] as Int) == 4
                    "getInt" -> Document.FLAG_SUPPORTS_DELETE
                    "getLong" -> 1L
                    "getExtras" -> null
                    "close" -> { closed++; null }
                    else -> error("Unexpected ${method.name}")
                }
            } as Cursor
    }

    @Test fun leavingAFolderStopsTheReadWithin256Rows() = runBlocking {
        val reached = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val provider = Provider(50_000) { row ->
            if (row == 1_000) {
                reached.countDown()
                assertTrue(stopped.await(10, TimeUnit.SECONDS))
            }
        }
        provider.onStop = stopped::countDown
        val end = AtomicReference<Result<Listing>>()
        val load = launch(Dispatchers.IO) {
            withRemoteCancellation { end.set(runCatching { provider.fs.list(dir) }) }
        }
        assertTrue(reached.await(10, TimeUnit.SECONDS))
        load.cancelAndJoin()
        assertTrue("${end.get()}", end.get().exceptionOrNull() is CancellationException)
        assertTrue("${provider.read}", provider.read <= 1_000 + 256)
        assertEquals(1, provider.stops)
        assertEquals(1, provider.closed)
    }

    @Test fun nothingTheProviderDoesWithACancelledReadIsAnAnswer() {
        val opening = listOf<(Provider) -> Cursor?>(
            { throw OperationCanceledException() },
            { throw FileNotFoundException("root") },
            { throw IllegalStateException("closed") },
            { null },
            { it.cursor(delivered = 0) },
            { it.cursor(delivered = 5) },
            { it.cursor() },
        )
        for ((i, open) in opening.withIndex()) {
            val scope = RemoteCancellation()
            val provider = Provider(10)
            provider.onOpen = { scope.cancel(); open(provider) }
            assertThrows("$i", CancellationException::class.java) { scope.run { provider.fs.list(dir) } }
            assertEquals("$i", 1, provider.stops)
            assertEquals("$i", if (i < 4) 0 else 1, provider.closed)
        }
        // The provider gives up between two rows, or only the last row was still to come.
        for (row in listOf(5, 10)) for (fails in listOf(true, false)) {
            val scope = RemoteCancellation()
            val provider = Provider(10) {
                if (it == row) {
                    scope.cancel()
                    if (fails) throw OperationCanceledException()
                }
            }
            assertThrows(CancellationException::class.java) { scope.run { provider.fs.list(dir) } }
            assertEquals(1, provider.closed)
        }
    }

    @Test fun aFolderLeftBeforeTheReadIsNotOpened() {
        val scope = RemoteCancellation()
        val provider = Provider(10)
        scope.run {
            scope.cancel()
            assertThrows(CancellationException::class.java) { provider.fs.list(dir) }
        }
        assertEquals(0, provider.opened)
    }

    @Test fun aCancelledJobInterruptsItsReadButItsCleanupReadsTheFolder() {
        val scope = RemoteCancellation()
        val reading = Provider(1_000) { if (it == 1) scope.unwind() }
        assertThrows(CancellationException::class.java) { scope.run { reading.fs.list(dir) } }
        assertEquals(1, reading.stops)

        val job = RemoteCancellation()
        val cleanup = Provider(1_000)
        job.run {
            job.unwind()
            assertEquals(1_000, cleanup.fs.list(dir).entries.size)
            assertEquals(false, cleanup.stoppable)
            // The time for cleanup is over.
            job.abort()
            assertThrows(CancellationException::class.java) { cleanup.fs.list(dir) }
        }
        assertEquals(1, cleanup.opened)
    }

    @Test fun aFinishedReadIsNoLongerTiedToItsCaller() {
        val scope = RemoteCancellation()
        val provider = Provider(1_000)
        val listing = scope.run { provider.fs.list(dir) }
        scope.cancel()
        assertEquals(1_000, listing.entries.size)
        assertTrue(listing.complete)
        assertEquals(true, provider.stoppable)
        assertEquals(0, provider.stops)
        assertEquals(1, provider.closed)

        val failing = Provider(10) { throw IllegalStateException("cursor failed") }
        val next = RemoteCancellation()
        assertThrows(FsException::class.java) { next.run { failing.fs.list(dir) } }
        next.cancel()
        assertEquals(0, failing.stops)
        assertEquals(1, failing.closed)
    }

    @Test fun callersWithoutACancellationReadAsBefore() {
        assertNull(RemoteCancellation.current)
        val provider = Provider(1_000)
        assertEquals(1_000, provider.fs.list(dir).entries.size)
        assertEquals(false, provider.stoppable)
        assertEquals(1, provider.closed)

        // Without a cancelled caller this is a provider failure like any other.
        val failing = Provider(10) { throw OperationCanceledException() }
        val failure = assertThrows(FsException::class.java) { failing.fs.list(dir) }
        assertEquals(Failure.PROVIDER, failure.failure)
        assertEquals(1, failing.closed)
    }

    @Test fun aLookupInsideAnOperationIsNotInterrupted() {
        val scope = RemoteCancellation()
        val provider = Provider(1_000) { if (it == 1) scope.cancel() }
        assertEquals(at(900), scope.run { provider.fs.child(dir, "name 900") })
        assertEquals(1_000, provider.read)
        assertEquals(false, provider.stoppable)
        assertEquals(0, provider.stops)
    }

    @Test fun aLargeFolderKeepsOnlyRecentNamesButEveryParent() {
        val provider = Provider(50_000)
        assertEquals(50_000, provider.fs.list(dir).entries.size)
        assertEquals(20_000, provider.fs.names.size)
        assertNull(provider.fs.names[dir.treeUri to at(30_000).documentId])
        assertEquals("name 30001", provider.fs.displayName(at(30_001)))
        assertEquals("name 50000", provider.fs.displayName(at(50_000)))
        assertEquals(50_000, provider.fs.parents.size)
        assertTrue(provider.fs.parents.values.all { it == dir.documentId })
    }

    @Test fun recentlyUsedEntriesStayUnderConcurrentUse() {
        val map = recentlyUsed<Int, Int>(3)
        for (i in 1..3) map[i] = i
        assertEquals(1, map[1])
        map[4] = 4
        assertEquals(setOf(1, 3, 4), map.keys.toSet())

        val shared = recentlyUsed<Int, Int>(100)
        val failure = AtomicReference<Throwable>()
        val threads = List(4) { t ->
            thread {
                try {
                    for (i in 0 until 50_000) {
                        shared[t * 1_000_000 + i] = i
                        shared[(t + 1) % 4 * 1_000_000 + i]
                    }
                } catch (e: Throwable) { failure.set(e) }
            }
        }
        threads.forEach { it.join() }
        assertNull(failure.get())
        assertEquals(100, shared.size)
        assertEquals(100, shared.keys.toSet().size)
    }

    /** Android's provider can rename over the reservation of a move that hangs. */
    @Test fun aRenameToANameThatAHangingMoveHasReservedIsRefused() {
        val tree = "content://com.android.externalstorage.documents/tree/ABCD-1234%3A"
        val fs = Provider(0).fs
        ReservedNames.hold("/storage/ABCD-1234/folder/b.txt") {
            for (name in listOf("b.txt", "B.txt")) {
                val refused = assertThrows(FsException::class.java) { fs.rename(Location.Document(tree, "ABCD-1234:folder/a.txt"), name) }
                assertEquals("Another job is still moving an item to this name. Try again when that job has ended", refused.userMessage)
            }
        }
    }
}
