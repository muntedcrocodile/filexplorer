// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.storageVolume
import dev.muntedcrocodile.filexplorer.jobs.ConfirmableCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobRecord
import dev.muntedcrocodile.filexplorer.jobs.RESUME_CONFIRMATION
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.Remote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

/**
 * A restart of the device gives a volume another device number, and the scan of the storage after it
 * gives files another change time, also in the middle of the resumed job (ADR-0013).
 */
class RestartTest {
    private val root = TestEnv.init()
    private val internal = Files.createDirectory(root.resolve("internal"))
    private val card = Files.createDirectory(root.resolve("card"))
    /** The other address of the internal storage. */
    private val sdcard = Files.createSymbolicLink(root.resolve("sdcard"), internal)
    private val phone = Phone().also(FileSystems::register)
    private val server = Server().also(FileSystems::register)
    private var tests = 0
    /** The app was killed, so it can't tidy up any more. */
    private var dead = false
    private fun alive() { if (dead) throw Stop() }

    init { Remote.init(ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null)) }

    @After fun cleanUp() { root.toFile().deleteRecursively() }

    /** What the resumed job read to the end, with the contents then. */
    private val reads = ArrayList<Pair<Path, String>>()
    private fun reading(path: Path, input: InputStream): InputStream = object : FilterInputStream(input) {
        private val digest = MessageDigest.getInstance("SHA-256")
        override fun read(b: ByteArray, off: Int, len: Int) = `in`.read(b, off, len).also { if (it > 0) digest.update(b, off, it) }
        override fun close() { super.close(); reads.add(path to digest.digest().hex()); phone.onRead(path) }
    }

    private inner class Phone : LinkTimesFs(root) {
        val numbers = hashMapOf(internal to 113L, card to 114L)
        /** Real change time at the scan, and the one shown since then. */
        private val scanned = HashMap<Long, Pair<Long, Long>>()
        var looks = 0
        var onLook: (Int) -> Unit = {}
        var onLookAt: (Path) -> Unit = {}
        var onRead: (Path) -> Unit = {}
        var onOpen: (Path) -> Unit = {}

        override fun volume(location: Location): String? {
            val path = Path.of((location as Location.Local).path)
            val (at, name) = listOf(internal to "/storage/emulated/0", sdcard to "/sdcard", card to "/storage/1234-ABCD")
                .firstOrNull { path.startsWith(it.first) } ?: return null
            return storageVolume("$name/${at.relativize(path)}")
        }
        private fun volumeOf(path: Path) = if (path.startsWith(sdcard)) internal else listOf(internal, card).firstOrNull { path.startsWith(it) }
        /** Storage with coarse times shows an edit of [path] only as [time], if at all. */
        fun show(path: Path, time: Long) = super.stat(path.loc()).let { scanned[it.inode!!] = it.changed!! to time }
        override fun capabilities(location: Location) = super.capabilities(location).copy(nativeMove = false)
        override fun move(location: Location, newParent: Location, newName: String): Location? = null
        override fun delete(location: Location) { alive(); super.delete(location) }
        override fun rename(location: Location, newName: String): Location { alive(); return super.rename(location, newName) }
        override fun stat(location: Location): Entry {
            alive()
            onLook(++looks)
            onLookAt(Path.of((location as Location.Local).path))
            return look(location)
        }
        fun look(location: Location): Entry {
            val entry = super.stat(location)
            val time = scanned[entry.inode!!]?.takeIf { it.first == entry.changed }?.second ?: entry.changed
            return entry.copy(device = volumeOf(Path.of((location as Location.Local).path))?.let(numbers::get) ?: entry.device, changed = time)
        }
        fun scan() = root.toFile().walk().filter { it.isFile }.forEach {
            val entry = super.stat(it.toPath().loc())
            val shown = scanned[entry.inode!!]?.takeIf { old -> old.first == entry.changed }?.second ?: entry.changed!!
            scanned[entry.inode!!] = entry.changed!! to shown + 40_000
        }
        override fun openInput(location: Location, offset: Long): InputStream {
            val path = Path.of((location as Location.Local).path)
            onOpen(path)
            return reading(path, super.openInput(location, offset))
        }
        override fun deleteObserved(expected: Entry) {
            val path = Path.of((expected.location as Location.Local).path)
            super.deleteObserved(expected.also { if (it.type == EntryType.FILE && path.parent.fileName.toString() == "from") checkRemoval(path) })
        }
    }

    private inner class Server : SftpLikeFs(id = "server") {
        var offline = false
        override fun stat(location: Location): Entry {
            alive()
            if (offline) throw FsException(FsError.DISCONNECTED, "Offline")
            return super.stat(location)
        }
        override fun delete(location: Location) { alive(); super.delete(location) }
        override fun rename(location: Location, newName: String): Location.Remote { alive(); return super.rename(location, newName) }
        override fun openInput(location: Location, offset: Long) =
            reading(Path.of((location as Location.Remote).path), super.openInput(location, offset))
    }

    private var removed = 0

    /** Never remove a source that was not read again in this run together with an equal copy. */
    private fun checkRemoval(source: Path) {
        val sum = sum(source)
        assertTrue("$source was not read again", source to sum in reads)
        assertTrue("no copy of $source was read again: $reads", reads.any { (path, read) -> path.parent.fileName.toString() == "to" && read == sum && Files.exists(path) && sum(path) == sum })
        removed++
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun sum(file: Path) = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).hex()

    private class Stop : CancellationException("Stopped")

    private class Case(val dir: Path, val from: Path, val to: Path, val spec: JSONObject)

    private fun write(file: Path, text: String) = Files.writeString(file, text)
        .also { Files.setLastModifiedTime(it, FileTime.fromMillis(MODIFIED)) }

    private fun case(move: Boolean, remote: Boolean = false, over: Boolean = false, volume: Path = internal, target: Path = internal, files: List<String> = listOf("a", "b")): Case {
        val name = "case${tests++}"
        val from = Files.createDirectories(volume.resolve("$name/from"))
        val to = Files.createDirectories(target.resolve("$name/to"))
        files.forEach { write(from.resolve(it), "text $it") }
        if (over) write(to.resolve("a"), "older a")
        return Case(from.parent, from, to, JSONObject().put("sources", JSONArray(files.map { from.resolve(it).loc().toJson() }))
            .put("dest", (if (remote) server.at(to) else to.loc()).toJson()).put("move", move))
    }

    private val replace: (Entry, String) -> ConflictDecision = { _, _ -> ConflictDecision(ConflictChoice.REPLACE) }

    private fun resumed(state: JSONObject, results: List<ItemResult>, onConflict: (Entry, String) -> ConflictDecision = replace) =
        FakeJobContext(recovered = true, state = JSONObject(state.toString()), onConflict = onConflict).also { it.results.addAll(results) }

    private fun Path.onSdcard() = sdcard.resolve(internal.relativize(this))

    /** As a paste saves it: with the items and the folder as the user saw them. */
    private fun Case.pasted(): JSONObject {
        var saved: JSONObject? = null
        val submit = Operations.submit
        Operations.submit = { _, _, spec, id -> saved = JSONObject(spec.toString()); id }
        try {
            val accepted = Accepted(Operations.locations(spec.getJSONArray("sources")).map(phone::look), "note", emptyMap(),
                Location.fromJson(spec.getJSONObject("dest")).let { FileSystems.of(it).stat(it) }) { id, send -> send(); id }
            val dest = Location.fromJson(spec.getJSONObject("dest"))
            runBlocking {
                if (spec.getBoolean("move")) Operations.move(accepted, dest, Operations.TransferOptions())
                else Operations.copy(accepted, dest, Operations.TransferOptions())
            }
        } finally {
            Operations.submit = submit
        }
        return requireNotNull(saved).also { assertTrue(it.has("accepted") && it.has("acceptedFolder")) }
    }

    /**
     * Runs [base] until the save number [saves] and returns what a restart would find, or null if the job
     * ended before.
     */
    private fun stopAt(
        spec: JSONObject, saves: Int, onConflict: (Entry, String) -> ConflictDecision = replace,
        base: FakeJobContext = FakeJobContext(onConflict = onConflict),
    ): FakeJobContext? {
        var state = JSONObject()
        var results = emptyList<ItemResult>()
        var left = saves
        val job = object : JobContext by base {
            private fun saved() {
                state = JSONObject(base.state.toString())
                results = base.results.toList()
                if (--left == 0) { dead = true; throw Stop() }
            }
            override fun saveState() = saved()
            override fun saveState(vararg paths: List<String>) = saved()
            override fun commit(result: ItemResult) { base.result(result); saved() }
            override fun commit(result: ItemResult, vararg paths: List<String>) { base.result(result); saved() }
        }
        try { goOn(spec, job) } catch (e: Exception) {
            if (left > 0) throw e
            return resumed(state, results, onConflict)
        } finally {
            dead = false
        }
        return null
    }

    /** The user chooses Resume each time the job pauses because a server can't confirm a folder. */
    private fun goOn(spec: JSONObject, job: JobContext) {
        while (true) {
            try { return runBlocking { TransferJob.run(spec, job) } } catch (e: FsException) {
                val pause = e.cause as? ConfirmableCheckpoint ?: throw e
                job.state.put(RESUME_CONFIRMATION, JSONObject().put("given", JSONArray(pause.given + pause.requested)))
            }
        }
    }

    private fun run(case: Case, job: JobContext) {
        reads.clear()
        removed = 0
        runBlocking { TransferJob.run(case.spec, job) }
    }

    private fun files(case: Case) = listOf(case.from, case.to).filter { Files.exists(it) }
        .flatMap { dir -> Files.list(dir).use { it.toList() } }.filter { Files.isRegularFile(it) }

    private fun keeps(what: String, case: Case, vararg texts: String) {
        val sums = files(case).map(::sum)
        for (text in texts) assertTrue("$what: \"$text\" is lost", MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).hex() in sums)
    }

    private val unique = Regex("[0-9a-f]{8}-[0-9a-f-]{27}")
    private fun FakeJobContext.said(case: Case, from: Int) = results.drop(from).map { "${it.name} ${it.outcome} ${it.message.orEmpty()}" }
        .map { it.replace(unique, "*").replace(case.dir.toString(), "") }

    /** Stopped at every save. The job must then end exactly as it does when nothing changed. */
    private fun matrix(move: Boolean) {
        for (remote in listOf(false, true)) for (over in listOf(false, true)) {
            var saves = 0
            while (true) {
                saves++
                var usual: List<String>? = null
                for (change in listOf("nothing", "number", "time", "both", "both twice")) {
                    phone.onLook = {}
                    val case = case(move, remote, over)
                    val job = stopAt(case.spec, saves) ?: break
                    val had = job.results.size
                    val what = "move $move, remote $remote, over $over, saves $saves, $change"
                    repeat(if (change == "both twice") 2 else 1) {
                        if (change == "number" || change.startsWith("both")) phone.numbers[internal] = phone.numbers.getValue(internal) - 5
                        if (change == "time" || change.startsWith("both")) phone.scan()
                    }
                    run(case, job)
                    keeps(what, case, "text a", "text b")
                    val said = job.said(case, had)
                    // The user agreed to replace the file as it was. Its new time can't be explained, so it stays.
                    val refused = said.filter { "may have changed since you chose Replace" in it }
                    if (usual == null) usual = said
                    else if (refused.isEmpty()) assertEquals(what, usual, said)
                    else {
                        assertTrue("$what: $said", over && !remote && change != "number" && refused.size == 1 && refused.single().startsWith("a "))
                        keeps(what, case, "older a")
                        assertEquals(what, usual.filterNot { it.startsWith("a ") }, said.filterNot { it.startsWith("a ") })
                        assertTrue(what, Files.exists(case.from.resolve("a")))
                    }
                }
                if (usual == null) break
            }
            assertTrue("$saves", saves > 10)
        }
    }

    @Test fun aCopyEndsAsUsualAfterARestart() = matrix(move = false)
    @Test fun aMoveEndsAsUsualAfterARestart() = matrix(move = true)

    /** The folders and files in [dir], with the contents of the files. */
    private fun tree(dir: Path) = dir.toFile().walk().drop(1)
        .associate { it.relativeTo(dir.toFile()).path to if (it.isDirectory) null else it.readText() }

    /**
     * A move into a folder that is there already. One of its subfolders holds a file that the user skips, one a
     * file that can't be read, and one moves. Stopped at a save, resumed, stopped at a save again and resumed.
     */
    @Test fun aMergeWithASkippedAndAFailedSubfolderEndsAsUsualAfterTwoRestarts() {
        val skip: (Entry, String) -> ConflictDecision =
            { _, name -> ConflictDecision(if (name == "s") ConflictChoice.SKIP else ConflictChoice.REPLACE) }
        phone.onOpen = { if (it.endsWith("from/tree/fails/f")) throw IOException("Read error") }
        fun merge(remote: Boolean): Case {
            val case = case(move = true, remote = remote, files = emptyList())
            fun put(file: Path, text: String) { Files.createDirectories(file.parent); write(file, text) }
            for (file in listOf("fails/f", "moves/m", "skipped/s")) put(case.from.resolve("tree/$file"), "text $file")
            put(case.to.resolve("tree/skipped/s"), "older s")
            put(case.to.resolve("tree/other"), "other")
            case.spec.put("sources", JSONArray().put(case.from.resolve("tree").loc().toJson()))
            return case
        }
        fun outcome(said: String) = said.split(' ').take(2)
        val left = mapOf("tree" to null, "tree/fails" to null, "tree/fails/f" to "text fails/f",
            "tree/skipped" to null, "tree/skipped/s" to "text skipped/s")
        val there = mapOf("tree" to null, "tree/other" to "other", "tree/fails" to null, "tree/moves" to null,
            "tree/moves/m" to "text moves/m", "tree/skipped" to null, "tree/skipped/s" to "older s")
        for (remote in listOf(false, true)) {
            val case = merge(remote)
            val job = FakeJobContext(onConflict = skip)
            run(case, job)
            val usual = job.said(case, 0).sorted()
            assertEquals("$usual", left, tree(case.from))
            assertEquals("$usual", there, tree(case.to))

            var first = 0
            var pairs = 0
            var kept = 0
            while (stopAt(merge(remote).spec, ++first, skip) != null) {
                var second = 0
                do {
                    val again = merge(remote)
                    val once = requireNotNull(stopAt(again.spec, first, skip))
                    val twice = stopAt(again.spec, ++second, skip, once)
                    if (twice != null) goOn(again.spec, twice)
                    val said = (twice ?: once).said(again, 0).sorted()
                    val what = "remote $remote, saves $first and $second: $said"
                    val source = tree(again.from)
                    val target = tree(again.to)
                    val more = source.keys - left.keys
                    // What was skipped or failed is still there, and nothing at the destination was replaced.
                    assertEquals(what, left, source - more)
                    assertEquals(what, there - "tree/moves/m", target.filterKeys { it in there && it != "tree/moves/m" })
                    val copies = listOfNotNull(source["tree/moves/m"], target["tree/moves/m"])
                    assertTrue(what, copies.isNotEmpty() && copies.all { it == "text moves/m" })
                    // An interrupted upload or removal can leave something behind. The job then names it.
                    assertTrue("$what: $more", more.all { it == "tree/moves" || it == "tree/moves/m" })
                    if ("tree/moves/m" in more) assertTrue(what, said.any { it.startsWith("tree/moves/m FAILED") })
                    else if ("tree/moves" in more) assertTrue(what, said.any { it.startsWith("tree/moves FAILED") })
                    for (extra in target.keys - there.keys) {
                        val name = extra.substringAfterLast('/').replace(unique, "*")
                        assertTrue("$what: $extra", ".fx-" in name && said.any { name in it })
                    }
                    if (more.isEmpty()) assertEquals(what, usual.map(::outcome), said.map(::outcome)) else kept++
                    if (more.isEmpty() && !remote) assertEquals(what, usual, said)
                    pairs++
                } while (twice != null)
            }
            assertTrue("$first, $pairs, $kept", first > 10 && pairs > 100 && kept < pairs / 2)
        }
    }

    /** The scan comes at every look at a file, one after the other. */
    @Test fun aScanDuringTheResumedJobLosesNothing() {
        var runs = 0
        for (move in listOf(false, true)) for (remote in listOf(false, true)) for (over in listOf(false, true)) for (saves in listOf(1, 3)) {
            var at = 0
            while (true) {
                at++
                phone.onLook = {}
                val case = case(move, remote, over)
                val job = requireNotNull(stopAt(case.spec, saves))
                phone.numbers[internal] = phone.numbers.getValue(internal) - 5
                phone.looks = 0
                phone.onLook = { if (it == at) phone.scan() }
                run(case, job)
                if (phone.looks < at) break
                runs++
                val what = "move $move, remote $remote, over $over, saves $saves, look $at: ${job.results}"
                keeps(what, case, "text a", "text b")
                if (over && job.results.none { it.name == "a" && it.outcome == ItemOutcome.DONE }) keeps(what, case, "older a")
                // Nothing of the job may be left without a word about it.
                for (file in files(case).map { it.fileName.toString() }) if (file.startsWith(".fx-"))
                    assertTrue(what, job.results.any { file in it.message.orEmpty() })
                for (said in job.said(case, 0)) if ("DONE" !in said) {
                    // Only the item that replaces a file can still be refused.
                    assertTrue(what, over && said.startsWith("a "))
                }
            }
        }
        assertTrue("$runs", runs > 100)
    }

    /** Another program edits a file, keeps its size and puts its modification time back. */
    private fun edit(file: Path, text: String = Files.readString(file).uppercase()) {
        val before = phone.look(file.loc()).changed
        do { write(file, text) } while (phone.look(file.loc()).changed == before)
    }

    @Test fun anEditOfTheSourceAtAnyLookIsNeverLost() {
        for (move in listOf(false, true)) for (remote in listOf(false, true)) for (saves in listOf(1, 3)) for (scan in listOf(false, true)) {
            var at = 0
            while (true) {
                at++
                phone.onLook = {}
                val case = case(move, remote)
                val job = requireNotNull(stopAt(case.spec, saves))
                if (scan) phone.scan()
                phone.looks = 0
                var edited = false
                phone.onLook = { look ->
                    val file = case.from.resolve("a")
                    if (look >= at && !edited) { edited = true; if (Files.exists(file)) edit(file) else edited = false }
                }
                run(case, job)
                if (!edited) break
                keeps("move $move, remote $remote, saves $saves, scan $scan, look $at: ${job.results}", case, "TEXT A", "text b")
            }
            assertTrue("$at", at > 5)
        }
    }

    /** After every save. Everything the user wrote exists afterwards. */
    @Test fun otherContentsBetweenTheRunsAreNeverTakenForTheOldOnes() {
        for (move in listOf(false, true)) for (what in listOf("source", "stage", "copy")) for (length in listOf("same", "other")) {
            var saves = 0
            var done = 0
            while (true) {
                phone.onLook = {}
                val case = case(move)
                val job = stopAt(case.spec, ++saves) ?: break
                phone.numbers[internal] = phone.numbers.getValue(internal) - 5
                phone.scan()
                val file = when (what) {
                    "source" -> case.from.resolve("a")
                    "copy" -> case.to.resolve("a")
                    else -> files(case).firstOrNull { it.fileName.toString().startsWith(".fx-stage") } ?: continue
                }
                if (!Files.exists(file)) continue
                val text = if (length == "same") "EDIT A" else "an edit"
                edit(file, text)
                val sourceThere = Files.exists(case.from.resolve("a"))
                run(case, job)
                val state = "move $move, $what, $length, saves $saves: ${job.results}"
                keeps(state, case, "text b")
                // Its own unfinished file is the job's to remove. It must only never become the copy.
                if (what != "stage") keeps(state, case, text) else assertFalse(state,
                    Files.exists(case.to.resolve("a")) && Files.readString(case.to.resolve("a")) == text)
                if (what != "source" && sourceThere) keeps(state, case, "text a")
                done++
            }
            assertTrue("$what $done", done > 0)
        }
    }

    @Test fun aFolderThatIsAnotherOneEndsWithAnExplanation() {
        for (change in listOf("replaced folder", "exchanged card", "missing card")) for (move in listOf(false, true)) {
            val case = case(move, target = card)
            val job = requireNotNull(stopAt(case.spec, 3))
            phone.numbers[card] = 90L
            val away = Files.move(case.to, root.resolve("away${tests++}"))
            if (change != "missing card") Files.createDirectory(case.to)
            for (again in 1..2) {
                val failure = assertThrows(FsException::class.java) { run(case, job) }
                val prompt = (failure.cause as InvalidCheckpoint).prompt
                assertTrue(prompt, (if (change == "missing card") "The folder to can't be found." else "The folder to is not the one this job used before.") in prompt)
                assertTrue(prompt, prompt.endsWith("ancel this job and start it again."))
            }
            keeps(change, case, "text a", "text b")
            assertEquals(0, removed)
            if (change != "missing card") {
                assertEquals(emptyList<Path>(), Files.list(case.to).use { it.toList() })
                Files.delete(case.to)
            }
            // The right one is back, with yet another number.
            Files.move(away, case.to)
            phone.numbers[card] = 87L
            run(case, job)
            assertTrue("${job.results}", job.results.all { it.outcome == ItemOutcome.DONE })
            assertEquals("text a", Files.readString(case.to.resolve("a")))
        }
    }

    /** The number of a card can be the one that the internal storage had before, and the other way round. */
    @Test fun volumesThatExchangeTheirNumbersStayApart() {
        for (move in listOf(false, true)) for (saves in 1..12) {
            val case = case(move, volume = card)
            val job = stopAt(case.spec, saves) ?: break
            val old = phone.numbers.toMap()
            phone.numbers[card] = old.getValue(internal)
            phone.numbers[internal] = old.getValue(card)
            phone.scan()
            run(case, job)
            keeps("$saves", case, "text a", "text b")
            for (key in job.state.keys()) (job.state.opt(key) as? JSONObject)?.optJSONObject("final")?.let {
                assertEquals(phone.numbers[internal], it.getLong("device"))
            }
            val plan = job.state.getJSONArray("plan")
            for (i in 0 until plan.length()) assertEquals(phone.numbers[card], plan.getJSONObject(i).getLong("device"))
        }
    }

    /** A new file with the inode, name, size and time of the old one. */
    @Test fun aReusedInodeNeverRemovesAnythingUnread() {
        for (saves in 1..14) {
            phone.onLook = {}
            val case = case(move = true)
            val job = requireNotNull(stopAt(case.spec, saves))
            val source = case.from.resolve("a")
            if (!Files.exists(source)) continue
            edit(source, "NEW  A")
            phone.numbers[internal] = phone.numbers.getValue(internal) - 5
            phone.scan()
            run(case, job)
            keeps("$saves ${job.results}", case, "NEW  A", "text b")
        }
    }

    /** Every saved entry gets the number of now, even if nothing is left at the address it was saved with. */
    @Test fun aTabAtSdcardGoesOnAfterARestart() {
        fun numbers(value: Any?): List<Long> = when (value) {
            is JSONArray -> (0 until value.length()).flatMap { numbers(value.get(it)) }
            is JSONObject -> value.keys().asSequence().toList().flatMap { if (it == "device") listOf(value.getLong(it)) else numbers(value.get(it)) }
            else -> emptyList()
        }
        for (move in listOf(false, true)) for (end in listOf("from", "to", "both")) for (change in listOf("number", "both")) {
            var saves = 0
            while (true) {
                val case = case(move)
                if (end != "to") case.spec.put("sources", JSONArray(listOf("a", "b").map { case.from.resolve(it).onSdcard().loc().toJson() }))
                if (end != "from") case.spec.put("dest", case.to.onSdcard().loc().toJson())
                val job = stopAt(case.spec, ++saves) ?: break
                val had = job.results.size
                phone.numbers[internal] = phone.numbers.getValue(internal) - 5
                if (change == "both") phone.scan()
                run(case, job)
                val what = "move $move, $end, $change, saves $saves: ${job.results}"
                // A removal that was just beginning is never repeated, also without a restart of the device.
                assertTrue(what, job.results.drop(had).all { it.outcome == ItemOutcome.DONE || "Interrupted deletion." in it.message.orEmpty() })
                for (n in listOf("a", "b")) assertEquals(what, "text $n", Files.readString(case.to.resolve(n)))
                assertEquals(what, setOf(phone.numbers[internal]), numbers(job.state).toSet())
            }
            assertTrue("$saves", saves > 5)
        }
    }

    /** The job waited in the queue, or was cut off before it saved a plan. It has only what the user chose. */
    @Test fun aJobWithoutAPlanGoesOnAfterARestart() {
        for (move in listOf(false, true)) for (remote in listOf(false, true)) for (cut in listOf(false, true))
            for (change in listOf("nothing", "number", "time", "both")) for (address in listOf(internal, sdcard)) {
                val case = case(move, remote)
                if (address == sdcard) case.spec.put("sources", JSONArray(listOf("a", "b").map { case.from.resolve(it).onSdcard().loc().toJson() }))
                val spec = case.pasted()
                if (change == "number" || change == "both") phone.numbers[internal] = phone.numbers.getValue(internal) - 5
                if (change == "time" || change == "both") phone.scan()
                val job = FakeJobContext(recovered = cut)
                run(Case(case.dir, case.from, case.to, spec), job)
                val what = "move $move, remote $remote, cut $cut, $change, $address: ${job.results}"
                assertTrue(what, job.results.isNotEmpty() && job.results.all { it.outcome == ItemOutcome.DONE })
                for (n in listOf("a", "b")) {
                    assertEquals(what, "text $n", Files.readString(case.to.resolve(n)))
                    assertEquals(what, !move, Files.exists(case.from.resolve(n)))
                }
                assertEquals(what, if (move) 2 else 0, removed)
            }
    }

    @Test fun aJobWithoutAPlanTakesNoOtherFileOrFolder() {
        for (move in listOf(false, true)) for (change in listOf("size", "inode", "folder", "missing folder")) {
            val case = case(move, target = card)
            val chosen = Case(case.dir, case.from, case.to, case.pasted())
            phone.numbers[internal] = phone.numbers.getValue(internal) - 5
            phone.numbers[card] = phone.numbers.getValue(card) - 5
            phone.scan()
            val a = case.from.resolve("a")
            when (change) {
                "size" -> edit(a, "longer text")
                "inode" -> { Files.move(a, case.dir.resolve("old")); write(a, "TEXT A") }
                else -> {
                    Files.move(case.to, root.resolve("away${tests++}"))
                    if (change == "folder") Files.createDirectory(case.to)
                }
            }
            val failure = assertThrows(FsException::class.java) { run(chosen, FakeJobContext(recovered = true)) }
            val said = when (change) {
                "folder" -> "The folder to is not the one this job used before."
                "missing folder" -> "The folder to can't be found."
                else -> "Item changed. Kept a"
            }
            assertTrue("$change: ${failure.userMessage}", failure.userMessage.startsWith(said))
            assertEquals(change, "folder" in change, failure.cause is InvalidCheckpoint)
            assertTrue(change, Files.exists(a) && Files.exists(case.from.resolve("b")))
            assertEquals(0, removed)
        }
    }

    private fun pausesAndGoesOn(remote: Boolean, prompt: String, lose: (Case) -> Unit, back: (Case) -> Unit) {
        // Lost before the job starts, or while it plans.
        for (move in listOf(false, true)) for (planning in listOf(false, true)) {
            val case = case(move, remote)
            val chosen = Case(case.dir, case.from, case.to, case.pasted())
            val job = FakeJobContext(recovered = true)
            var lost = false
            // Only the plan looks at the second item.
            if (planning) phone.onLookAt = { if (!lost && it == case.from.resolve("b")) { lost = true; lose(case) } } else lose(case)
            val failure = assertThrows(FsException::class.java) { run(chosen, job) }
            phone.onLookAt = {}
            val pause = failure.cause as? InvalidCheckpoint
            assertTrue("move $move, planning $planning: ${failure.userMessage}", pause != null && pause.prompt.startsWith(prompt))
            assertEquals(planning, lost)
            for (n in listOf("a", "b")) assertEquals("text $n", Files.readString(case.from.resolve(n)))
            assertEquals(0, removed)
            assertTrue(job.results.isEmpty())
            back(case)
            assertEquals(emptyList<Path>(), Files.list(case.to).use { it.toList() })
            run(chosen, job)
            assertTrue("${job.results}", job.results.size >= 2 && job.results.all { it.outcome == ItemOutcome.DONE })
            for (n in listOf("a", "b")) assertEquals("text $n", Files.readString(case.to.resolve(n)))
        }
    }

    @Test fun aDisconnectWhileCheckingTheSourceParentBeforeSavingThePlanPausesAMove() {
        val case = case(move = true)
        val fs = object : SftpLikeFs() {
            var offline = true
            override fun stat(location: Location): Entry {
                if (offline && location == at(case.from)) throw FsException(FsError.DISCONNECTED, "Offline")
                return super.stat(location)
            }
        }
        FileSystems.register(fs)
        val spec = case.pasted().apply {
            remove("accepted")
            put("sources", JSONArray().put(fs.at(case.from.resolve("a")).toJson()))
        }
        val chosen = Case(case.dir, case.from, case.to, spec)
        val job = FakeJobContext()
        val failure = assertThrows(FsException::class.java) { run(chosen, job) }
        assertTrue(failure.userMessage, failure.cause is InvalidCheckpoint)
        assertFalse(job.state.has("plan"))
        assertTrue(Files.exists(case.from.resolve("a")))
        assertFalse(Files.exists(case.to.resolve("a")))
        fs.offline = false
        run(chosen, job)
        assertEquals("text a", Files.readString(case.to.resolve("a")))
        assertFalse(Files.exists(case.from.resolve("a")))
    }

    @Test fun aDisconnectedServerExplainsWhyTheSourceFolderWasKept() {
        val case = case(move = true, files = emptyList())
        val fs = object : SftpLikeFs() {
            override fun capabilities(location: Location) =
                dev.muntedcrocodile.filexplorer.fs.Capabilities(note = "Not connected: Server offline", mayOverwrite = true)
        }
        FileSystems.register(fs)
        case.spec.put("sources", JSONArray().put(fs.at(case.from).toJson()))
        val job = FakeJobContext()
        run(case, job)
        assertTrue(Files.isDirectory(case.from))
        assertTrue(Files.isDirectory(case.to.resolve("from")))
        val result = job.results.single()
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertTrue(result.message.orEmpty(), "Server offline" in result.message.orEmpty())
    }

    @Test fun aJobWithoutAPlanWaitsForTheSourceStorage() {
        for (move in listOf(false, true)) for (remote in listOf(false, true)) {
            val case = case(move, volume = card)
            val spec = case.pasted()
            if (remote) {
                spec.remove("accepted")
                spec.put("sources", JSONArray(listOf("a", "b").map { server.at(case.from.resolve(it)).toJson() }))
                server.offline = true
            } else {
                // The card disappears as the job plans its second source.
                phone.onLookAt = {
                    if (it == case.from.resolve("b")) Files.move(case.from, case.dir.resolve("away"))
                }
            }
            val chosen = Case(case.dir, case.from, case.to, spec)
            val job = FakeJobContext(recovered = true)
            val failure = assertThrows(FsException::class.java) { run(chosen, job) }
            val pause = failure.cause as? InvalidCheckpoint
            assertTrue(failure.userMessage, pause != null && "Resume" in pause.prompt)
            if (!remote) assertTrue(pause!!.prompt, "If the folder is gone for good, choose Cancel" in pause.prompt)
            assertFalse(job.state.has("plan"))
            assertTrue(job.results.isEmpty() && Files.list(case.to).use { it.findAny().isEmpty })
            if (remote) server.offline = false else {
                phone.onLookAt = {}
                Files.move(case.dir.resolve("away"), case.from)
            }
            for (name in listOf("a", "b")) assertEquals("text $name", Files.readString(case.from.resolve(name)))
            run(chosen, job)
            for (name in listOf("a", "b")) {
                assertEquals("text $name", Files.readString(case.to.resolve(name)))
                assertEquals(!move, Files.exists(case.from.resolve(name)))
            }
        }
    }

    @Test fun aJobWithoutAPlanPausesIfAFileLiesWhereItsFolderWas() =
        pausesAndGoesOn(remote = false, "The folder to is not the one this job used before.",
            lose = { Files.move(it.to, it.dir.resolve("away")); write(it.to, "a file") },
            back = {
                assertEquals("a file", Files.readString(it.to))
                Files.delete(it.to)
                Files.move(it.dir.resolve("away"), it.to)
            })

    @Test fun aJobWithoutAPlanPausesWhileItsServerIsOffline() =
        pausesAndGoesOn(remote = true, "The server can't be reached.", lose = { server.offline = true }, back = { server.offline = false })

    /**
     * The job accepts a new change time when it has already run for long. Right after its last look at
     * the contents, another program edits the file within the same time step, unless the job waited.
     */
    @Test fun aSourceWithANewTimeIsNotRemovedAfterAnEditInTheSameStep() {
        var saves = 0
        var stopped: Pair<Case, FakeJobContext>? = null
        while (stopped == null) {
            val case = case(move = true, files = listOf("a"))
            val job = requireNotNull(stopAt(case.spec, ++saves))
            if (job.state.optJSONObject("item0")?.optString("phase") == "copied") stopped = case to job
        }
        val (case, job) = stopped
        val a = case.from.resolve("a")
        phone.numbers[internal] = phone.numbers.getValue(internal) - 5
        phone.scan()
        val shown = phone.look(a.loc()).changed!!
        var passed = 0L
        var waited = false
        var read = 0
        phone.onRead = { path ->
            if (path == a) when (++read) {
                1 -> passed += 60_000 // compared with the saved checksum, and the new time is accepted
                2 -> { edit(a); if (!waited) phone.show(a, shown) }
            }
        }
        run(case, object : JobContext by job {
            override fun nanoTime() = passed * 1_000_000
            override fun currentTimeMillis() = shown
            override suspend fun waitFor(millis: Long) { waited = true; passed += millis }
        })
        assertTrue("$read", read >= 2)
        assertTrue("${job.results}", Files.exists(a))
        assertEquals("TEXT A", Files.readString(a))
        assertEquals("text a", Files.readString(case.to.resolve("a")))
        assertEquals(ItemOutcome.FAILED, job.results.last().outcome)
    }

    /** Its new time is older than any time step, so an edit would show. */
    @Test fun aSourceWithAnOldNewTimeIsNotWaitedFor() {
        for (saves in 1..8) {
            val case = case(move = true)
            val job = requireNotNull(stopAt(case.spec, saves))
            phone.scan()
            run(case, object : JobContext by job {
                override fun currentTimeMillis() = System.currentTimeMillis() + 3_600_000
            })
            assertTrue("$saves: ${job.results}", job.results.all { it.outcome == ItemOutcome.DONE })
            assertEquals("$saves", emptyList<Long>(), job.waits)
        }
    }

    /** The file to replace is a source of the job under a second name, which only the numbers show. */
    @Test fun replaceNeverHitsTheSourceAfterANewNumber() {
        for (move in listOf(false, true)) for (address in listOf(internal, sdcard)) {
            val case = case(move)
            if (address == sdcard) case.spec.put("sources", JSONArray(listOf("a", "b").map { case.from.resolve(it).onSdcard().loc().toJson() }))
            val a = case.from.resolve("a")
            val second = Files.createLink(case.dir.resolve("a"), a)
            // The plan is saved, and nothing else.
            val job = requireNotNull(stopAt(case.spec, 1))
            Files.move(second, case.to.resolve("a"))
            phone.numbers[internal] = phone.numbers.getValue(internal) - 5
            val saved = job.state.getJSONArray("plan").getJSONObject(0).getLong("device")
            assertFalse(saved == phone.look(a.loc()).device)
            run(case, job)
            assertTrue("${job.results}", job.results.first { it.name == "a" }.outcome == ItemOutcome.FAILED)
            assertTrue("${job.conflicts}", job.conflicts.isEmpty())
            assertTrue(Files.isSameFile(a, case.to.resolve("a")))
            assertEquals("text a", Files.readString(a))
        }
    }

    @Test fun hardLinksInOneMoveLoseNothing() {
        var saves = 0
        while (true) {
            val case = case(move = true, files = listOf("a"))
            Files.createLink(case.from.resolve("b"), case.from.resolve("a"))
            case.spec.getJSONArray("sources").put(case.from.resolve("b").loc().toJson())
            val job = stopAt(case.spec, ++saves) ?: break
            phone.numbers[internal] = phone.numbers.getValue(internal) - 5
            phone.scan()
            run(case, job)
            for (name in listOf("a", "b")) {
                val left = listOf(case.from, case.to).map { it.resolve(name) }.filter { Files.exists(it) }
                assertTrue("$saves, $name: ${job.results}", left.isNotEmpty() && left.all { Files.readString(it) == "text a" })
            }
        }
        assertTrue("$saves", saves > 10)
    }

    /** Only what was read before the restart is read again, with progress. Pause and Cancel work meanwhile. */
    @Test fun aLargeFileIsReadAgainOnlyIfItWasReadBefore() {
        val size = 3_000_000
        fun large(move: Boolean): Case = case(move).also { case -> for (n in listOf("a", "b")) write(case.from.resolve(n), n.repeat(size)) }
        var saves = 0
        val case = generateSequence { large(false) }.first { stop -> stopAt(stop.spec, ++saves)?.let { it.state.optJSONObject("item0")?.optString("phase") == "copied" } == true }
        fun again(run: (Case, FakeJobContext) -> Unit) {
            val next = large(false)
            val job = requireNotNull(stopAt(next.spec, saves))
            phone.scan()
            run(next, job)
        }
        assertTrue(Files.exists(case.from))
        again { next, job ->
            val shown = ArrayList<Pair<Long, String?>>()
            run(next, object : JobContext by job {
                override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                    shown.add(bytesDone to current)
                }
            })
            assertTrue("${job.results}", job.results.all { it.outcome == ItemOutcome.DONE })
            // The first was read before, so source and stage are compared. The second is only copied.
            assertEquals(listOf(1, 1), listOf("a", "b").map { n -> reads.count { it.first == next.from.resolve(n) } })
            assertEquals(1, reads.count { it.first.fileName.toString().startsWith(".fx-stage") })
            val steps = shown.filter { it.second == "Checking a" }.map { it.first }
            assertTrue("$steps", steps.size > 10 && steps.contains(size.toLong()))
            assertEquals("b", shown.last { it.second != null }.second)
        }
        for (cancel in listOf(false, true)) again { next, job ->
            var checking = false
            var paused = 0
            val run = { run(next, object : JobContext by job {
                override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                    checking = current == "Checking a" && bytesDone in 1 until size
                }
                override suspend fun checkpoint() {
                    if (!checking) return
                    if (cancel) throw CancellationException("Cancelled")
                    paused++
                }
            }) }
            if (cancel) {
                assertThrows(CancellationException::class.java) { run() }
                assertEquals(size.toLong(), Files.size(next.from.resolve("a")))
                assertFalse(Files.exists(next.to.resolve("a")))
            } else {
                run()
                assertTrue("$paused", paused > 5)
            }
        }
    }

    /** Jobs that version 1.0.0 saved on a device, made shorter and anonymous. */
    private fun saved(name: String, folder: Path): Pair<Case, FakeJobContext> {
        val from = Files.createDirectories(internal.resolve("$folder/from"))
        val to = Files.createDirectories(internal.resolve("$folder/to"))
        val raw = requireNotNull(javaClass.getResourceAsStream("/fixtures/restart/$name.json")).use { it.readBytes() }
        val id = JSONObject(String(raw).lines()[1].drop(18)).getString("id")
        val record = JobRecord.decode(Files.write(root.resolve("$id.json"), raw).toFile())
        fun JSONObject.here() = toString().replace("\\/", "/").replace("/storage/emulated/0/from", from.toString())
            .replace("/storage/emulated/0/to", to.toString()).replace("\"/to", "\"$to")
            .replace("sftp://user@example.org", "server").replace(",\"fingerprint\":\"fingerprint\"", "")
        var state = record.state.here()
        val plan = JSONObject(state).getJSONArray("plan")
        val inodes = HashMap<Long, Long>()
        for (i in 0 until plan.length()) plan.getJSONObject(i).let {
            val file = from.resolve(it.getString("name"))
            Files.writeString(file, "contents of ${file.fileName}\n".padEnd(660, '.'))
            Files.setLastModifiedTime(file, FileTime.fromMillis(it.getLong("modified")))
            Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw----"))
            inodes[it.getLong("inode")] = phone.look(file.loc()).inode!!
        }
        JSONObject(state).getJSONObject("destination").let { if (it.has("inode")) inodes[it.getLong("inode")] = phone.look(to.loc()).inode!! }
        state = Regex("\"inode\":(\\d+)").replace(state) { m -> "\"inode\":${inodes[m.groupValues[1].toLong()] ?: m.groupValues[1]}" }
        val live = JSONObject(state)
        // The test storage reports no owner.
        fun forgetOwner(value: Any?) {
            if (value is JSONArray) for (i in 0 until value.length()) forgetOwner(value.get(i))
            if (value is JSONObject) {
                value.remove("uid")
                value.remove("gid")
                value.keys().forEach { forgetOwner(value.get(it)) }
            }
        }
        forgetOwner(live)
        return Case(from.parent, from, to, JSONObject(record.spec.here())) to
            resumed(live, record.snapshot.results)
    }

    @Test fun aCopyOf100GoesOnAfterARestart() {
        val (case, job) = saved("copy-1.0.0", internal.resolve("old"))
        for (i in 0..2) Files.copy(case.from.resolve("file00$i.bin"), case.to.resolve("file00$i.bin"), StandardCopyOption.COPY_ATTRIBUTES)
        assertEquals(113L, job.state.getJSONObject("destination").getLong("device"))
        phone.numbers[internal] = 108L
        run(case, job)
        assertEquals(List(4) { "file00$it.bin" to ItemOutcome.DONE }, job.results.map { it.name to it.outcome })
        for (i in 0..3) assertEquals(sum(case.from.resolve("file00$i.bin")), sum(case.to.resolve("file00$i.bin")))
    }

    @Test fun aMoveOf100ToAServerGoesOnAfterARestart() {
        val (case, job) = saved("move-1.0.0", internal.resolve("old"))
        Files.copy(case.from.resolve("file000.bin"), case.to.resolve("file000.bin"), StandardCopyOption.COPY_ATTRIBUTES)
        val stage = job.state.getJSONObject("item1").getJSONObject("stage")
        val staged = Files.copy(case.from.resolve("file001.bin"), case.to.resolve(stage.getString("name")), StandardCopyOption.COPY_ATTRIBUTES)
        Files.setLastModifiedTime(staged, FileTime.fromMillis(stage.getLong("modified")))
        Files.setPosixFilePermissions(staged, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        stage.put("mode", server.stat(server.at(staged)).mode)
        val sums = (0..3).map { sum(case.from.resolve("file00$it.bin")) }
        phone.numbers[internal] = 108L
        run(case, job)
        assertEquals("${job.results}", setOf(ItemOutcome.DONE), job.results.map { it.outcome }.toSet())
        assertEquals(sums, (0..3).map { sum(case.to.resolve("file00$it.bin")) })
        assertEquals(4, removed)
        assertTrue(Files.list(case.from).use { it.toList() }.isEmpty())
    }

    @Test fun onlyTheTimeOfTheSameFileMayDiffer() {
        val then = Entry(Location.Local("/x/file"), "file", EntryType.FILE, size = 5, modified = MODIFIED, mode = 432,
            links = 1, uid = 1, gid = 2, device = 3, inode = 4, changed = 1000)
        assertTrue(then.onlyTimeDiffers(then.copy(changed = 9_000_000)))
        assertTrue(then.onlyTimeDiffers(then.copy(changed = 1)))
        assertTrue(then.copy(links = null, uid = null, gid = null).onlyTimeDiffers(then.copy(changed = 1)))
        val now = then.copy(changed = 2000)
        for (other in listOf(then, now.copy(changed = null), now.copy(size = 6), now.copy(modified = 1), now.copy(mode = 1),
            now.copy(links = 2), now.copy(uid = 9), now.copy(gid = 9), now.copy(device = 9), now.copy(inode = 9),
            now.copy(type = EntryType.SYMLINK), now.copy(name = "other"), now.copy(location = Location.Local("/y/file"))))
            assertFalse("$other", then.onlyTimeDiffers(other))
        for (of in listOf(then.copy(inode = null), then.copy(device = null), then.copy(changed = null), then.copy(type = EntryType.DIRECTORY),
            then.copy(location = Location.Remote("id", "/x/file")))) assertFalse("$of", of.onlyTimeDiffers(of.copy(changed = 2000)))
    }

    @Test fun aVolumeIsKnownByItsPath() {
        assertEquals("/storage/emulated/0", storageVolume("/storage/emulated/0"))
        assertEquals("/storage/emulated/10", storageVolume("/storage/emulated/10/a/b\nc"))
        assertEquals("/storage/1234-ABCD", storageVolume("/storage/1234-ABCD/DCIM"))
        for (path in listOf("/sdcard/a", "/mnt/sdcard/a/b\nc", "/storage/self/primary/a"))
            assertEquals(path, "/storage/emulated/0", storageVolume(path))
        for (path in listOf("/storage", "/storage/", "/storage/emulated", "/storage/emulated/x", "/storage/self/primary", "/sdcard", "/sdcard2/x", "/mnt/sdcard", "/data/user/0/app", "/x/storage/emulated/0"))
            assertNull(path, storageVolume(path))
    }

    private companion object { const val MODIFIED = 1_600_000_000_000L }
}
