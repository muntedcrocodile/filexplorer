// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.archive.ArchiveErrors
import dev.muntedcrocodile.filexplorer.archive.ArchiveFileSystem
import dev.muntedcrocodile.filexplorer.archive.ArchivePasswords
import dev.muntedcrocodile.filexplorer.archive.ArchiveStaging
import dev.muntedcrocodile.filexplorer.archive.FakeProviderFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.archiveRootOf
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

/** Viewers and the editor read on their own threads, outside the tab's coroutine scope. */
class TabScopedReadTest {
    private fun text(location: Location, tabId: String?) =
        (Documents.open(if (tabId == null) FileSystems.of(location) else sourceFs(location, tabId), location, 1000) as Opened.Text).text

    @Test fun memberOfAStagedWeakRemoteArchiveOpensInItsTab() = runBlocking {
        val root = TestEnv.init()
        val zip = root.resolve("weak.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use {
            it.putNextEntry(java.util.zip.ZipEntry("note.txt"))
            it.write("staged".toByteArray())
            it.closeEntry()
        }
        // Like SFTP or SMB: no inode, device or strong validator, so the copy belongs to the tab.
        val remote = Location.Remote(UUID.randomUUID().toString(), zip.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == remote
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location).copy(inode = null, device = null)
        })
        ArchivePasswords.withTab("weak-tab") { ArchiveStaging.stage(ArchiveStaging.needed(remote)!!) }
        val member = Location.Archive(remote, "note.txt")
        assertNotNull(ArchiveErrors.stagingNeeded(runCatching { text(member, null) }.exceptionOrNull()!!))
        assertEquals("staged", text(member, "weak-tab"))
        // Open with and share stage the member inside the tab's coroutine scope.
        val batch = StagingCache(Files.createTempDirectory(root, "share").toFile()).Batch()
        try {
            val copy = ArchivePasswords.withTab("weak-tab") {
                Opener.stage(member, Long.MAX_VALUE, Opener.StageConsent { _, _ -> true }, batch)
            }
            assertEquals("staged", copy!!.readText())
        } finally { batch.finish(false) }
        ArchiveStaging.clear()
        ArchivePasswords.closeTab("weak-tab")
    }

    @Test fun memberOfAPasswordProtected7zOpensAfterTheTabEntersThePassword() {
        val root = TestEnv.init()
        val file = root.resolve("secret.7z")
        SevenZOutputFile(file.toFile(), "pw".toCharArray()).use { z ->
            z.putArchiveEntry(SevenZArchiveEntry().apply { name = "note.txt" })
            z.write("hidden".toByteArray())
            z.closeArchiveEntry()
        }
        val member = Location.Archive(file.loc(), "note.txt")
        assertNotNull(ArchiveErrors.passwordNeeded(runCatching { text(member, "seven-tab") }.exceptionOrNull()!!))
        ArchivePasswords.set(file.loc(), "pw".toCharArray(), "seven-tab")
        assertNotNull(ArchiveErrors.passwordNeeded(runCatching { text(member, null) }.exceptionOrNull()!!))
        assertEquals("hidden", text(member, "seven-tab"))
        ArchivePasswords.closeTab("seven-tab")
    }

    /** Commons Compress encrypts only 7z content. See fixtures/archive/README.md. */
    @Test fun headerEncrypted7zListsAndOpensOnlyInTheTabThatEnteredThePassword() = runBlocking {
        val root = TestEnv.init()
        val file = root.resolve("header-encrypted.7z")
        javaClass.getResourceAsStream("/fixtures/archive/header-encrypted.7z")!!.use { Files.copy(it, file) }
        val container = file.loc()
        val listing = archiveRootOf(container)
        val member = Location.Archive(container, "note.txt")
        fun list(tabId: String?) = (if (tabId == null) ArchiveFileSystem else ArchivePasswords.scoped(ArchiveFileSystem, tabId))
            .list(listing).entries.map { it.name }
        fun needsPassword(block: () -> Any?) =
            assertNotNull(ArchiveErrors.passwordNeeded(runCatching { block() }.exceptionOrNull()!!))
        // The header itself is encrypted: the listing, not just the read, needs the password.
        needsPassword { list("header-tab") }
        needsPassword { text(member, "header-tab") }
        ArchivePasswords.set(container, "fixture-pw".toCharArray(), "header-tab")
        try {
            assertEquals(listOf("note.txt"), list("header-tab"))
            assertEquals("hidden", text(member, "header-tab"))
            val batch = StagingCache(Files.createTempDirectory(root, "share").toFile()).Batch()
            try {
                val copy = ArchivePasswords.withTab("header-tab") {
                    Opener.stage(member, Long.MAX_VALUE, Opener.StageConsent { _, _ -> true }, batch)
                }
                assertEquals("hidden", copy!!.readText())
            } finally { batch.finish(false) }
            for (other in listOf(null, "other-tab")) {
                needsPassword { list(other) }
                needsPassword { text(member, other) }
            }
        } finally {
            ArchivePasswords.closeTab("header-tab")
        }
    }
}
