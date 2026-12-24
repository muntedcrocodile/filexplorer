// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.File
import java.nio.file.Files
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

    @Test fun rebindReplacesLocationWithoutHistory() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            val stale = Location.Remote("old", "/docs", "Server")
            val fresh = Location.Remote("new", "/docs", "Server")
            val id = store.openTab(a)
            store.navigate(id, stale)
            store.rebind(id, fresh)
            val tab = store.state.value.tab(id)!!
            assertEquals(fresh, tab.location)
            assertEquals(listOf(a), tab.back)
        } finally { scope.cancel() }
    }

    @Test fun legacyRebindMovesSameIdentityHistoryOnly() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = WorkspaceStore(scope) { _, _ -> Listing(emptyList()) }
            val legacy = Location.Remote("conn", "/docs", "Server", null)
            val member = Location.Archive(legacy.copy(path = "/docs/a.zip"), "dir")
            val other = Location.Remote("other", "/x", "Other", null)
            val id = store.openTab(a)
            store.navigate(id, other)
            store.navigate(id, member)
            store.navigate(id, legacy)
            val fresh = legacy.copy(label = "sftp://me@server", fingerprint = "fp")
            store.rebind(id, fresh)
            val tab = store.state.value.tab(id)!!
            assertEquals(fresh, tab.location)
            assertEquals(listOf(a, other, Location.Archive(fresh.copy(path = "/docs/a.zip"), "dir")), tab.back)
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

    @Test fun numericRunsCompareWithoutOverflowOrLosingTies() {
        val values = listOf("x002a", "x2a", "X2b", "x10", "x" + "1".repeat(30), "x" + "9".repeat(30))
        assertEquals(values, values.reversed().sortedWith(Sorting::naturalCompare))
    }
}
