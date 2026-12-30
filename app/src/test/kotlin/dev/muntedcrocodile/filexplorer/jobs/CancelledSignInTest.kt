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
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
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
import java.util.zip.ZipOutputStream
import kotlin.io.path.name

/** The user cancels the question of a job itself, or does not answer it in time. It pauses, and only Resume asks again. */
class CancelledSignInTest {
    private val root = TestEnv.init()

    @After fun cleanUp() {
        RemotePrompts.pending.value.forEach { RemotePrompts.answer(it.id, PromptAnswer.Cancel) }
        root.toFile().deleteRecursively()
    }

    /** A folder as a server. It ends its sessions at the look number [last] at whether it is alive, so between two requests. */
    private inner class Server(val disk: Path, val last: Int) {
        val store = ConnectionStore(disk.resolveSibling("profiles").toFile(), disk.resolveSibling("secrets").toFile(), null)
            .also { it.save(Connection("a", Protocol.SFTP, "Server", "host", username = "me")) }
        private val credentials = InteractiveCredentials(store)
        private var looks = 0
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

        private inner class Session : ProtocolSession {
            var open = true
            init { sessions += this }
            override val alive: Boolean get() {
                if (open && ++looks == last) {
                    sessions.forEach { it.open = false }
                    store.forget("a", password = true)
                }
                return open
            }
            private fun file(path: String) = disk.resolve(path.removePrefix("/"))
            private fun look(path: String, file: Path): RemoteStat {
                if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) throw FsException(FsError.NOT_FOUND, "$path is missing")
                val a = Files.readAttributes(file, BasicFileAttributes::class.java)
                return RemoteStat(path, if (path == "/") "/" else file.name, if (a.isDirectory) EntryType.DIRECTORY else EntryType.FILE,
                    size = if (a.isDirectory) null else a.size(), modified = a.lastModifiedTime().toMillis() / 1000 * 1000)
            }
            override fun list(path: String) = Files.list(file(path)).use { all -> all.toList() }.sorted()
                .map { look("${path.trimEnd('/')}/${it.name}", it) }
            override fun stat(path: String) = look(path, file(path))
            override fun openInput(path: String, offset: Long) = Files.newInputStream(file(path)).also { it.skip(offset) }
            override fun openOutput(path: String, append: Boolean): OutputStream =
                Files.newOutputStream(file(path), StandardOpenOption.CREATE, if (append) StandardOpenOption.APPEND else StandardOpenOption.TRUNCATE_EXISTING)
            override fun openStage(expected: RemoteStat) = openOutput(expected.path, append = false)
            override fun mkdir(path: String) { Files.createDirectory(file(path)) }
            override fun createFile(path: String) { Files.createFile(file(path)) }
            override fun delete(path: String) = Files.delete(file(path))
            override fun rename(from: String, to: String) { Files.move(file(from), file(to)) }
            override fun setModified(path: String, millis: Long): Boolean {
                Files.setLastModifiedTime(file(path), FileTime.fromMillis(millis))
                return true
            }
            override fun setMode(path: String, mode: Int) = Unit
            override fun capabilities() = Capabilities(write = true, rename = true, chmod = true, setModified = true, nativeMove = true,
                emptyOnlyDelete = true, publishNoReplace = true, recoverableReplace = true)
            override fun close() { open = false }
        }
    }

    /** What a job left behind: the files with their contents, and its results. */
    private data class End(val files: Map<String, String>, val results: List<ItemResult>)

    private class Job(val kind: JobKind, val spec: JSONObject)

    /** Nobody else changes the files here, so waiting for a new time would only take long. */
    private class WithoutWaits(private val real: JobKind) : JobKind by real {
        override suspend fun run(spec: JSONObject, ctx: JobContext) =
            real.run(spec, object : JobContext by ctx { override suspend fun waitFor(millis: Long) = Unit })
    }

    private fun files(vararg folders: Path) = folders.flatMap { folder ->
        Files.walk(folder).use { it.toList() }.map { "${folder.name}/${folder.relativize(it)}" to it }
    }.associate { (name, at) ->
        name to when {
            Files.isDirectory(at) -> "folder"
            name.endsWith(".zip") -> "archive"
            else -> Files.readString(at)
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

    /** Runs the job on fresh files. The session ends at [last], 0 for a job that starts without one. Null if the job ended before that. */
    private fun run(last: Int, cancelJob: Boolean = false, reply: PromptAnswer = PromptAnswer.Cancel, make: suspend (Server, local: Path) -> Job): End? = runBlocking {
        val here = Files.createTempDirectory(root, "run")
        val local = Files.createDirectory(here.resolve("local"))
        val disk = Files.createDirectory(here.resolve("disk"))
        for (side in listOf(local, disk)) {
            Files.createDirectories(side.resolve("from/folder"))
            Files.createDirectory(side.resolve("to"))
            for (name in listOf("a", "folder/b", "z")) Files.writeString(side.resolve("from/$name"), "contents of $name")
            Files.walk(side).use { all -> all.toList() }.forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(1_600_000_000_000)) }
        }
        ZipOutputStream(Files.newOutputStream(local.resolve("in.zip"))).use { zip ->
            for (name in listOf("a", "folder/b", "z")) { zip.putNextEntry(ZipEntry(name)); zip.write("contents of $name".toByteArray()) }
        }
        val server = Server(disk, Int.MAX_VALUE)
        server.store.password("right")
        val job = withRemoteCancellation { make(server, local) }
        server.pool.shutdown()
        server.store.forget("a", password = true)

        val target = Server(disk, last)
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
            if (last > 0) {
                await({ "no first question: ${now()}" }) { question() != null }
                answer(question()!!, PromptAnswer.Text("right", false))
            }
            await({ "the job hangs: ${now()}" }, ::settled)
            val asked = question()
            if (asked == null) {
                assertEquals("$last: ${now()}", JobStatus.COMPLETED, now().status)
                return@runBlocking null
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
            assertEquals("$last: ${now()}", null, question())
            assertEquals("$last: ${now()}", JobStatus.PAUSED, now().status)
            assertEquals(if (reply == PromptAnswer.TimedOut) "Nobody answered the sign-in question in time. Choose Resume to be asked again."
                else "Sign-in was cancelled. Choose Resume to sign in.", now().current)
            if (reply == PromptAnswer.TimedOut) {
                Thread.sleep(200)
                assertEquals("$last: it asked again by itself", null, question())
                assertEquals(JobStatus.PAUSED, now().status)
            }
            assertTrue("$last: ${now().results}", now().results.all { it.outcome == ItemOutcome.DONE })
            queue.resume(id)
            var questions = 0
            await({ "the job hangs: ${now()}" }) {
                question()?.let { questions++; answer(it, PromptAnswer.Text("right", false)) }
                // As after a restart, a folder that the server cannot identify needs one more Resume.
                if (now().status == JobStatus.PAUSED && "can't be confirmed on this server" in now().current.orEmpty()) queue.resume(id)
                now().status.finished
            }
            assertEquals("$last: ${now()}", 1, questions)
            val failed = now().results.filter { it.outcome != ItemOutcome.DONE }
            assertTrue("$last: $failed", failed.size <= 1 && failed.all { it.outcome == ItemOutcome.FAILED && INTERRUPTED.containsMatchIn(it.message.orEmpty()) })
            assertEquals("$last: ${now()}", if (failed.isEmpty()) JobStatus.COMPLETED else JobStatus.COMPLETED_WITH_ISSUES, now().status)
            End(files(local, disk), now().results)
        } finally {
            owner.shutdown()
            target.pool.shutdown()
        }
    }

    private fun ConnectionStore.password(text: String) {
        val c = get("a")!!
        accept(c, snapshot(c).revision, snapshot(c).edit, Secrets(password = text), Secrets())
    }

    /** Cancels the question at the start, and then between any two requests. The end is always the same. */
    private fun everywhere(make: suspend (Server, local: Path) -> Job) {
        val expected = run(0, make = make)!!
        var last = 1
        var interrupted = 0
        while (true) {
            val end = run(last, make = make) ?: break
            if (end.results.all { it.outcome == ItemOutcome.DONE }) assertEquals("$last", expected, end)
            else {
                // The job names one file that it could not finish or confirm. Everything else is done, and no contents are lost.
                interrupted++
                val lost = expected.files.values.toSet() - end.files.values.toSet()
                assertEquals("$last: ${end.files}", emptySet<String>(), lost)
            }
            last++
        }
        println("Cancelled at ${last - 1} places, $interrupted during an upload")
        assertTrue("$interrupted of $last", last > 10 && interrupted < last / 3)
        run(0, cancelJob = true, make = make)
        run(last / 2, cancelJob = true, make = make)
        assertEquals(expected, run(0, reply = PromptAnswer.TimedOut, make = make))
        for (at in 1 until last step maxOf(1, last / 8)) run(at, reply = PromptAnswer.TimedOut, make = make)
    }

    private companion object {
        /** As after a restart inside an upload, the job does not trust or remove what the server may have (ADR-0013). */
        val INTERRUPTED = Regex("Remote write unresolved\\. Check |upload of .* was interrupted and may still appear|^Item changed\\. Kept |^Interrupted folder creation\\. Check ")
    }

    private fun transfer(from: List<Location>, to: Location, move: Boolean) = Job(TransferJob, JSONObject()
        .put("sources", JSONArray(from.map { it.toJson() })).put("dest", to.toJson()).put("move", move)
        .put("verify", true).put("preserveTime", true).put("preserveMode", true))

    private fun Path.sources() = listOf("a", "folder", "z").map { resolve("from/$it").loc() }
    private fun Server.sources() = listOf("a", "folder", "z").map { at("/from/$it") }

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
}
