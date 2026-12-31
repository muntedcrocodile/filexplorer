// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ConfirmableCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.RESUME_CONFIRMATION
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/**
 * Transfers on storage whose times have a resolution of one or two seconds, as on FAT cards and
 * many servers. The whole job runs within one or two ticks of the storage's clock, so most changes
 * don't show in any time. Source and destination lie in one folder tree, partly under two names.
 * No file may be lost, or replaced without the user's consent.
 */
class CoarseTimeTransferTest {
    private val root = TestEnv.init()

    /** The links go first: deleteRecursively follows them, and "up" leads back to its own folder. */
    private fun removeLinks() { for (link in listOf("shortcut", "up")) Files.deleteIfExists(root.resolve(link)) }

    @After fun cleanup() {
        removeLinks()
        root.toFile().deleteRecursively()
    }

    /** Moves on by [unit] once, before change number [stepAt]. */
    private class Clock(val unit: Long, val stepAt: Int) {
        var changes = 0
        fun change() { changes++ }
        fun stamp(vararg paths: Path) = paths.forEach {
            Files.setLastModifiedTime(it, FileTime.fromMillis(START + if (changes >= stepAt) unit else 0))
        }
        fun stamping(path: Path, out: OutputStream): OutputStream = object : FilterOutputStream(out) {
            override fun write(b: ByteArray, off: Int, len: Int) = this.out.write(b, off, len)
            override fun close() { super.close(); stamp(path) }
        }
    }

    private enum class Kind { SFTP, SMB, WEBDAV, LOCAL }

    /** Folders keep one size, as on ext4. On tmpfs a folder's size would give its changes away. */
    private fun Entry.fixedSize() = if (type == EntryType.DIRECTORY) copy(size = 4096) else this
    private fun Listing.ordered(filesFirst: Boolean, entry: (Entry) -> Entry) =
        copy(entries = entries.map(entry).sortedBy { it.name }.sortedBy { (it.type == EntryType.DIRECTORY) == filesFirst })

    private inner class ServerFs(val clock: Clock, val kind: Kind, val filesFirst: Boolean) : SftpLikeFs() {
        private fun path(l: Location) = Path.of((l as Location.Remote).path)
        private fun look(e: Entry) = when (kind) {
            Kind.SMB -> e.copy(smbWriteTime = e.modified,
                inode = Files.getAttribute(path(e.location), "unix:ino", LinkOption.NOFOLLOW_LINKS) as Long)
            Kind.WEBDAV -> e.copy(etag = "\"${e.modified}-${e.size}\"")
            else -> e
        }.fixedSize()
        override fun capabilities(location: Location) = super.capabilities(location).copy(emptyOnlyDelete = kind != Kind.WEBDAV)
        override fun stat(location: Location) = look(super.stat(location))
        override fun list(dir: Location) = super.list(dir).ordered(filesFirst, ::look)
        override fun openOutput(location: Location): OutputStream {
            clock.change()
            return clock.stamping(path(location), super.openOutput(location))
        }
        override fun createDirectory(dir: Location, name: String): Location.Remote {
            clock.change()
            return super.createDirectory(dir, name).also { clock.stamp(path(it), path(dir)) }
        }
        override fun createFile(dir: Location, name: String): Location.Remote {
            clock.change()
            return super.createFile(dir, name).also { clock.stamp(path(it), path(dir)) }
        }
        override fun delete(location: Location) {
            clock.change()
            check(kind != Kind.WEBDAV || !Files.isDirectory(path(location))) { "WebDAV would delete the folder's contents too" }
            super.delete(location)
            clock.stamp(path(location).parent)
        }
        override fun rename(location: Location, newName: String): Location.Remote {
            clock.change()
            return super.rename(location, newName).also { clock.stamp(path(it).parent) }
        }
        override fun setModified(location: Location, millis: Long): Boolean {
            clock.change()
            return super.setModified(location, millis / clock.unit * clock.unit)
        }
    }

