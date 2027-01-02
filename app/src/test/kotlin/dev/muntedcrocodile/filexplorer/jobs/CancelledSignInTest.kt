// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.archive.ArchiveFormat
import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.ExtractJob
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.DeleteJob
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.InteractiveCredentials
import dev.muntedcrocodile.filexplorer.remote.PromptAnswer
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.ProtocolSession
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import dev.muntedcrocodile.filexplorer.remote.RemotePrompt
import dev.muntedcrocodile.filexplorer.remote.RemotePrompts
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import dev.muntedcrocodile.filexplorer.remote.Secrets
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.signIn
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import dev.muntedcrocodile.filexplorer.workspace.WorkspaceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.io.path.name

/** The user cancels the question of a job itself, or does not answer it in time. It pauses, and only Resume asks again. */
class CancelledSignInTest {
    private val root = TestEnv.init()

    @After fun cleanUp() {
        RemotePrompts.pending.value.forEach { RemotePrompts.answer(it.id, PromptAnswer.Cancel) }
        root.toFile().deleteRecursively()
    }

    /** Where the server ends its sessions and forgets the password. */
    private data class Cut(
        /** At this look at whether a session is alive, so while no request is under way. 0 for a job that starts without a session. */
        val between: Int = -1,
        /** In place of this request, in the middle of what one session does. It and all later requests of the session fail. */
        val inside: Int = -1,
        /** Right after the time of this file was set. */
        val afterTimeOf: String? = null,
        /** In place of the first bytes of an upload. */
        val upload: Boolean = false,
    )

