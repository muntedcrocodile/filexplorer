// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import dev.muntedcrocodile.filexplorer.thumbs.DiskThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.FakeCodec
import dev.muntedcrocodile.filexplorer.thumbs.FakeSource
import dev.muntedcrocodile.filexplorer.thumbs.MemoryThumbCache
import dev.muntedcrocodile.filexplorer.thumbs.ThumbKey
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailPipeline
import dev.muntedcrocodile.filexplorer.thumbs.remoteFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RemoteThumbInvalidationTest {
    @get:Rule val tmp = TemporaryFolder()

    private val a = Connection("a", Protocol.SFTP, "A", "host-a", username = "me")
    private val b = Connection("b", Protocol.SMB, "B", "host-b", username = "me", share = "data")
    private val wiped = mutableListOf<String>()
    private val wipedAll = mutableListOf<Set<String>>()
    private val reconnected = mutableListOf<String>()

    private fun scopes() = RemoteThumbScopes(File(tmp.root, "scopes.json"))
    /** A record that is known to cover the disk cache (as after a first start). */
    private fun trusted() = scopes().also { it.wipeIfUntrusted {} }
    private fun loc(c: Connection) = Location.Remote(c.id, "/x", c.address, c.fingerprint)

    private fun invalidation(connections: MutableStateFlow<List<Connection>>, scopes: RemoteThumbScopes, failWipe: Boolean = false) =
        RemoteThumbInvalidation(connections, scopes,
            wipe = { synchronized(wiped) { wiped += it }; if (failWipe) error("killed mid-wipe") },
            wipeAll = { synchronized(wipedAll) { wipedAll += it }; if (failWipe) error("killed mid-wipe") },
            reconnect = { synchronized(reconnected) { reconnected += it } },
            dispatcher = Dispatchers.Unconfined)

    @Test fun wipesOnlyDeletedOrRepointedConnections() = runBlocking {
        val connections = MutableStateFlow(listOf(a, b))
        val job = invalidation(connections, trusted()).start(this)
        connections.value = listOf(a.copy(label = "renamed", startPath = "/x"), b) // cosmetic
        yield()
        connections.value = listOf(a.copy(label = "renamed", startPath = "/x"), b, Connection("c", Protocol.WEBDAV, "C", "host-c")) // added
        yield()
        assertTrue(wiped.isEmpty())
        connections.value = listOf(a.copy(host = "moved"), b) // endpoint changed; c deleted
        yield()
        assertEquals(listOf("a", "c"), wiped.sorted())
        connections.value = listOf(a.copy(host = "moved")) // b deleted
        yield()
        assertEquals(listOf("a", "b", "c"), wiped.sorted())
        connections.value = listOf(a.copy(host = "moved", username = "you")) // account changed
        yield()
        assertEquals(listOf("a", "a", "b", "c"), wiped.sorted())
        assertTrue(reconnected.isEmpty())
        job.cancel()
    }

    @Test fun sessionSettingChangesStopReadsWithoutWiping() = runBlocking {
        val pinned = a.copy(hostKey = TrustedHostKey("ssh-ed25519", "SHA256:abc"))
        val connections = MutableStateFlow(listOf(pinned, b))
        val job = invalidation(connections, trusted()).start(this)
        connections.value = listOf(pinned.copy(hostKey = null), b.copy(smbRequireEncryption = true))
        yield()
        assertTrue(wiped.isEmpty())
        assertEquals(listOf("a", "b"), reconnected.sorted())
        job.cancel()
    }

    @Test fun startReconcilesWhatTheProcessMissed() = runBlocking {
        val recorded = trusted()
        recorded.record(loc(a)) // a was later re-pointed while the app was dead
        recorded.record(loc(b)) // b is unchanged
        recorded.record(loc(Connection("gone", Protocol.SFTP, "G", "host-g"))) // deleted while dead
        val connections = MutableStateFlow(listOf(a.copy(host = "moved"), b))
        val job = invalidation(connections, scopes()).start(this) // fresh instance: reads the file
        yield()
        assertEquals(listOf("a", "gone"), wiped.sorted())
        assertTrue(wipedAll.isEmpty())
        assertEquals(setOf("b"), scopes().recorded.keys)
        job.cancel()
    }

    @Test fun anInterruptedWipeIsRedoneAtTheNextStart() = runBlocking {
        val recorded = trusted()
        recorded.record(loc(a))
        val connections = MutableStateFlow(listOf(a))
        val first = invalidation(connections, recorded, failWipe = true).start(this)
        connections.value = emptyList() // deleted; the wipe dies part-way
        yield()
        first.cancel()
        assertEquals(setOf("a"), scopes().recorded.keys)
        wiped.clear()
        val second = invalidation(MutableStateFlow(emptyList()), scopes()).start(this)
        yield()
        assertEquals(listOf("a"), wiped)
        assertTrue(scopes().recorded.isEmpty())
        second.cancel()
    }

    @Test fun scopeRecordHoldsNoPlainEndpoint() {
        scopes().record(loc(a))
        val text = File(tmp.root, "scopes.json").readText()
        assertFalse(text.contains("host-a"))
        assertFalse(text.contains(a.fingerprint))
    }

    /** A tile of the new server may load while the files of the old one are being deleted. */
    @Test fun whatIsRecordedDuringAWipeStays() {
        val scopes = trusted()
        scopes.record(loc(a))
        val moved = a.copy(host = "moved")
        scopes.wipe("a", current = null) { scopes.record(loc(moved)) }
        assertEquals(mapOf("a" to setOf(DiskThumbCache.sha256(moved.fingerprint))), scopes().recorded)
    }

    // ---- a missing or unreadable record wipes every remote scope ----

    @Test fun aMissingRecordWipesEveryRemoteScopeOnce() = runBlocking {
        val first = invalidation(MutableStateFlow(listOf(a, b)), scopes()).start(this)
        yield()
        assertEquals(listOf(setOf("a", "b")), wipedAll)
        assertTrue(scopes().complete)
        first.cancel()
        val second = invalidation(MutableStateFlow(listOf(a, b)), scopes()).start(this)
        yield()
        assertEquals(1, wipedAll.size)
        assertTrue(wiped.isEmpty())
        second.cancel()
    }

    @Test fun anUnreadableRecordWipesEveryRemoteScopeAndStaysUntrustedUntilThen() = runBlocking {
        val file = File(tmp.root, "scopes.json")
        file.writeText("{\"complete\":true,\"scopes\":{\"a\":[") // torn write
        scopes().record(loc(a)) // tiles load before the start-up wipe: still not trusted on disk
        assertFalse(scopes().complete)
        val failing = invalidation(MutableStateFlow(listOf(a)), scopes(), failWipe = true).start(this)
        yield()
        failing.cancel()
        assertFalse(scopes().complete) // the wipe died: the next start wipes everything again
        wipedAll.clear()
        val job = invalidation(MutableStateFlow(listOf(a)), scopes()).start(this)
        yield()
        assertEquals(listOf(setOf("a")), wipedAll)
        assertTrue(scopes().complete)
        assertEquals(setOf("a"), scopes().recorded.keys) // recorded since; its identity is live
        job.cancel()
    }

    // ---- the wipe of the files and of the running pipeline ----

    private val codec = FakeCodec()
    private val source = FakeSource { codec.bitmap() }
    private val root by lazy { tmp.newFolder("thumbs") }
    private val pipeline by lazy {
        ThumbnailPipeline(MemoryThumbCache(1_000_000, codec::byteCount), DiskThumbCache(root, 1_000_000, codec),
            CoroutineScope(Dispatchers.Unconfined), source.loaders())
    }

    private fun wiping(connections: MutableStateFlow<List<Connection>>, scopes: RemoteThumbScopes) =
        RemoteThumbInvalidation(connections, scopes, pipeline::clearScope, pipeline::clearRemote, dispatcher = Dispatchers.Unconfined)

    /** A file of an earlier process. */
    private fun saved(scope: String) = File(root, "${DiskThumbCache.sha256(scope)}/${DiskThumbCache.sha256("x")}.webp")
        .apply { parentFile!!.mkdirs(); writeText("x") }

    /** A picture of the old server in memory would stay on screen if the wipe only deleted files. */
    @Test fun aRepointedConnectionAlsoLosesThePicturesInMemory() = runBlocking {
        fun show(connection: String) = pipeline.request(remoteFile(connection, "x.jpg"), 64).release()
        val connections = MutableStateFlow(listOf(a, b))
        val job = wiping(connections, trusted()).start(this)
        show("a"); show("b"); show("a"); show("b")
        assertEquals(2, source.started.size) // the second time from memory
        connections.value = listOf(a.copy(host = "moved"), b)
        yield()
        show("b")
        assertEquals(2, source.started.size)
        show("a")
        assertEquals(3, source.started.size)
        job.cancel()
    }

    @Test fun theStartWipesTheFilesOfADeletedConnection() = runBlocking {
        val gone = saved("gone")
        trusted().record(loc(Connection("gone", Protocol.SFTP, "G", "host-g")))
        val job = wiping(MutableStateFlow(emptyList()), scopes()).start(this)
        yield()
        assertFalse(gone.exists())
        assertTrue(scopes().recorded.isEmpty())
        job.cancel()
    }

    @Test fun aWipeThatLeavesFilesKeepsTheRecord() = runBlocking {
        for (trusted in listOf(true, false)) {
            saved("gone")
            (if (trusted) trusted() else scopes()).record(loc(Connection("gone", Protocol.SFTP, "G", "host-g")))
            root.setWritable(false)
            try {
                org.junit.Assume.assumeFalse("running as root", root.canWrite())
                val job = wiping(MutableStateFlow(emptyList()), scopes()).start(this)
                yield()
                assertEquals(setOf("gone"), scopes().recorded.keys)
                assertEquals(trusted, scopes().complete)
                job.cancel()
            } finally {
                root.setWritable(true)
                File(tmp.root, "scopes.json").delete()
            }
        }
    }

    /** Otherwise the next tile would find the scope in memory, and its picture would be saved without a record. */
    @Test fun aRecordThatCouldNotBeWrittenIsWrittenForTheNextTile() {
        val scopes = trusted()
        val blocker = File(tmp.root, "scopes.json.tmp").apply { mkdir() }
        try { scopes.record(loc(a)); fail() } catch (e: java.io.IOException) { /* the tile fails */ }
        assertTrue(scopes().recorded.isEmpty())
        blocker.delete()
        scopes.record(loc(a))
        assertEquals(setOf("a"), scopes().recorded.keys)
    }

    @Test fun withoutARecordOnlyLocalAndDocumentPicturesStay() = runBlocking {
        val kept = listOf(ThumbKey.SCOPE_LOCAL, ThumbKey.SCOPE_DOCUMENT).map(::saved)
        val wiped = listOf("a", "deleted-long-ago").map(::saved)
        pipeline.request(remoteFile("a", "x.jpg"), 64).release()
        val job = wiping(MutableStateFlow(listOf(a)), scopes()).start(this)
        yield()
        assertTrue(kept.all { it.exists() })
        assertTrue(wiped.none { it.exists() })
        pipeline.request(remoteFile("a", "x.jpg"), 64).release()
        assertEquals(2, source.started.size) // gone from memory too
        job.cancel()
    }
}