    private inner class CardFs(val clock: Clock, val filesFirst: Boolean) : TransferTestFs(root) {
        private fun path(l: Location) = Path.of((l as Location.Local).path)
        /** The change time is as coarse as the modification time. */
        private fun look(e: Entry) = e.copy(changed = e.modified).fixedSize()
        override fun stat(location: Location) = look(super.stat(location))
        override fun list(dir: Location) = super.list(dir).ordered(filesFirst, ::look)
        override fun openOutput(location: Location): OutputStream {
            clock.change()
            return clock.stamping(path(location), super.openOutput(location))
        }
        override fun createDirectory(dir: Location, name: String): Location {
            clock.change()
            return super.createDirectory(dir, name).also { clock.stamp(path(it), path(dir)) }
        }
        override fun createFile(dir: Location, name: String): Location {
            clock.change()
            return super.createFile(dir, name).also { clock.stamp(path(it), path(dir)) }
        }
        override fun delete(location: Location) {
            clock.change()
            super.delete(location)
            clock.stamp(path(location).parent)
        }
        override fun rename(location: Location, newName: String): Location {
            clock.change()
            return super.rename(location, newName).also { clock.stamp(path(it).parent) }
        }
        override fun setModified(location: Location, millis: Long): Boolean {
            clock.change()
            return super.setModified(location, millis / clock.unit * clock.unit)
        }
        override fun move(location: Location, destDir: Location, newName: String): Location? = null
    }

    private data class Case(
        val from: Kind, val to: Kind, val source: String, val dest: String, val choice: ConflictChoice, val move: Boolean,
        val filesFirst: Boolean, val sameSize: Boolean, val unit: Long, val stepAt: Int, val cutAt: Int,
    )

