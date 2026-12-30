// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.fs.deleteTree
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** The shells' temporary folder is cleared, but never under a running program and never through a link. */
class ShellTempTest {
    private val root = Files.createTempDirectory("shell-temp")
    private val cache = Files.createDirectory(root.resolve("cache"))
    private val outside = Files.createDirectory(root.resolve("outside")).also { Files.writeString(it.resolve("file"), "keep") }
    private val folder: Path = ShellTemp.folder(cache.toFile()).toPath()
    private var others = false
    private var deletes = true
    private val temp = ShellTemp(cache.toFile(), { others }) { if (deletes) it() }

    @After fun clean() { deleteTree(root.toFile()) }

    private fun leave() {
        Files.createDirectories(folder.resolve("a/b"))
        Files.writeString(folder.resolve("a/b/secret"), "x")
    }
    private fun left() = Files.list(cache).use { it.map { path -> path.fileName.toString() }.sorted().toList() }

    @Test fun clearsAtTheStartAndAfterTheLastShell() {
        leave()
        temp.clear()
        assertEquals(emptyList<String>(), left())
        temp.running(1)
        leave()
        temp.running(2)
        temp.running(1)
        assertTrue(Files.exists(folder.resolve("a/b/secret")))
        temp.running(0)
        assertEquals(emptyList<String>(), left())
    }

    @Test fun aNewShellThatHasNotStartedYetClearsNothing() {
        leave()
        temp.running(0)
        assertTrue(Files.exists(folder.resolve("a/b/secret")))
    }

    @Test fun keepsTheFolderWhileAProgramRuns() {
        others = true
        leave()
        temp.clear()
        temp.running(1)
        temp.running(0)
        assertTrue(Files.exists(folder.resolve("a/b/secret")))
        others = false
        temp.clear()
        assertEquals(emptyList<String>(), left())
    }

    @Test fun finishesAnInterruptedClearingAndKeepsTheRestOfTheCache() {
        Files.createDirectory(cache.resolve("staged"))
        leave()
        deletes = false // the app ends right after the folder was moved away
        temp.clear()
        assertFalse(Files.exists(folder))
        assertEquals(2, left().size)
        leave() // a shell of the next process
        deletes = true
        others = true
        temp.clear()
        assertEquals(listOf("shell-tmp", "staged"), left())
    }

    @Test fun neverFollowsALink() {
        leave()
        Files.createSymbolicLink(folder.resolve("a/link"), outside)
        Files.createSymbolicLink(folder.resolve("a/up"), root)
        temp.clear()
        assertEquals(emptyList<String>(), left())
        Files.createSymbolicLink(folder, outside)
        temp.clear()
        assertFalse(Files.exists(folder, LinkOption.NOFOLLOW_LINKS))
        assertEquals(emptyList<String>(), left())
        assertEquals("keep", Files.readString(outside.resolve("file")))
    }

    @Test fun aShellDoesNotStartInAFolderThatWasCleared() {
        leave()
        val inside = folder.resolve("a").toString()
        assertEquals(inside, firstExisting(inside, outside.toString()))
        temp.clear()
        assertEquals(outside.toString(), firstExisting(inside, outside.toString()))
        assertNull("then the home folder", firstExisting(inside, inside))
    }

    @Test fun deletesFoldersThatAProgramLocked() {
        leave()
        Files.setPosixFilePermissions(folder.resolve("a/b"), PosixFilePermissions.fromString("---------"))
        Files.setPosixFilePermissions(folder.resolve("a"), PosixFilePermissions.fromString("r-xr-xr-x"))
        temp.clear()
        assertEquals(emptyList<String>(), left())
    }
}
