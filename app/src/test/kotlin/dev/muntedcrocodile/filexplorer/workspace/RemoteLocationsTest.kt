// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Protocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteLocationsTest {
    @get:Rule val folder = TemporaryFolder()
    private val old = Connection("server", Protocol.SFTP, "Server", "old", username = "one")
    private val location = Location.Remote(old.id, "/path", old.address, old.fingerprint)

    @Test fun explicitBookmarkRebindPreservesNestedPathAndLeavesOtherReferencesAlone() {
        val store = ConnectionStore(folder.root, folder.root, null)
        store.save(old)
        val nested = Location.Archive(Location.Archive(location, "inner.zip"), "dir")
        assertTrue(store.matches(nested.remoteOrigin()!!))
        val next = old.copy(username = "two")
        store.save(next)
        assertFalse(store.matches(nested.remoteOrigin()!!))
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val workspace = WorkspaceStore(scope)
            workspace.addBookmark("old", nested)
            workspace.addBookmark("other", location)
            val before = workspace.state.value.bookmarks
            workspace.rebindBookmark(before.first(), nested.rebound(next))
            val current = workspace.state.value.bookmarks
            val rebound = current.first().location
            assertTrue(store.matches(rebound.remoteOrigin()!!))
            assertEquals(next.address + "/path!/inner.zip!/dir", rebound.display)
            assertEquals(before.last(), current.last())
            assertFalse(store.matches(current.last().location.remoteOrigin()!!))
        } finally { scope.cancel() }
    }

    @Test fun removingABookmarkLeavesAnotherOneOfTheSameFolder() = withWorkspace { workspace ->
        workspace.addBookmark("one", Location.Local("/a"))
        workspace.addBookmark("two", Location.Local("/b"))
        val two = workspace.state.value.bookmarks.last()
        workspace.rebindBookmark(two, Location.Local("/a"))
        workspace.removeBookmark(workspace.state.value.bookmarks.last())
        assertEquals(listOf(Bookmark("one", Location.Local("/a"))), workspace.state.value.bookmarks)
    }

    @Test fun aFolderIsShownBesideTheActiveTabWithoutLeavingIt() = withWorkspace { workspace ->
        val a = Location.Local("/a")
        val active = workspace.openTab(a)
        workspace.showBeside(a)
        val second = checkNotNull(workspace.state.value.split) // The active tab cannot be beside itself.
        assertEquals(active, workspace.state.value.active)
        assertEquals(a, workspace.state.value.tab(second)?.location)
        workspace.setSplit(null)
        workspace.showBeside(a)
        workspace.showBeside(a)
        assertEquals(second, workspace.state.value.split)
        assertEquals(2, workspace.state.value.tabs.size)
        workspace.showBeside(Location.Local("/b"))
        assertEquals(Location.Local("/b"), workspace.state.value.run { tab(split) }?.location)
        assertEquals(active, workspace.state.value.active)
    }

    private fun withWorkspace(test: (WorkspaceStore) -> Unit) {
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try { test(WorkspaceStore(scope, { "/" }, { _, _ -> Listing(emptyList()) })) } finally { scope.cancel() }
    }

    @Test fun legacyAddressRequiresExplicitChoiceAndRejectsAnotherProfile() {
        val legacy = location.copy(fingerprint = null)
        assertNull(legacy.remoteOrigin()?.fingerprint)
        assertEquals(location, legacy.rebound(old))
        assertTrue(runCatching { legacy.rebound(old.copy(id = "different")) }.isFailure)
    }
}
