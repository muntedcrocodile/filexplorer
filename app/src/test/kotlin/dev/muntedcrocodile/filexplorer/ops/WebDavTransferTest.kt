// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.remote.WebDavCollections
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What Apache's tags and a lost connection mean for a job on a WebDAV server. */
class WebDavTransferTest {
    private val root = TestEnv.init()
    @After fun cleanup() { root.toFile().deleteRecursively() }

    /** One server with /dir and, in it, one item. Its tag and time are those of the last change. */
    private inner class Server(val type: EntryType) : PathAddressed(PathAddressedFs()), WebDavCollections {
        val dir = Location.Remote(base.id, "/dir", "Server")
        val item = dir.copy(path = "/dir/item")
        var tag = "W/\"a\""
        var time: Long? = 1_000L
        val deleted = mutableListOf<Entry>()
        override fun stat(location: Location) = when {
            location == item && deleted.isEmpty() -> Entry(item, "item", type, 4L.takeIf { type == EntryType.FILE }, time, etag = tag)
            location == dir -> Entry(dir, "dir", EntryType.DIRECTORY)
            else -> throw FsException(FsError.NOT_FOUND, "missing")
        }
        override fun list(dir: Location) = Listing(if (dir == this.dir && deleted.isEmpty()) listOf(stat(item)) else emptyList())
        override fun parent(location: Location) = if (location == item) dir else null
        override fun child(dir: Location, name: String) = this.dir.copy(path = "/dir/$name")
        override fun isWebDav(location: Location.Remote) = true
        override fun restoreCollection(original: Location.Remote, isolationName: String) = error("Unexpected restore")
        override fun delete(location: Location, isolationName: String, expected: Entry) = deleteObserved(expected)
        override fun deleteObserved(expected: Entry) {
            assertEquals(stat(item), expected)
            deleted += expected
        }
    }

    private abstract class PathAddressed(val base: PathAddressedFs) : FileSystem by base

    /** Deletes an item as it was listed, after [change]. Returns whether it is gone. */
    private fun delete(type: EntryType, before: Server.() -> Unit = {}, change: Server.() -> Unit): Boolean {
        val server = Server(type).apply(before).also(FileSystems::register)
        val seen = server.list(server.dir).entries.single()
        server.change()
        val spec = try {
            runBlocking { Operations.prepareDelete(listOf(seen)) }
        } catch (e: FsException) {
            assertEquals("Item changed. Kept item", e.userMessage)
            return false
        }
        val job = FakeJobContext()
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals("${job.results}", server.deleted.size == 1, job.results.single().outcome == ItemOutcome.DONE)
        return server.deleted.size == 1
    }

    /** Apache marks the tag as weak for a second after a change, and then sends the same tag as strong. */
    @Test fun anItemListedJustAfterAChangeCanBeDeletedWithoutRefresh() {
        for (type in listOf(EntryType.FILE, EntryType.DIRECTORY)) {
            assertTrue("$type", delete(type) { tag = "\"a\"" })
            assertTrue("$type", delete(type) {})
            assertFalse("$type: another tag", delete(type) { tag = "\"b\"" })
            assertFalse("$type: another weak tag", delete(type) { tag = "W/\"b\"" })
            assertFalse("$type: another time", delete(type) { tag = "\"a\""; time = 2_000 })
            assertFalse("$type: no time", delete(type, { time = null }) { tag = "\"a\"" })
            assertFalse("$type: not a tag", delete(type, { tag = "W/a" }) { tag = "a" })
        }
    }

    private enum class Lost { BEFORE_THE_MOVE, FOR_GOOD, AFTER_THE_MOVE }

    /** The upload is complete, but the connection is lost while it gets its final name. */
    @Test fun aSpareCopyAfterALostConnectionIsNamed() {
        for (move in listOf(false, true)) for (lost in Lost.entries) {
            val dest = Files.createDirectory(root.resolve("$lost-$move"))
            val file = Files.writeString(root.resolve("file"), "source")
            FileSystems.register(TransferTestFs(root))
            var gone = false
            val base = PathAddressedFs()
            FileSystems.register(object : PathAddressed(base) {
                private fun <T> ask(answer: () -> T): T = if (gone) throw FsException(FsError.DISCONNECTED, "Connection lost") else answer()
                override fun stat(location: Location) = ask { base.stat(location) }
                override fun list(dir: Location) = ask { base.list(dir) }
                override fun deleteObserved(expected: Entry) = ask { base.delete(expected.location) }
                override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location {
                    if (lost == Lost.AFTER_THE_MOVE) base.publishNoReplace(staged, newName)
                    gone = lost == Lost.FOR_GOOD
                    throw FsException(FsError.DISCONNECTED, "Connection lost")
                }
            })
            val job = FakeJobContext()
            val spec = JSONObject().put("sources", JSONArray().put(file.loc().toJson())).put("dest", base.at(dest).toJson()).put("move", move)
            runBlocking { TransferJob.run(spec, job) }
            val result = job.results.single()
            val where = "$lost, move: $move: $result"
            assertEquals(where, ItemOutcome.FAILED, result.outcome)
            assertEquals(where, "source", Files.readString(file))
            val left = dest.toFile().list()!!.single()
            assertEquals(where, "source", Files.readString(dest.resolve(left)))
            assertEquals(where, lost != Lost.AFTER_THE_MOVE, left.startsWith(".fx-stage-"))
            if (left.startsWith(".fx-stage-")) assertEquals(where, "Connection lost. Check $left.", result.message)
            else assertFalse(where, ".fx-stage-" in result.message.orEmpty())
        }
    }
}