    /** A folder as a server. */
    private inner class Server(val disk: Path, val cut: Cut) {
        val store = ConnectionStore(disk.resolveSibling("profiles").toFile(), disk.resolveSibling("secrets").toFile(), null)
            .also { it.save(Connection("a", Protocol.SFTP, "Server", "host", username = "me")) }
        private val credentials = InteractiveCredentials(store)
        /** Every deletion that the server carried out. */
        val deleted = CopyOnWriteArrayList<String>()
        @Volatile var wasCut = false
            private set
        private var looks = 0
        private var requests = 0
        private var timeSet = false
        /** A job can use two at once. They all end together. */
        private val sessions = CopyOnWriteArrayList<Session>()
        val pool = SessionPool(store::get, credentials, scheduleReaper = false, opener = { c ->
            credentials.signIn(c) { login ->
                assertEquals("right", login.password(c, retry = false))
                login.authenticated(c)
                Session()
            }
        })

        init {
            Remote.init(store)
            FileSystems.register(RemoteFileSystem(pool))
        }

        fun at(path: String) = Location.Remote("a", path, fingerprint = store.get("a")!!.fingerprint)

        private fun end(broken: Boolean) {
            wasCut = true
            sessions.forEach { it.open = false; it.broken = broken }
            store.forget("a", password = true)
        }

        private inner class Session : ProtocolSession {
            @Volatile var open = true
            @Volatile var broken = false
            init { sessions += this }
            override val alive: Boolean get() {
                if (open && (++looks == cut.between || (timeSet && !wasCut))) end(broken = false)
                return open
            }
            private fun request() {
                if (++requests == cut.inside) end(broken = true)
                if (broken) throw FsException(FsError.DISCONNECTED, "Connection lost")
            }
            private fun file(path: String): Path { request(); return disk.resolve(path.removePrefix("/")) }
            private fun look(path: String, file: Path): RemoteStat {
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw FsException(FsError.NOT_FOUND, "$path is missing")
                val a = Files.readAttributes(file, BasicFileAttributes::class.java)
                return RemoteStat(path, if (path == "/") "/" else file.name, if (a.isDirectory) EntryType.DIRECTORY else EntryType.FILE,
                    size = if (a.isDirectory) null else a.size(), modified = a.lastModifiedTime().toMillis() / 1000 * 1000)
            }
            override fun list(path: String) = Files.list(file(path)).use { all -> all.toList() }.sorted()
                .map { look("${path.trimEnd('/')}/${it.name}", it) }
            override fun stat(path: String) = look(path, file(path))
            override fun openInput(path: String, offset: Long): InputStream =
                object : FilterInputStream(Files.newInputStream(file(path)).also { it.skip(offset) }) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int { request(); return super.read(b, off, len) }
                }
            override fun openOutput(path: String, append: Boolean): OutputStream = object : FilterOutputStream(Files.newOutputStream(
                file(path), StandardOpenOption.CREATE, if (append) StandardOpenOption.APPEND else StandardOpenOption.TRUNCATE_EXISTING)) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (cut.upload && !wasCut) end(broken = true)
                    request()
                    out.write(b, off, len)
                }
            }
            override fun openStage(expected: RemoteStat) = openOutput(expected.path, append = false)
            override fun mkdir(path: String) { Files.createDirectory(file(path)) }
            override fun createFile(path: String) { Files.createFile(file(path)) }
            override fun delete(path: String) { Files.delete(file(path)); deleted += path }
            override fun rename(from: String, to: String) { Files.move(file(from), disk.resolve(to.removePrefix("/"))) }
            override fun setModified(path: String, millis: Long): Boolean {
                Files.setLastModifiedTime(file(path), FileTime.fromMillis(millis))
                if (cut.afterTimeOf == path) timeSet = true
                return true
            }
            override fun setMode(path: String, mode: Int) { file(path) }
            override fun capabilities() = Capabilities(write = true, rename = true, chmod = true, setModified = true, nativeMove = true,
                emptyOnlyDelete = true, publishNoReplace = true, recoverableReplace = true)
            override fun close() { open = false }
        }
    }

    /** What a job left behind: the files with their contents, and its results. */
    private data class End(
        val files: Map<String, String>, val results: List<ItemResult>, val status: JobStatus,
        /** False if the job ended without a question after the cut. */
        val asked: Boolean = true,
        /** False if the cancelled question did not pause it. */
        val paused: Boolean = true,
    )

    private class Job(val kind: JobKind, val spec: JSONObject)

    /** Nobody else changes the files here, so waiting for a new time would only take long. */
    private class WithoutWaits(private val real: JobKind) : JobKind by real {
        override suspend fun run(spec: JSONObject, ctx: JobContext) =
            real.run(spec, object : JobContext by ctx { override suspend fun waitFor(millis: Long) = Unit })
    }

    private fun files(vararg folders: Path) = folders.flatMap { folder ->
        folder.toFile().walk().map { "${folder.name}/${it.relativeTo(folder.toFile())}" to it }.toList()
    }.associate { (name, at) ->
        name to when {
            at.isDirectory -> "folder"
            name.endsWith(".zip") -> ZipFile(at).use { zip ->
                zip.entries().toList().joinToString { "${it.name}: ${zip.getInputStream(it).reader().readText()}" }
            }
            else -> at.readText(Charsets.ISO_8859_1)
        }
    }

    private val seen = mutableSetOf<Long>()
    private fun question() = RemotePrompts.pending.value.firstOrNull { it.id !in seen }
    private fun answer(prompt: RemotePrompt, answer: PromptAnswer) { seen += prompt.id; RemotePrompts.answer(prompt.id, answer) }
    private fun await(what: () -> String, condition: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000L
        while (!condition()) {
            assertTrue(what(), System.nanoTime() < end)
            Thread.sleep(1)
        }
    }

    /** Runs the job on fresh files. Null if it ended before the cut, or with [cancelJob]. */
    private fun run(
        cut: Cut, cancelJob: Boolean = false, reply: PromptAnswer = PromptAnswer.Cancel,
        whilePaused: (disk: Path) -> Unit = {}, make: suspend (Server, local: Path) -> Job,
    ): End? = runBlocking {
        val here = Files.createTempDirectory(root, "run")
        val local = Files.createDirectory(here.resolve("local"))
        val disk = Files.createDirectory(here.resolve("disk"))
        for (side in listOf(local, disk)) {
            Files.createDirectories(side.resolve("from/folder"))
            Files.createDirectory(side.resolve("to"))
            for (name in NAMES) Files.writeString(side.resolve("from/$name"), contents(side.name, name))
            side.toFile().walk().toList().forEach { it.setLastModified(1_600_000_000_000) }
        }
        ZipOutputStream(Files.newOutputStream(local.resolve("in.zip"))).use { zip ->
            for (name in NAMES) { zip.putNextEntry(ZipEntry(name)); zip.write(contents("archive", name).toByteArray()) }
        }
        val server = Server(disk, Cut())
        server.store.password("right")
        val job = withRemoteCancellation { make(server, local) }
        server.pool.shutdown()
        server.store.forget("a", password = true)

        val target = Server(disk, cut)
        val owner = Executors.newSingleThreadExecutor()
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) = session.promoted()
            override fun stop(session: ForegroundSession) = Unit
        }
        try {
            val journal = JobJournal(here.resolve("jobs").toFile())
            val queue = JobQueue({ journal }, mapOf(job.kind.kind to WithoutWaits(job.kind)), foreground, { error("No Android context") }, owner)
            queue.start()
            val id = queue.submit(job.kind.kind, "Job", job.spec)
            await({ "the job is not listed" }) { queue.jobs.value.any { it.id == id } }
            fun now() = queue.jobs.value.single { it.id == id }
            fun settled() = question() != null || now().status.finished || now().status == JobStatus.PAUSED
            fun end(asked: Boolean = true, paused: Boolean = true) = End(files(local, disk), now().results, now().status, asked, paused).also {
                assertEquals("$cut deleted twice", target.deleted.distinct(), target.deleted.toList())
            }
            if (cut.between != 0) {
                await({ "no first question: ${now()}" }) { question() != null }
                answer(question()!!, PromptAnswer.Text("right", false))
            }
            await({ "the job hangs: ${now()}" }, ::settled)
            val asked = question()
            if (asked == null) {
                assertTrue("$cut: ${now()}", now().status.finished)
                if (!target.wasCut) assertEquals("$cut: ${now()}", JobStatus.COMPLETED, now().status)
                return@runBlocking if (target.wasCut) end(asked = false) else null
            }
            if (cancelJob) {
                queue.cancel(id)
                // Its cleanup can need the server too.
                await({ "not cancelled: ${now()}" }) {
                    question()?.takeIf { it.id != asked.id }?.let { answer(it, PromptAnswer.Cancel) }
                    now().status.finished
                }
                assertEquals(JobStatus.CANCELLED, now().status)
                return@runBlocking null
            }
            answer(asked, reply)
            await({ "the job hangs: ${now()}" }, ::settled)
            assertEquals("$cut: ${now()}", null, question())
            if (now().status.finished) return@runBlocking end(paused = false)
            assertEquals("$cut: ${now()}", JobStatus.PAUSED, now().status)
            assertEquals("$cut", if (reply == PromptAnswer.TimedOut) "Nobody answered the sign-in question in time. Choose Resume to be asked again."
                else "Sign-in was cancelled. Choose Resume to sign in.", now().current)
            if (reply == PromptAnswer.TimedOut) {
                Thread.sleep(200)
                assertEquals("$cut: it asked again by itself", null, question())
                assertEquals(JobStatus.PAUSED, now().status)
            }
            // Only an item whose request the lost connection broke may have failed by now.
            if (cut.inside < 0) assertTrue("$cut: ${now().results}", now().results.all { it.outcome == ItemOutcome.DONE })
            whilePaused(disk)
            queue.resume(id)
            var questions = 0
            await({ "the job hangs: ${now()}" }) {
                question()?.let { questions++; answer(it, PromptAnswer.Text("right", false)) }
                // As after a restart, a folder that the server cannot identify needs one more Resume.
                if (now().status == JobStatus.PAUSED && "can't be confirmed on this server" in now().current.orEmpty())
                    queue.resume(id, now().foldersToCheck)
                now().status.finished
            }
            assertEquals("$cut: ${now()}", 1, questions)
            end()
        } finally {
            owner.shutdown()
            target.pool.shutdown()
        }
    }

    private fun ConnectionStore.password(text: String) {
        val c = get("a")!!
        accept(c, snapshot(c).revision, snapshot(c).edit, Secrets(password = text), Secrets())
    }

    /** Why [end] differs from an undisturbed run. Only what a result names may differ. */
    private fun cause(cut: Cut, expected: End, end: End): Cause {
        if (end == expected) return Cause.NONE
        // Usually an item that failed. A lost request for the time or mode of a folder only leaves a note.
        val failed = end.results.filter { it.outcome != ItemOutcome.DONE }
        // Only the folder itself says what was left out with it.
        assertTrue("$cut: ${end.results}", end.results.all { it.name == "folder" || !Regex(LEFT_OUT).containsMatchIn(it.message.orEmpty()) })
        val cause = (end.results - expected.results.toSet()).filter { it in failed || failed.isEmpty() }
            .map { r -> Cause.entries.firstOrNull { it.message?.matches(r.message.orEmpty()) == true } }.distinct().singleOrNull()
        assertTrue("$cut: ${end.results}", cause != null && (cause != Cause.LOST_REQUEST || cut.inside >= 0))
        // The upload of the last item broke. After Resume the job could only report the same.
        assertTrue("$cut did not pause: ${end.results}", end.paused || failed.isNotEmpty() && failed.all { "Connection lost. Check .fx-stage-" in it.message.orEmpty() })
        val named = failed.map { it.name.substringAfterLast('/') }
        val differ = (expected.files.keys + end.files.keys).filter { expected.files[it] != end.files[it] }
            .filter { path -> path.split('/').none { it in named || it.startsWith(".fx") } }
            // The folder of an item that stayed stays too.
            .filterNot { path -> failed.any { it.name.startsWith(path.substringAfterLast('/') + "/") } }
        assertEquals("$cut: $end", emptyList<String>(), differ)
        return cause!!
    }

    /** Cancels the question at the start, and then wherever the server can end a session. */
    private fun everywhere(make: suspend (Server, local: Path) -> Job) {
        val expected = run(Cut(between = 0), make = make)!!
        assertEquals("${expected.results}", JobStatus.COMPLETED, expected.status)
        for (at in listOf<(Int) -> Cut>({ Cut(between = it) }, { Cut(inside = it) })) {
            var last = 1
            val causes = sortedMapOf<String, Int>()
            while (true) {
                val end = run(at(last), make = make) ?: break
                // Without a question only the lost connection is left, which other tests are about.
                val what = if (!end.asked) "no question" else cause(at(last), expected, end).name + if (end.paused) "" else " without a pause"
                causes.merge(what, 1, Int::plus)
                last += STEP
            }
            println("Cancelled up to place ${last - 1}, ${if (at(0).inside == 0) "inside" else "between"}: $causes")
            assertTrue("$last", last > 10)
            run(at(last / 2), cancelJob = true, make = make)
            for (place in 1 until last step maxOf(1, last / 8)) run(at(place), reply = PromptAnswer.TimedOut, make = make)
        }
        run(Cut(between = 0), cancelJob = true, make = make)
        assertEquals(expected, run(Cut(between = 0), reply = PromptAnswer.TimedOut, make = make))
    }

    /** The upload breaks, the job wants to remove its partial file, and the question for that is cancelled. */
    private fun duringAnUpload(make: suspend (Server, local: Path) -> Job) {
        val expected = run(Cut(between = 0), make = make)!!
        for (reply in listOf(PromptAnswer.Cancel, PromptAnswer.TimedOut)) assertEquals(expected, run(Cut(upload = true), reply = reply, make = make))
    }

    /** The server has the time, but the job could not save that. */
    private fun afterTheTime(make: suspend (Server, local: Path) -> Job) {
        val expected = run(Cut(between = 0), make = make)!!
        for (file in NAMES) assertEquals(file, expected, run(Cut(afterTimeOf = "/to/$file"), make = make))
        // For a copy this is the end, so that no later request would pause the job.
        assertEquals("folder", expected, run(Cut(afterTimeOf = "/to/folder"), make = make))
    }

    /** The time of the source proves nothing about the contents, and any other time is an edit. */
    @Test fun aCopyThatSomeoneElseChangedIsStillRefused() {
        for ((time, said) in listOf(1_600_000_000_000 to "SHA-256 read-back did not match. Source kept.", 1_700_000_000_000 to "Item changed. Kept a")) {
            val end = run(Cut(afterTimeOf = "/to/a"), whilePaused = { disk ->
                val copy = disk.resolve("to/a")
                Files.writeString(copy, Files.readString(copy).uppercase())
                copy.toFile().setLastModified(time)
            }) { server, local -> transfer(local.sources(), server.at("/to"), move = true) }!!
            assertEquals(said, end.results.single { it.name == "a" }.message)
            assertEquals(contents("local", "a"), end.files["local/from/a"])
            assertEquals(contents("local", "a").uppercase(), end.files["disk/to/a"])
        }
    }

    private companion object {
        val NAMES = listOf("a", "folder/b", "z")
        /** No two are the same, also not in size. */
        fun contents(side: String, name: String) = "contents of $name in $side" + "!".repeat(NAMES.indexOf(name))
        /** Every place takes minutes, so set FX_EVERY_PLACE for that. */
        val STEP = if (System.getenv("FX_EVERY_PLACE") == null) 5 else 1
        const val LEFT_OUT = "1 item in it was left out too\\."
        const val ID = "[0-9a-f-]{36}"
    }

    /** Where a job does not end like an undisturbed one, as after a restart (ADR-0013). Each names what to check. */
    private enum class Cause(val message: Regex? = null) {
        NONE,
        /** The job noted the name of a partial file, but not yet that the upload was complete. */
        PARTIAL_FILE(Regex("Remote write unresolved\\. Check \\.fx-stage-$ID\\. Source kept\\.( Connection lost\\. Check \\.fx-stage-$ID\\.)?")),
        /** The same for an archive or an extracted file. The job uploads it again, and only warns about the first try. */
        ARCHIVE_UPLOAD(Regex("The upload of \\S+ was interrupted and may still appear on the server\\. Check stage \\.fxpart-$ID in \\S+\\.")),
        /** The job asked for a new folder, but did not see it yet. */
        NEW_FOLDER(Regex("Interrupted folder creation\\. Check folder before retrying\\.( $LEFT_OUT)?")),
        /** Not the question but the lost connection failed a request. */
        LOST_REQUEST(Regex("(Copied but could not remove the source\\. )?Connection lost(\\. Check \\.fx-stage-$ID\\.|\\. $LEFT_OUT)?|Kept because a child could not be deleted" +
            "|(Source folder kept\\. This storage cannot guarantee that only an empty folder will be deleted\\. )?(mode|modification time) not preserved")),
    }

    private fun transfer(from: List<Location>, to: Location, move: Boolean) = Job(TransferJob, JSONObject()
        .put("sources", JSONArray(from.map { it.toJson() })).put("dest", to.toJson()).put("move", move)
        .put("verify", true).put("preserveTime", true).put("preserveMode", true))

    private fun Path.sources() = listOf("a", "folder", "z").map { resolve("from/$it").loc() }
    private fun Server.sources() = listOf("a", "folder", "z").map { at("/from/$it") }

    /**
     * The app was stopped during a copy from the server. After its start the open folder and the job need the
     * sign-in at the same time.
     */
    private fun afterARestart(reply: PromptAnswer, listFirst: Boolean) = runBlocking {
        val here = Files.createTempDirectory(root, "restart")
        val to = Files.createDirectories(here.resolve("local/to"))
        val disk = here.resolve("disk")
        Files.createDirectories(disk.resolve("from/folder"))
        for (name in NAMES) Files.writeString(disk.resolve("from/$name"), contents("disk", name))
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) = session.promoted()
            override fun stop(session: ForegroundSession) = Unit
        }
        val kind = TransferJob.kind
        val jobs = here.resolve("jobs")

        val before = Server(disk, Cut(between = 8))
        before.store.password("right")
        val spec = withRemoteCancellation { transfer(before.sources(), to.loc(), move = false) }.spec
        val stopped = JobQueue({ JobJournal(here.resolve("old").toFile()) }, mapOf(kind to WithoutWaits(TransferJob)), foreground, { error("No Android context") })
        stopped.start()
        val id = stopped.submit(kind, "Job", spec)
        await({ "no question before the stop: ${stopped.jobs.value}" }) { question() != null }
        here.resolve("old").toFile().copyRecursively(jobs.toFile())
        answer(question()!!, PromptAnswer.Cancel)
        await({ "still running" }) { stopped.jobs.value.single().status == JobStatus.PAUSED }
        before.pool.shutdown()

        val server = Server(disk, Cut())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val workspace = WorkspaceStore(scope, { to.toString() })
        val refreshing = RefreshingJob(WithoutWaits(TransferJob)) { workspace.refreshShowing(null) }
        val queue = JobQueue({ JobJournal(jobs.toFile()) }, mapOf(kind to refreshing), foreground, { error("No Android context") })
        fun now() = queue.jobs.value.singleOrNull { it.id == id }
        var tab = ""
        fun shown() = workspace.dirs.value[tab]
        fun nothingAsked(what: String) = repeat(30) { Thread.sleep(10); assertEquals(what, null, question()) }
        fun open() { tab = workspace.openTab(server.at("/from")) }
        try {
            if (listFirst) { open(); await({ "the list does not ask" }) { question() != null } }
            queue.start()
            await({ "not restored" }) { now() != null }
            if (now()!!.status == JobStatus.PAUSED) queue.resume(id)
            if (!listFirst) { await({ "the job does not ask: ${now()}" }) { question() != null }; open() }
            await({ "the job does not run: ${now()}" }) { now()!!.status == JobStatus.RUNNING }
            Thread.sleep(100)
            assertEquals("one question for both", 1, RemotePrompts.pending.value.count { it.id !in seen })

            answer(question()!!, reply)
            await({ "the job hangs: ${now()}" }) { question() != null || now()!!.status == JobStatus.PAUSED && shown()?.loading == false }
            nothingAsked("a second question after the first was given up")
            assertEquals(JobStatus.PAUSED, now()!!.status)
            assertEquals(FsError.AUTH, shown()?.error?.error)
            workspace.refreshShowing(null)
            nothingAsked("a refresh by the app asked")
            assertEquals(FsError.AUTH, shown()?.error?.error)

            workspace.refresh(tab)
            await({ "Retry does not ask" }) { question() != null }
            // A refresh by the app does not take the question of the user away.
            workspace.refreshShowing(null)
            Thread.sleep(100)
            await({ "the question of Retry is gone" }) { question() != null }
            answer(question()!!, PromptAnswer.Cancel)
            await({ "still loading" }) { shown()?.loading == false }
            nothingAsked("a question after the cancelled Retry")

            queue.resume(id)
            await({ "Resume does not ask: ${now()}" }) { question() != null }
            answer(question()!!, PromptAnswer.Text("right", false))
            await({ "not finished: ${now()}" }) { now()!!.status.finished }
            await({ "not listed: ${shown()}" }) { shown()?.loading == false && shown()?.error == null }
            assertEquals(listOf("a", "folder", "z"), shown()!!.entries.map { it.name }.sorted())
            nothingAsked("a question after the sign-in")
            assertEquals("${now()}", JobStatus.COMPLETED, now()!!.status)
            for (name in NAMES) assertEquals(contents("disk", name), Files.readString(to.resolve(name)))
        } finally {
            scope.cancel()
            server.pool.shutdown()
        }
    }

    @Test fun cancelAfterARestartWithTheListFirst() = afterARestart(PromptAnswer.Cancel, listFirst = true)
    @Test fun cancelAfterARestartWithTheJobFirst() = afterARestart(PromptAnswer.Cancel, listFirst = false)
    @Test fun noAnswerAfterARestartWithTheListFirst() = afterARestart(PromptAnswer.TimedOut, listFirst = true)
    @Test fun noAnswerAfterARestartWithTheJobFirst() = afterARestart(PromptAnswer.TimedOut, listFirst = false)

    @Test fun copyToTheServer() = everywhere { server, local -> transfer(local.sources(), server.at("/to"), move = false) }
    @Test fun copyFromTheServer() = everywhere { server, local -> transfer(server.sources(), local.resolve("to").loc(), move = false) }
    @Test fun moveToTheServer() = everywhere { server, local -> transfer(local.sources(), server.at("/to"), move = true) }
    @Test fun moveFromTheServer() = everywhere { server, local -> transfer(server.sources(), local.resolve("to").loc(), move = true) }
    @Test fun moveOnTheServer() = everywhere { server, _ -> transfer(server.sources(), server.at("/to"), move = true) }

    @Test fun delete() = everywhere { server, _ ->
        Job(DeleteJob, Operations.prepareDelete(server.sources().map { FileSystems.of(it).stat(it) }))
    }

    @Test fun createAnArchive() = everywhere { server, _ ->
        Job(CreateJob, CreateJob.spec(server.sources(), server.at("/to"), "new.zip", ArchiveFormat.ZIP, null))
    }

    @Test fun extractAnArchive() = everywhere { server, local ->
        Job(ExtractJob, ExtractJob.spec(local.resolve("in.zip").loc(), null, server.at("/to"), null, null))
    }

    @Test fun copyOneFileToTheServer() = everywhere { server, local -> transfer(local.sources().take(1), server.at("/to"), move = false) }

    @Test fun createAnArchiveWhoseUploadBreaks() = duringAnUpload { server, local ->
        Job(CreateJob, CreateJob.spec(local.sources(), server.at("/to"), "new.zip", ArchiveFormat.ZIP, null))
    }
    @Test fun extractAnArchiveWhoseUploadBreaks() = duringAnUpload { server, local ->
        Job(ExtractJob, ExtractJob.spec(local.resolve("in.zip").loc(), null, server.at("/to"), null, null))
    }

    @Test fun copyWhoseTimeWasSet() = afterTheTime { server, local -> transfer(local.sources(), server.at("/to"), move = false) }
    @Test fun moveWhoseTimeWasSet() = afterTheTime { server, local -> transfer(local.sources(), server.at("/to"), move = true) }
}
