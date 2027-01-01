// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.fs.deleteTree
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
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

    /** Like the end of the app: nothing is cleaned up, because only an [Exception] leads to that. */
    private class Stopped : Error()

    private companion object {
        const val ONE = "1.0.0-00000000000a"
        const val TWO = "2.0.0-00000000000b"
        const val THREE = "3.0.0-00000000000c"
    }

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
            LinuxFiles(base, ONE, lost, { system("busybox\nold-base\n").inputStream() }).prepare()
            File(base, "$ONE/etc/apk/world").writeText("busybox\nold-base\ngit=2.52.0-r0\n")
            File(base, "$ONE/usr/local/bin").mkdirs()
            File(base, "$ONE/usr/local/bin/bun").writeText("bun")
            Files.createSymbolicLink(File(base, "$ONE/home").toPath(), home.toPath())
            var done = 0
            val interrupted = LinuxFiles(base, TWO, lost, { system().inputStream() }) { if (done++ == stop) throw Stopped() }
            try { interrupted.prepare(); steps = done } catch (_: Stopped) { }
            if (interrupted.root.isDirectory) complete(interrupted.root) else complete(File(base, ONE))
            // The app starts a shell in it without a second look, so nothing may be left to do.
            if (interrupted.ready) assertEquals(listOf("git", "+bun"), interrupted.missingPrograms())

            val next = LinuxFiles(base, TWO, lost, { system().inputStream() })
            next.prepare()
            complete(next.root)
            assertEquals("stopped at $stop", setOf(TWO), base.list()!!.toSet())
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
        val files = LinuxFiles(base, ONE, lost, { system().inputStream() }) { if (it == stopAt) throw Stopped() }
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

    @Test fun anotherAttemptNeverNeedsRoomForTwoHalfSystems() {
        val base = File(temp.root, "linux")
        fun halves() = base.list().orEmpty().count { it.startsWith("new-") }
        var full = true
        val files = LinuxFiles(base, ONE, lost, { system().inputStream() }) {
            if (it == "unpack") assertEquals("left by the last attempt", 0, halves())
            if (it == "rename" && full) throw IOException("No space left on device")
        }
        repeat(2) { try { files.prepare(); fail() } catch (_: IOException) { assertEquals(0, halves()) } }
        val closed = tar(Entry("closed", '5', mode = 0))
        val unreadable = LinuxFiles(base, ONE, lost, { closed.inputStream() })
        try { unreadable.prepare(); fail() } catch (_: IOException) { assertEquals(0, halves()) }
        var stopped = true
        val interrupted = LinuxFiles(base, ONE, lost, { system().inputStream() }) { if (it == "rename" && stopped) throw Stopped() }
        try { interrupted.prepare(); fail() } catch (_: Stopped) { assertEquals(1, halves()) }
        full = false
        stopped = false
        files.prepare()
        assertTrue(files.ready)
    }

    @Test fun anInterruptedRemovalIsFinishedWithoutBringingAnythingBack() {
        for (stopAt in listOf("rename", "delete")) {
            val base = File(temp.root, "linux-$stopAt")
            var stop = false
            val files = LinuxFiles(base, ONE, lost, { system().inputStream() }) { if (stop && it == stopAt) throw Stopped() }
            files.prepare()
            File(files.root, "etc/apk/world").writeText("busybox\ngit\n")
            stop = true
            try { files.remove(); fail() } catch (_: Stopped) { }
            stop = false
            assertFalse(stopAt, files.ready)
            assertFalse("not behind the user's back", files.prepareUnlessRemoved())
            assertEquals("the rest needs its space no longer", setOf("removed"), base.list()!!.toSet())
            assertFalse(files.ready)
            files.prepare()
            complete(files.root)
            assertTrue(files.ready)
            assertEquals(stopAt, setOf(ONE), base.list()!!.toSet())
            assertEquals("the user removed git on purpose", emptyList<String>(), files.missingPrograms())
            assertFalse("git" in File(files.root, "etc/apk/world").readText())
        }
    }

    @Test fun aSystemInUseIsNotRemovedAndAStartWaitsForARemoval() {
        val base = File(temp.root, "linux")
        val removing = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        var watch = false
        val files = LinuxFiles(base, ONE, lost, { system().inputStream() }) {
            if (watch && it == "delete") { removing.countDown(); goOn.await(20, TimeUnit.SECONDS) }
        }
        files.enter()
        assertFalse(files.remove())
        complete(files.root)
        files.leave()

        watch = true
        var removed = false
        val removal = thread { removed = files.remove() }
        assertTrue(removing.await(20, TimeUnit.SECONDS))
        var entered = false
        val start = thread { files.enter(); entered = true }
        start.join(300)
        assertFalse("the start did not wait", entered)
        goOn.countDown()
        listOf(removal, start).forEach { it.join(20_000) }
        assertTrue(removed && entered)
        complete(files.root)
        assertFalse(files.remove())
    }

    @Test fun onlyFoldersOfTheAppAreDeletedAndNothingBehindALink() {
        val base = File(temp.root, "linux")
        val files = LinuxFiles(base, ONE, lost, { system().inputStream() })
        files.prepare()
        val mine = File(base, "mine").apply { mkdir(); File(this, "x").writeText("x") }
        assertTrue(files.ready)
        files.prepare()
        assertTrue(files.remove())
        assertEquals("x", File(mine, "x").readText())

        val target = temp.newFolder("elsewhere").also { File(it, TWO).mkdir() }
        val link = File(temp.root, "link").also { Files.createSymbolicLink(it.toPath(), target.toPath()) }
        val behind = LinuxFiles(link, ONE, lost, { system().inputStream() })
        for (action in listOf(behind::prepare, { behind.remove(); Unit })) try { action(); fail() } catch (_: IOException) { }
        assertEquals(listOf(TWO), target.list()!!.toList())
    }

    @Test fun filesAreWrittenWithoutTouchingWhatIsThere() {
        val home = temp.newFolder("home")
        val scratch = File(temp.root, "cache")
        val target = File(home, "recommended-install")
        val beside = File(home, "recommended-install.tmp").apply { writeText("mine") }
        ShellFiles.writeOnce(target, "one".toByteArray(), scratch)
        assertEquals("one", target.readText())
        ShellFiles.writeOnce(target, "two".toByteArray(), scratch)
        assertEquals("one", target.readText())
        assertEquals("mine", beside.readText())
        assertEquals(2, home.list()!!.size)
        assertEquals(0, scratch.list()!!.size)

        // The app's own files replace a link, also one that leads to the same text.
        val victim = File(home, "victim").apply { writeText("same") }
        val names = File(scratch, "resolv.conf").also { Files.createSymbolicLink(it.toPath(), victim.toPath()) }
        ShellFiles.writeAtomically(names, "same".toByteArray())
        assertFalse(Files.isSymbolicLink(names.toPath()))
        ShellFiles.writeAtomically(names, "new".toByteArray())
        assertEquals("same", victim.readText())
        assertEquals("new", names.readText())
    }

    @Test fun programsStayOnTheListUntilTheyAreBack() {
        val base = File(temp.root, "linux")
        LinuxFiles(base, ONE, lost, { system().inputStream() }).prepare()
        File(base, "$ONE/etc/apk/world").writeText("busybox\ngit\npython3\n.bun-needs=20261227.1\n\$(reboot)\n")
        val two = LinuxFiles(base, TWO, lost, { system().inputStream() }).apply { prepare() }
        repeat(2) { assertEquals(listOf("git", "python3"), two.missingPrograms()) }

        // A second update before the user did anything, and with one program back.
        File(two.root, "etc/apk/world").writeText("busybox\npython3\njq\n")
        val three = LinuxFiles(base, THREE, lost, { system().inputStream() }).apply { prepare() }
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
            val files = LinuxFiles(base, ONE, lost, { archive.inputStream() })
            try { files.prepare(); fail(name) } catch (_: IOException) { }
            assertFalse(name, files.ready)
            assertEquals(name, 1, File(temp.root, "bad").list()!!.size)
            assertTrue(deleteTree(base))
        }
    }

    @Test fun pathsAreTranslatedBothWays() {
        val paths = LinuxPaths(File("/data/app/linux/v1"), listOf(Bind("/data/app/home"), Bind("/storage"), Bind("/storage/emulated/0", "/sdcard")))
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
        // As for the temporary folder: the app's folder keeps its own path too, and "/tmp" is another name of it.
        val temporary = LinuxPaths(File("/data/app/linux/v1"), listOf(Bind("/data/cache/t"), Bind("/data/cache/t", "/tmp")))
        assertEquals(listOf("-b", "/data/cache/t", "-b", "/data/cache/t:/tmp"), temporary.arguments)
        assertEquals("/data/cache/t/a", temporary.outside("/tmp/a"))
        assertEquals("/data/cache/t/a", temporary.inside("/data/cache/t/a"))
        // A bind inside another one wins, as for PRoot.
        val nested = LinuxPaths(File("/data/app/linux/v1"), listOf(Bind("/dev"), Bind("/data/cache/shm", "/dev/shm")))
        assertEquals("/data/cache/shm/a", nested.outside("/dev/shm/a"))
        assertEquals("/dev/shm/a", nested.inside("/data/cache/shm/a"))
        assertEquals("/dev/shmx", nested.outside("/dev/shmx"))
        val id = ShellProtocol.Message.CdOk(3, "/etc")
        assertEquals(ShellProtocol.Message.CdOk(3, "/data/app/linux/v1/etc"), paths.outside(id))
    }
}
