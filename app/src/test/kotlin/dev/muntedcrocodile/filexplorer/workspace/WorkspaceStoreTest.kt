// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.LocalNetwork
import dev.muntedcrocodile.filexplorer.remote.LocalNetworkBlocked
import dev.muntedcrocodile.filexplorer.remote.Protocol
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

class WorkspaceStoreTest {
    private val a = Location.Local("/a")
    private val b = Location.Local("/b")
    private val c = Location.Local("/c")

    /** Only a tap on a bookmark or Retry may lead to Android's question. */
    @Test fun onlyATapMarksTheListingThatItStarts() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val conn = Connection("lan", Protocol.SFTP, "NAS", "192.168.1.20")
        val tries = AtomicInteger()
        LocalNetwork.missing = { true }
        LocalNetwork.defaultNetwork = { listOf(java.net.InetAddress.getByName("192.168.1.2") to 24) }
        LocalNetwork.hosts.set(1)
        try {
            val store = WorkspaceStore(scope) { _, _ ->
                tries.incrementAndGet()
                LocalNetwork.connecting(conn) {
                    throw FsException(FsError.DISCONNECTED, "No answer", LocalNetworkBlocked(null))
                }
            }
            suspend fun failed(id: String) = store.dirs.first { it[id]?.error != null && it[id]?.loading == false }
            suspend fun refused(id: String) {
                LocalNetwork.question.first { it != null }!!.answer.complete(false)
                LocalNetwork.question.first { it == null }
                failed(id)
            }
            withTimeout(10_000) {
                val home = store.openTab(a)
                val restored = store.openTab(Location.Remote("lan", "/a"))
                failed(restored)
                assertTrue(store.dirs.value[restored]!!.error!!.userMessage.endsWith("Choose Retry to allow it."))
                store.refresh(restored); failed(restored)
                store.invalidate(); failed(restored)
                store.refreshShowing(null); failed(restored)
                store.activate(home); store.activate(restored); failed(restored)
                store.navigate(restored, Location.Remote("lan", "/b")); failed(restored)
                assertNull(LocalNetwork.question.value)
                assertTrue(tries.get() >= 5)

                store.refresh(restored, tapped = true); refused(restored)
                val before = tries.get()
                store.refresh(restored); failed(restored)
                assertNull("Refused, so nothing asks again by itself", LocalNetwork.question.value)
                assertTrue(tries.get() > before)
                // The bookmark of the tab that is on screen already, of a hidden one, and of none.
                store.activate(restored, tapped = true); refused(restored)
                store.activate(home); store.activate(restored, tapped = true); refused(restored)
                refused(store.openTab(Location.Remote("lan", "/c"), tapped = true))
            }
        } finally {
            scope.cancel()
            LocalNetwork.missing = { false }
            LocalNetwork.defaultNetwork = { emptyList() }
            LocalNetwork.hosts.set(0)
        }
    }

    @Test fun blockingListingCannotOverwriteNewerRefreshOrRoundTrip() = runBlocking {
        for (roundTrip in listOf(false, true)) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val calls = AtomicInteger()
            val store = WorkspaceStore(scope) { _, _ ->
                val stale = calls.getAndIncrement() == 0
                if (stale) {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                Listing(emptyList(), note = if (stale) "old" else "new")
            }
            try {
                val id = store.openTab(a)
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val original = store.loading(id)!!
                if (roundTrip) {
                    store.navigate(id, b)
                    store.navigate(id, a)
                } else store.refresh(id)
                withTimeout(5000) { store.dirs.first { it[id]?.note == "new" } }
                release.countDown()
                original.join()
                assertEquals("new", store.dirs.value[id]?.note)
                assertNull(store.loading(id))
            } finally { release.countDown(); scope.cancel() }
        }
    }

    @Test fun closingTabCancelsAndForgetsBlockedProvider() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = WorkspaceStore(scope) { _, dir ->
            if (dir == b) { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
            Listing(emptyList())
        }
        try {
            val first = store.openTab(a)
            val id = store.openTab(b)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNull(store.dirs.value[first])
            val load = store.loading(id)!!
            store.closeTab(id)
            assertTrue(load.isCancelled)
            assertNull(store.loading(id))
            release.countDown()
            load.join()
            assertEquals(setOf(first), store.dirs.value.keys)
        } finally { release.countDown(); scope.cancel() }
    }

    @Test fun navigationWaitsForMatchingShellAndKeepsHistoryOnRejection() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            store.requestShell = { _, _ -> true }
            val id = store.openTab(a)
            fun tab() = store.state.value.tab(id)!!
            store.shellReport(id, false, "/a", true)
            store.navigate(id, b)
            store.navigate(id, c)
            assertEquals(mapOf(id to c), store.pendingTargets.value)
            store.shellReport(id, true, "/a", true)
            assertEquals(a, tab().location)
            store.shellReport(id, false, "/a", true)
            store.shellReport(id, false, "/a", true)
            assertEquals(a, tab().location)
            assertTrue(tab().back.isEmpty())
            assertTrue(store.pendingTargets.value.isEmpty())
            store.navigate(id, c)
            store.shellReport(id, false, "/c", true)
            assertEquals(listOf(a), tab().back)
            store.back(id)
            assertTrue(tab().forward.isEmpty())
            store.shellReport(id, false, "/a", true)
            assertEquals(listOf(c), tab().forward)
            store.forward(id)
            store.shellReport(id, false, "/a", false)
            assertEquals(listOf(c), tab().forward)
            store.shellReport(id, false, "/b", true)
            assertEquals(b, tab().location)
        } finally { scope.cancel() }
    }

    @Test fun cancelKeepsConfirmedLocationAndDropsReveal() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            store.requestShell = { _, _ -> true }
            var rejected = 0
            store.onRejected = { rejected++ }
            val id = store.openTab(a)
            store.shellReport(id, false, "/a", true)
            store.navigate(id, b, Location.Local("/b/x"))
            assertNull(store.ticket(id))
            store.cancelPending(id)
            assertTrue(store.pendingTargets.value.isEmpty())
            assertNotNull(store.ticket(id))
            // A late report for the abandoned request is neither a rejection nor a reveal.
            store.shellReport(id, false, "/a", true)
            val tab = store.state.value.tab(id)!!
            assertEquals(a, tab.location)
            assertTrue(tab.back.isEmpty())
            assertEquals(0, rejected)
            assertTrue(store.reveals.value.isEmpty())
            // The abandoned cd completes later: the shell really is in /b, so the tab follows it.
            store.shellReport(id, false, "/b", true)
            val moved = store.state.value.tab(id)!!
            assertEquals(b, moved.location)
            assertEquals(listOf(a), moved.back)
            assertEquals(0, rejected)
            assertTrue(store.reveals.value.isEmpty())
        } finally { scope.cancel() }
    }

    @Test fun shellThatMovedElsewhereWhilePendingIsFollowed() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            store.requestShell = { _, _ -> true }
            val id = store.openTab(a)
            store.navigate(id, b)
            store.shellReport(id, true, "/c", true)
            store.shellReport(id, false, "/c", true)
            val tab = store.state.value.tab(id)!!
            assertEquals(c, tab.location)
            assertEquals(listOf(a), tab.back)
            assertTrue(store.pendingTargets.value.isEmpty())
        } finally { scope.cancel() }
    }

    @Test fun rebindReplacesOnlyTheConfirmedLocationWithoutHistory() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            val stale = Location.Remote("conn", "/docs", "sftp://me@old", "old")
            val fresh = stale.copy(label = "sftp://me@new", fingerprint = "new")
            val id = store.openTab(a)
            store.navigate(id, stale)
            fun tab() = store.state.value.tab(id)!!
            // Another connection, a changed path, an unconfirmed tab location or a missing identity are refused.
            store.rebind(id, stale, Location.Remote("other", "/docs", "sftp://x", "new"))
            store.rebind(id, stale, fresh.copy(path = "/elsewhere"))
            store.rebind(id, stale.copy(path = "/other"), fresh.copy(path = "/other"))
            store.rebind(id, stale, fresh.copy(fingerprint = null))
            assertEquals(stale, tab().location)
            store.rebind(id, stale, fresh)
            assertEquals(fresh, tab().location)
            assertEquals(listOf(a), tab().back)
        } finally { scope.cancel() }
    }

    @Test fun legacyRebindMovesOnlyHistoryUnderTheConfirmedAddress() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            val legacy = Location.Remote("conn", "/docs", "sftp://u@nas.home", null)
            val member = Location.Archive(legacy.copy(path = "/docs/a.zip"), "dir")
            // Saved on the same profile before it was edited to another address: never confirmed.
            val secret = Location.Remote("conn", "/secret", "sftp://u@10.0.0.5", null)
            val other = Location.Remote("other", "/x", "Other", null)
            val id = store.openTab(a)
            store.navigate(id, secret)
            store.navigate(id, other)
            store.navigate(id, member)
            store.navigate(id, legacy)
            val fresh = legacy.copy(fingerprint = "fp")
            store.rebind(id, legacy, fresh)
            val tab = store.state.value.tab(id)!!
            assertEquals(fresh, tab.location)
            assertEquals(listOf(a, secret, other, Location.Archive(fresh.copy(path = "/docs/a.zip"), "dir")), tab.back)
        } finally { scope.cancel() }
    }

    @Test fun oldAdmissionCannotSurviveReplacementOrAba() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            val id = store.openTab(a)
            val first = store.ticket(id)!!
            val latest = store.ticket(id)!!
            assertFalse(store.current(first))
            assertTrue(store.current(latest))
            store.navigate(id, b)
            store.back(id)
            assertFalse(store.current(latest))
        } finally { scope.cancel() }
    }

    @Test fun latestSaveWaitsForPreviousWriteAndFailuresAreRetryable() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val seen = mutableListOf<String?>()
        val writer = WorkspaceWriter(scope) { snapshot ->
            if (snapshot.active == "first") { entered.countDown(); release.await(5, TimeUnit.SECONDS) }
            if (snapshot.active == "fail") error("write failed")
            seen += snapshot.active
        }
        try {
            writer.save(WorkspaceState(active = "first"))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            writer.save(WorkspaceState(active = "middle"))
            writer.save(WorkspaceState(active = "last"))
            assertEquals(SaveStatus.SAVING, writer.status.value)
            release.countDown()
            withTimeout(5000) { writer.status.first { it == SaveStatus.SAVED } }
            assertEquals(listOf("first", "last"), seen)
            writer.save(WorkspaceState(active = "fail"))
            withTimeout(5000) { writer.status.first { it == SaveStatus.FAILED } }
            writer.save(WorkspaceState(active = "retry"))
            withTimeout(5000) { writer.status.first { it == SaveStatus.SAVED } }
            assertEquals("retry", seen.last())
        } finally { release.countDown(); scope.cancel() }
    }

    @Test fun badEntriesAreDroppedAndTheOriginalIsKept() = runBlocking {
        val dir = Files.createTempDirectory("workspace-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(dir, "workspace.json")
            val good = Tab(location = a)
            val text = JSONObject()
                .put("tabs", org.json.JSONArray().put(good.toJson()).put(JSONObject().put("id", "broken")))
                .put("active", good.id)
                .put("bookmarks", org.json.JSONArray().put(JSONObject().put("name", "B").put("location", b.toJson())))
                .put("presets", JSONObject().put("kept", ViewSettings(showHidden = true).toJson()).put("bad", 5))
                .toString()
            file.writeText(text)
            val store = WorkspaceStore(scope, homePath = { "/home" }) { _, _ -> Listing(emptyList()) }
            store.loadFile(file)
            val s = store.state.value
            assertEquals(listOf(good.id), s.tabs.map { it.id })
            assertEquals(listOf("B"), s.bookmarks.map { it.name })
            assertEquals(setOf("kept"), s.presets.keys)
            assertTrue(s.presets.getValue("kept").showHidden)
            assertTrue(store.notice.value!!.contains("2 saved workspace entries"))
            val aside = dir.listFiles()!!.single { it.name.startsWith("workspace.json.unreadable-") }
            assertEquals(text, aside.readText())
            // The session saves normally; the copy of the original stays.
            store.openTab(c)
            withTimeout(5000) { store.saveStatus.first { it == SaveStatus.SAVED } }
            assertEquals(2, JSONObject(file.readText()).getJSONArray("tabs").length())
            assertEquals(text, aside.readText())
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun droppedHistoryIsReportedAndOnlyTheNewestCopiesAreKept() {
        val dir = Files.createTempDirectory("workspace-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(dir, "workspace.json")
            val tab = Tab(location = a, back = listOf(b)).toJson()
            tab.getJSONArray("back").put(JSONObject().put("type", "from-a-newer-build"))
            val text = JSONObject().put("tabs", org.json.JSONArray().put(tab)).put("active", tab.getString("id")).toString()
            file.writeText(text)
            // One earlier copy is dated in the future (the clock moved back); the new copy still stays.
            for (old in listOf(1L, 2L, 3L, 99_999_999_999_999L)) File(dir, "workspace.json.unreadable-$old").writeText("old $old")
            val store = WorkspaceStore(scope, homePath = { "/home" }) { _, _ -> Listing(emptyList()) }
            store.loadFile(file)
            assertEquals(listOf(b), store.state.value.tabs.single().back)
            assertTrue(store.notice.value!!.contains("1 saved workspace entry"))
            val kept = dir.list()!!.filter { it.startsWith("workspace.json.unreadable-") }.toSet()
            assertEquals(3, kept.size)
            val older = setOf("workspace.json.unreadable-3", "workspace.json.unreadable-99999999999999")
            assertTrue(kept.containsAll(older))
            assertEquals(text, File(dir, (kept - older).single()).readText())
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun wrongTypedTopLevelFieldsCountAsDropped() {
        val dir = Files.createTempDirectory("workspace-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(dir, "workspace.json")
            val text = """{"tabs": {}, "bookmarks": "x"}"""
            file.writeText(text)
            val store = WorkspaceStore(scope, homePath = { "/home" }) { _, _ -> Listing(emptyList()) }
            store.loadFile(file)
            assertEquals(listOf(Location.Local("/home")), store.state.value.tabs.map { it.location })
            assertTrue(store.notice.value!!.contains("2 saved workspace entries"))
            val aside = dir.listFiles()!!.single { it.name.startsWith("workspace.json.unreadable-") }
            assertEquals(text, aside.readText())
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun unreadableWorkspaceIsMovedAsideAndNeverOverwritten() = runBlocking {
        val dir = Files.createTempDirectory("workspace-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(dir, "workspace.json")
            file.writeText("{not json")
            val store = WorkspaceStore(scope, homePath = { "/home" }) { _, _ -> Listing(emptyList()) }
            store.loadFile(file)
            assertEquals(listOf(Location.Local("/home")), store.state.value.tabs.map { it.location })
            assertTrue(store.notice.value!!.contains("could not be read"))
            val aside = dir.listFiles()!!.single { it.name.startsWith("workspace.json.unreadable-") }
            assertEquals("{not json", aside.readText())
            withTimeout(5000) { store.saveStatus.first { it == SaveStatus.SAVED } }
            store.openTab(c)
            withTimeout(5000) { store.saveStatus.first { it == SaveStatus.SAVED } }
            assertEquals("{not json", aside.readText())
            assertEquals(2, JSONObject(file.readText()).getJSONArray("tabs").length())
        } finally { scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun unreadableWorkspaceThatCannotBeMovedIsNeverWritten() {
        val dir = Files.createTempDirectory("workspace-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val file = File(dir, "workspace.json")
            file.writeText("{not json")
            assertTrue(dir.setWritable(false))
            // Root ignores directory permissions; the case cannot be staged there.
            val probe = File(dir, "probe")
            org.junit.Assume.assumeFalse(runCatching { probe.createNewFile() }.getOrDefault(false).also { if (it) probe.delete() })
            val store = WorkspaceStore(scope, homePath = { "/home" }) { _, _ -> Listing(emptyList()) }
            store.loadFile(file)
            assertTrue(store.notice.value!!.contains("not saved this session"))
            store.openTab(c)
            store.retrySave()
            Thread.sleep(200)
            assertEquals("{not json", file.readText())
            assertEquals(listOf("workspace.json"), dir.list()!!.toList())
        } finally { dir.setWritable(true); scope.cancel(); dir.deleteRecursively() }
    }

    @Test fun failedTemporaryWriteLeavesPreviousWorkspaceReadable() {
        val dir = Files.createTempDirectory("workspace-test").toFile()
        try {
            val file = File(dir, "workspace.json")
            writeWorkspace(file, WorkspaceState(active = "first"))
            val tmp = File(dir, "workspace.json.tmp")
            assertTrue(tmp.mkdir())
            assertTrue(runCatching { writeWorkspace(file, WorkspaceState(active = "lost")) }.isFailure)
            assertEquals("first", JSONObject(file.readText()).getString("active"))
            assertTrue(tmp.delete())
            writeWorkspace(file, WorkspaceState(active = "retry"))
            assertEquals("retry", JSONObject(file.readText()).getString("active"))
            assertFalse(tmp.exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun revealBelongsToConfirmedNavigationAndCanOnlyBeConsumedOnce() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            val id = store.openTab(a)
            store.requestShell = { _, _ -> true }
            val match = Location.Local("/b/result")
            store.navigate(id, b, match)
            assertNull(store.reveals.value[id])
            store.shellReport(id, false, "/b", true)
            val first = store.reveals.value.getValue(id)
            assertEquals(match, first.target)
            assertEquals(b, first.directory)
            store.navigate(id, b, match)
            store.shellReport(id, false, "/b", true)
            store.consumedReveal(id, first)
            val next = store.reveals.value.getValue(id)
            assertNotSame(first, next)
            store.consumedReveal(id, next)
            assertTrue(store.reveals.value.isEmpty())
        } finally { scope.cancel() }
    }

    @Test fun entriesSharingALocationAreShownOnceAndReported() = runBlocking {
        val message = "Some entries have the same address and are shown once."
        val first = Entry(Location.Local("/a/c\uFFFD"), "c\uFFFD", EntryType.FILE, size = 1)
        val other = Entry(Location.Local("/a/d"), "d", EntryType.FILE)
        for ((note, expected) in listOf(null to message, "Server note" to "Server note; $message",
            "Partial folder." to "Partial folder. $message")) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val store = WorkspaceStore(scope) { _, _ -> Listing(listOf(first, other, first.copy(size = 2)), note = note) }
                val id = store.openTab(a)
                val dir = withTimeout(5000) { store.dirs.first { it[id]?.loading == false } }.getValue(id)
                assertEquals(listOf(first, other), dir.entries)
                assertFalse(dir.complete)
                assertEquals(expected, dir.note)
            } finally { scope.cancel() }
        }
    }

    @Test fun sharedAddressShowsTheEntryThatOperationsWillReach() = runBlocking {
        val folder = Location.Remote("duplicate-details", "/a")
        fun entry(name: String, size: Long) = Entry(folder.copy(path = "/a/$name"), name, EntryType.FILE, size = size)
        val lossy = entry("c\uFFFD", 1)
        val gone = entry("gone", 2)
        val single = entry("single", 3)
        // The server resolves the shared address to the second file.
        val reached = lossy.copy(size = 9, modified = 5000)
        val asked = CopyOnWriteArrayList<Location>()
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location is Location.Remote && location.connectionId == folder.connectionId
            override fun stat(location: Location): Entry {
                asked.add(location)
                return if (location == lossy.location) reached else throw FsException(FsError.NOT_FOUND, "gone")
            }
        })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(listOf(lossy, single, gone, reached, gone, lossy)) }
            val id = store.openTab(folder)
            val dir = withTimeout(5000) { store.dirs.first { it[id]?.loading == false } }.getValue(id)
            assertEquals(listOf(reached, single, gone), dir.entries)
            assertEquals(setOf(lossy.location, gone.location), asked.toSet())
            assertEquals(2, asked.size)
        } finally { scope.cancel() }
    }

    @Test fun numericRunsCompareWithoutOverflowOrLosingTies() {
        val values = listOf("x002a", "x2a", "X2b", "x10", "x" + "1".repeat(30), "x" + "9".repeat(30))
        assertEquals(values, values.reversed().sortedWith(Sorting::naturalCompare))
    }
}