    /** The files before the job, by path. a/x holds three levels of itself, and b/x is another folder. */
    private fun createFiles(sameSize: Boolean): Map<String, String> {
        removeLinks()
        for (top in listOf("a", "b")) root.resolve(top).toFile().deleteRecursively()
        val files = LinkedHashMap<String, String>()
        for ((i, dir) in listOf("a/x", "a/x/sub/x", "a/x/sub/x/sub/x", "b/x", "b/x/sub/x").withIndex()) {
            Files.createDirectories(root.resolve(dir))
            for ((j, name) in listOf("f", "g").withIndex()) files["$dir/$name"] = "file $i$j" + if (sameSize) "" else "+".repeat(2 * i + j)
        }
        for ((path, text) in files) Files.writeString(root.resolve(path), text)
        for (top in listOf("a", "b")) Files.walk(root.resolve(top)).use { it.toList() }
            .forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(START)) }
        Files.createSymbolicLink(root.resolve("shortcut"), Path.of("a"))
        Files.createSymbolicLink(root.resolve("up"), Path.of("."))
        return files
    }

    /** Runs the job, and once more from its saved state if it stops at save number [Case.cutAt]. */
    private fun transfer(case: Case, spec: JSONObject) {
        fun context(state: JSONObject, recovered: Boolean) =
            FakeJobContext(recovered = recovered, state = state) { _, _ -> ConflictDecision(case.choice, applyToAll = true) }
        val worker = context(JSONObject(), false)
        var saves = 0
        var next: FakeJobContext? = null
        val job = object : JobContext by worker {
            private fun saved() {
                if (next == null && ++saves != case.cutAt) return
                if (next == null) next = context(JSONObject(state.toString()), true).also { it.results.addAll(worker.results) }
                throw CancellationException("The app was stopped")
            }
            override fun saveState() = saved()
            override fun saveState(vararg paths: List<String>) = saved()
            override fun commit(result: ItemResult) { worker.commit(result); saved() }
            override fun commit(result: ItemResult, vararg paths: List<String>) { worker.commit(result, *paths); saved() }
        }
        try {
            runBlocking { TransferJob.run(spec, job) }
        } catch (e: CancellationException) {
            if (next == null) throw e
        }
        val resumed = next ?: return
        while (true) try {
            return runBlocking { TransferJob.run(spec, resumed) }
        } catch (e: FsException) {
            // Some servers can't prove that a folder is still the same one. The user's Resume confirms it.
            val pause = e.cause as? ConfirmableCheckpoint ?: throw e
            resumed.state.put(RESUME_CONFIRMATION, JSONObject().put("given", JSONArray(pause.given + pause.requested)))
        }
    }

    /** Whether the app can tell from the start that a folder would go into or onto itself. */
    private fun refused(case: Case): Boolean {
        val dest = root.toRealPath().relativize(root.resolve(case.dest).toRealPath())
        val overlaps = dest.startsWith(case.source) || dest.resolve("x") == Path.of(case.source)
        // Only local storage shows that two names lead to one folder.
        return case.from == case.to && overlaps && (case.from == Kind.LOCAL || Path.of(case.dest).startsWith(case.source))
    }

    private fun check(case: Case) {
        val before = createFiles(case.sameSize)
        val clock = Clock(case.unit, case.stepAt)
        val card = CardFs(clock, case.filesFirst).also(FileSystems::register)
        val servers = listOf(case.from, case.to).distinct().filter { it != Kind.LOCAL }
            .associateWith { ServerFs(clock, it, case.filesFirst).also(FileSystems::register) }
        check(card.handles(root.loc()))
        fun at(kind: Kind, path: String) = root.resolve(path).let { servers[kind]?.at(it) ?: it.loc() }
        val spec = JSONObject().put("sources", JSONArray().put(at(case.from, case.source).toJson()))
            .put("dest", at(case.to, case.dest).toJson()).put("move", case.move)
        if (refused(case)) {
            assertThrows("$case", FsException::class.java) { transfer(case, spec) }
            assertEquals("$case", 0, clock.changes)
            return
        }
        transfer(case, spec)

        val after = listOf("a", "b").flatMap { top -> Files.walk(root.resolve(top)).use { it.toList() } }
            .filter { Files.isRegularFile(it) }.associate { root.relativize(it).toString() to Files.readString(it) }
        // Replace allows the loss of a file outside the source folder, once the new file is in its place.
        val target = root.toRealPath().relativize(root.resolve(case.dest).toRealPath()).resolve("x").toString()
        val replaced = before.keys.filter { path ->
            val source = case.source + path.removePrefix(target)
            case.choice == ConflictChoice.REPLACE && path.startsWith("$target/") && !path.startsWith(case.source + "/") &&
                source in before && after[path] == before[source]
        }
        val lost = (before - replaced.toSet()).filterValues { it !in after.values }
        assertEquals("$case left $after", emptyMap<String, String>(), lost)
        assertTrue("$case left $after", before.values.containsAll(after.values))
        assertTrue("$case changed nothing", clock.changes > 0 || case.choice == ConflictChoice.SKIP)
        if (case.cutAt == NEVER) assertTrue("$case left $after", after.keys.none { it.substringAfterLast('/').startsWith(".fx-") })
    }

    /** Every route, storage and answer. The other properties take turns. */
    private fun checkAll(stepAt: (Int) -> Int, cutAt: (Int) -> Int) {
        var n = 0
        for ((source, dest) in ROUTES) for ((from, to) in STORAGES) for (choice in ConflictChoice.entries.filter { it != ConflictChoice.CANCEL })
            for (move in listOf(true, false)) {
                n++
                check(Case(from, to, source, dest, choice, move, filesFirst = n % 3 != 0, sameSize = n % 5 < 2,
                    unit = if (n % 7 < 4) 1000 else 2000, stepAt = stepAt(n), cutAt = cutAt(n)))
            }
    }

    @Test fun noFileIsLostWhileTheClockStandsStill() = checkAll({ NEVER }, { NEVER })
    @Test fun noFileIsLostWhenTheClockMovesOnDuringTheJob() = checkAll({ 1 + it % 37 }, { NEVER })
    @Test fun noFileIsLostWhenTheJobIsInterrupted() = checkAll({ if (it % 2 == 0) NEVER else 1 + it % 37 }, { 1 + it % 29 })

    private companion object {
        const val START = 1_700_000_000_000L
        const val NEVER = Int.MAX_VALUE
        /** shortcut is another name for a, and up/a and up/b for a and b. */
        val ROUTES = listOf(
            "a/x" to "up/a", "a/x" to "shortcut/x/sub", "a/x" to "shortcut/x/sub/x/sub", "a/x" to "a/x/sub",
            "a/x" to "up/b", "a/x" to "b", "a/x/sub/x" to "a", "a/x/sub/x" to "up/a", "a/x/sub/x" to "shortcut/x",
            "a/x/sub/x/sub/x" to "up/a",
        )
        val STORAGES = listOf(
            Kind.SFTP to Kind.SFTP, Kind.SMB to Kind.SMB, Kind.WEBDAV to Kind.WEBDAV, Kind.LOCAL to Kind.LOCAL,
            Kind.SFTP to Kind.LOCAL, Kind.LOCAL to Kind.SFTP, Kind.SMB to Kind.LOCAL, Kind.LOCAL to Kind.SMB,
        )
    }
}
