// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.archive.PasswordNeeded
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** C-8: a member pre-read, its password prompt and the retry stay bound to the tab's navigation. */
class PasswordGateTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = WorkspaceStore(scope, homePath = { "/home" }) { _, _ -> Listing(emptyList()) }
    private val archive = Location.Local("/data/secret.zip")
    private val member = Entry(Location.Archive(archive, "note.txt"), "note.txt", EntryType.FILE, synthetic = setOf("encrypted"))
    private val locked = FsException(FsError.AUTH, "secret.zip is password protected", PasswordNeeded(archive, false))

    private val front = FrontView(Page.EXPLORE, null, tabShown = true)

    @After fun stop() = scope.cancel()

    @Test fun unchangedTabIsAskedAndMayStoreThePassword() = runBlocking {
        val tab = store.openTab(Location.Archive(archive, ""))
        val ticket = store.ticket(tab)!!
        val gate = passwordGate(store, ticket, listOf(member), front, { front }) { locked }
        assertEquals(archive, (gate as PasswordGate.Ask).needed.container)
        assertTrue(mayStorePassword(store, DialogRequest.ArchivePassword(archive, false, tab, ticket)))
        // A plain member is not read at all.
        val plain = member.copy(synthetic = emptySet())
        assertSame(PasswordGate.Run, passwordGate(store, ticket, listOf(plain), front, { front }) { fail("read"); null })
    }

    @Test fun navigatingDuringThePreReadOpensNothing() = runBlocking {
        val tab = store.openTab(Location.Archive(archive, ""))
        val ticket = store.ticket(tab)!!
        val asked = passwordGate(store, ticket, listOf(member), front, { front }) { store.navigate(tab, Location.Local("/data")); locked }
        assertSame(PasswordGate.Stale, asked)
        assertSame(PasswordGate.Stale, passwordGate(store, ticket, listOf(member), front, { front }) { null })
        // A prompt that was already open cannot store a password for the old navigation.
        assertFalse(mayStorePassword(store, DialogRequest.ArchivePassword(archive, false, tab, ticket)))
    }

    @Test fun closingTheTabDuringThePreReadStoresNoPassword() = runBlocking {
        val keep = store.openTab(Location.Local("/data"))
        val tab = store.openTab(Location.Archive(archive, ""))
        val ticket = store.ticket(tab)!!
        val gate = passwordGate(store, ticket, listOf(member), front, { front }) { store.closeTab(tab); locked }
        assertSame(PasswordGate.Stale, gate)
        assertFalse(mayStorePassword(store, DialogRequest.ArchivePassword(archive, false, tab, ticket)))
        // The listing prompt (no ticket) also refuses a closed tab, and accepts a live one.
        assertFalse(mayStorePassword(store, DialogRequest.ArchivePassword(archive, false, tab)))
        assertTrue(mayStorePassword(store, DialogRequest.ArchivePassword(archive, false, keep)))
    }
}
