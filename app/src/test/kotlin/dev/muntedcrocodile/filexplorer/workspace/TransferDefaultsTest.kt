// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** What a copy or move starts with, through the workspace store, its saved file and a restart. */
class TransferDefaultsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val file by lazy { File(tmp.root, "workspace.json") }

    @After fun stop() = scope.cancel()

    private fun open() = WorkspaceStore(scope, homePath = { "/start" }) { _, _ -> Listing(emptyList()) }.also { it.loadFile(file) }
    private suspend fun WorkspaceStore.saved() { withTimeout(5000) { saveStatus.first { it == SaveStatus.SAVED } } }

    @Test fun startsWithWhatTheDialogAlwaysOffered() =
        assertEquals(TransferDefaults(keepTimes = true, keepPermissions = true, verify = false), WorkspaceState().transfer)

    /** The fields that 0.2.1 saved, none of them at its default. */
    @Test fun aFileWithoutThemLoadsWithTheDefaultsAndLosesNothing() = runBlocking {
        val old = """{"tabs":[
            {"id":"one","location":{"k":"local","path":"/a"},"back":[{"k":"local","path":"/b"}],"forward":[],"overrides":{"showHidden":false}},
            {"id":"two","location":{"k":"local","path":"/c"},"back":[],"forward":[],"overrides":{}}],
            "active":"two","split":"one","defaults":{"utc":true,"sortKey":"SIZE"},
            "bookmarks":[{"name":"B","location":{"k":"local","path":"/b"}}],"presets":{"P":{"utc":true}}}"""
        file.writeText(old)
        val store = open()
        val before = store.state.value
        assertNull(store.notice.value)
        assertEquals(TransferDefaults(), before.transfer)
        assertEquals(listOf("one", "two"), before.tabs.map { it.id })
        assertEquals(listOf(Location.Local("/b")), before.tabs[0].back)
        assertEquals(false, before.tabs[0].overrides.showHidden)
        assertEquals("two" to "one", before.active to before.split)
        assertEquals(true to SortKey.SIZE, before.defaults.utc to before.defaults.sortKey)
        assertEquals(listOf(Bookmark("B", Location.Local("/b"))), before.bookmarks)
        assertEquals(setOf("P"), before.presets.keys)
        assertEquals(listOf("workspace.json"), tmp.root.list()!!.toList())
        // The first change writes the new file, and only the change differs after a restart.
        store.changeTransfer { TransferDefaults(verify = true) }
        store.saved()
        assertEquals(before.copy(transfer = TransferDefaults(verify = true)), open().state.value)
    }

    @Test fun eachSwitchIsKeptAcrossARestart() = runBlocking {
        for (next in listOf(TransferDefaults(keepTimes = false), TransferDefaults(keepPermissions = false),
            TransferDefaults(verify = true), TransferDefaults(false, false, true), TransferDefaults())) {
            val store = open()
            store.changeTransfer { next }
            store.saved()
            assertEquals(next, open().state.value.transfer)
        }
    }

    @Test fun aMissingSwitchTakesItsDefault() =
        assertEquals(TransferDefaults(keepTimes = false), TransferDefaults.fromJson(JSONObject("""{"keepTimes":false}""")))

    @Test fun unreadableOnesAreReportedAndNothingElseIsLost() {
        file.writeText("""{"tabs":[{"id":"one","location":{"k":"local","path":"/a"}}],"active":"one","transfer":5}""")
        val store = open()
        assertEquals(TransferDefaults(), store.state.value.transfer)
        assertEquals(listOf("one"), store.state.value.tabs.map { it.id })
        assertNotNull(store.notice.value)
    }

    @Test fun aDamagedSwitchIsReportedAndTheOthersAreKept() {
        for (damaged in listOf("\"yes\"", "1", "null", "{}")) {
            file.writeText("""{"tabs":[],"transfer":{"keepTimes":false,"verify":$damaged}}""")
            val store = open()
            assertEquals(damaged, TransferDefaults(keepTimes = false), store.state.value.transfer)
            assertNotNull(damaged, store.notice.value)
        }
    }

    @Test fun twoChangesAtOnceBothCount() {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = WorkspaceStore(scope)
            val done = java.util.concurrent.CountDownLatch(1)
            val other = Thread { store.changeTransfer { it.copy(verify = true) }; done.countDown() }
            store.changeTransfer {
                other.start()
                done.await(300, java.util.concurrent.TimeUnit.MILLISECONDS) // It has to wait for this change.
                it.copy(keepTimes = false)
            }
            other.join()
            assertEquals(TransferDefaults(keepTimes = false, verify = true), store.state.value.transfer)
        } finally { scope.cancel() }
    }
}
