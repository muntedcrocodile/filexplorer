// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinuxFilesTest {
    @get:Rule val temp = TemporaryFolder()

    private class Entry(val name: String, val type: Char = '0', val text: String = "", val link: String = "", val mode: Int = 493)

    private fun tar(vararg entries: Entry): ByteArray {
        val out = ByteArrayOutputStream()
        for (e in entries) {
            val h = ByteArray(512)
            fun put(at: Int, s: String) = s.toByteArray().copyInto(h, at)
            val data = e.text.toByteArray()
            put(0, e.name); put(100, "%07o".format(e.mode)); put(124, "%011o".format(data.size))
            h[156] = e.type.code.toByte(); put(157, e.link); put(148, "        ")
            put(148, "%06o".format(h.sumOf { it.toInt() and 255 })); h[154] = 0
            out.write(h); out.write(data); out.write(ByteArray((512 - data.size % 512) % 512))
        }
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    private fun system(world: String = "busybox\n") = tar(
        Entry("bin", '5'), Entry("bin/busybox", text = "program"), Entry("bin/sh", '2', link = "/bin/busybox"),
        Entry("etc", '5'), Entry("etc/apk", '5'), Entry("etc/apk/world", text = world, mode = 420),
        Entry("usr", '5'), Entry("usr/share", '5'), Entry("usr/share/filexplorer", '5'),
        Entry("usr/share/filexplorer/world", text = world, mode = 420),
    )

    /** Where the names of lost programs are kept. */
    private val lost by lazy { File(temp.root, "lost") }

    private class Stopped : RuntimeException()

    private fun complete(root: File) {
        assertEquals("program", File(root, "bin/sh").readText())
        assertTrue(File(root, "bin/busybox").canExecute())
        assertEquals("../bin/busybox", Files.readSymbolicLink(File(root, "bin/sh").toPath()).toString())
    }

    @Test fun anInterruptionAtAnyStepLeavesAWholeSystemOrNoneAndTheNextStartRepairsIt() {
        val home = temp.newFolder("home").also { File(it, "mine").writeText("mine") }
        var steps = Int.MAX_VALUE
        var stop = 0
        while (stop < steps) {
            val base = File(temp.root, "linux$stop")
            lost.delete()
            LinuxFiles(base, "one", lost, { system("busybox\nold-base\n").inputStream() }).prepare()
            File(base, "one/etc/apk/world").writeText("busybox\nold-base\ngit=2.52.0-r0\n")
            File(base, "one/usr/local/bin").mkdirs()
            File(base, "one/usr/local/bin/bun").writeText("bun")
            Files.createSymbolicLink(File(base, "one/home").toPath(), home.toPath())
            var done = 0
            val interrupted = LinuxFiles(base, "two", lost, { system().inputStream() }) { if (done++ == stop) throw Stopped() }
            try { interrupted.prepare(); steps = done } catch (_: Stopped) { }
            if (interrupted.root.isDirectory) complete(interrupted.root) else complete(File(base, "one"))
            // The app starts a shell in it without a second look, so nothing may be left to do.
            if (interrupted.ready) assertEquals(listOf("git", "+bun"), interrupted.missingPrograms())

            val next = LinuxFiles(base, "two", lost, { system().inputStream() })
            next.prepare()
            complete(next.root)
            assertEquals("stopped at $stop", setOf("two"), base.list()!!.toSet())
            assertEquals(listOf("git", "+bun"), next.missingPrograms())
            assertTrue(next.ready)
            assertEquals("mine", File(home, "mine").readText())
            stop++
        }
        assertTrue(steps > 10)
    }

    @Test fun removingNeverFollowsLinksAndAnInterruptedRemovalIsFinishedLater() {
        val outside = temp.newFolder("outside").also { File(it, "photo").writeText("photo") }
        val base = File(temp.root, "linux")
        var stopAt = ""
        val files = LinuxFiles(base, "one", lost, { system().inputStream() }) { if (it == stopAt) throw Stopped() }
        assertEquals(0, files.size())
        files.prepare()
        val size = files.size()
        assertTrue(size > 0)
        Files.createSymbolicLink(File(files.root, "folder").toPath(), outside.toPath())
        Files.createSymbolicLink(File(files.root, "file").toPath(), File(outside, "photo").toPath())
        Files.createSymbolicLink(File(base, "beside").toPath(), outside.toPath())
        assertEquals("links count for nothing", size, files.size())
        val closed = File(files.root, "closed").apply { mkdir(); File(this, "x").writeText("x") }
        Files.setPosixFilePermissions(closed.toPath(), emptySet())
        stopAt = "delete"
        try { files.remove(); fail() } catch (_: Stopped) { }
        assertFalse(files.ready)
        assertTrue(files.wasRemoved)
        stopAt = ""
        files.remove()
        assertEquals(0, files.size())
        assertEquals("photo", File(outside, "photo").readText())
        assertEquals(setOf("removed", "beside"), base.list()!!.toSet())
        files.prepare()
        assertFalse(files.wasRemoved)
        complete(files.root)
    }

    @Test fun programsStayOnTheListUntilTheyAreBack() {
        val base = File(temp.root, "linux")
        LinuxFiles(base, "one", lost, { system().inputStream() }).prepare()
        File(base, "one/etc/apk/world").writeText("busybox\ngit\npython3\n\$(reboot)\n")
        val two = LinuxFiles(base, "two", lost, { system().inputStream() }).apply { prepare() }
        repeat(2) { assertEquals(listOf("git", "python3"), two.missingPrograms()) }

        // A second update before the user did anything, and with one program back.
        File(two.root, "etc/apk/world").writeText("busybox\npython3\njq\n")
        val three = LinuxFiles(base, "three", lost, { system().inputStream() }).apply { prepare() }
        assertEquals(listOf("git", "python3", "jq"), three.missingPrograms())
        assertTrue(Linux.lostPrograms(three.missingPrograms() + "+bun")!!.contains("Missing: git, python3, jq, Bun."))

        File(three.root, "etc/apk/world").writeText("busybox\ngit\npython3\njq\n")
        assertEquals(emptyList<String>(), three.missingPrograms())
        assertFalse(lost.exists())
        assertNull(Linux.lostPrograms(three.missingPrograms()))
    }

    @Test fun badArchivesAreRefusedAndWriteNothingOutside() {
        val bad = mapOf(
            "way up" to tar(Entry("../x", text = "x")),
            "absolute" to tar(Entry("/x", text = "x")),
            "link out" to tar(Entry("l", '2', link = "../../x")),
            "through a link" to tar(Entry("d", '5'), Entry("l", '2', link = "d"), Entry("l/x", text = "x")),
            "chain of links" to tar(Entry("a", '5'), Entry("a/b", '5'), Entry("s", '2', link = "a/b"), Entry("t", '2', link = "s/../../x")),
            "twice" to tar(Entry("x", text = "1"), Entry("x", text = "2")),
            "device" to tar(Entry("x", '3')),
            "hard link" to tar(Entry("x", text = "1"), Entry("y", '1', link = "x")),
            "cut off" to system().copyOf(1700),
            "damaged" to system().also { it[3] = 'z'.code.toByte() },
        )
        for ((name, archive) in bad) {
            val base = File(temp.root, "bad/$name")
            val files = LinuxFiles(base, "one", lost, { archive.inputStream() })
            try { files.prepare(); fail(name) } catch (_: IOException) { }
            assertFalse(name, files.ready)
            assertEquals(name, 1, File(temp.root, "bad").list()!!.size)
            TarFiles.deleteTree(Paths.get(base.path))
        }
    }

    @Test fun pathsAreTranslatedBothWays() {
        val paths = LinuxPaths(File("/data/app/linux/v1"), listOf(File("/data/app/home"), File("/storage")), mapOf("/sdcard" to "/storage/emulated/0"))
        for ((outside, inside) in mapOf(
            "/data/app/home" to "/data/app/home", "/data/app/home/a b" to "/data/app/home/a b", "/storage/emulated/0/x" to "/storage/emulated/0/x",
            "/data/app/linux/v1" to "/", "/data/app/linux/v1/etc" to "/etc",
        )) {
            assertEquals(inside, paths.inside(outside))
            assertEquals(outside, paths.outside(inside))
        }
        assertEquals("/storage/emulated/0/Music", paths.outside("/sdcard/Music"))
        assertEquals("/data/app/linux/v1/sdcardx", paths.outside("/sdcardx"))
        for (hidden in listOf("/", "/data/app/homework", "/data/app/linux/v10", "/system")) assertNull(hidden, paths.inside(hidden))
        val id = ShellProtocol.Message.CdOk(3, "/etc")
        assertEquals(ShellProtocol.Message.CdOk(3, "/data/app/linux/v1/etc"), paths.outside(id))
    }
}
