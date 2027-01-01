// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import dev.muntedcrocodile.filexplorer.archive.ArchiveErrors
import dev.muntedcrocodile.filexplorer.archive.ArchiveFormat
import dev.muntedcrocodile.filexplorer.archive.ArchivePasswords
import dev.muntedcrocodile.filexplorer.archive.ArchiveStaging
import dev.muntedcrocodile.filexplorer.archive.CreateJob
import dev.muntedcrocodile.filexplorer.archive.ExtractJob
import dev.muntedcrocodile.filexplorer.archive.FakeProviderFileSystem
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.CancelStatus
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.HttpAuth
import dev.muntedcrocodile.filexplorer.remote.InteractiveCredentials
import dev.muntedcrocodile.filexplorer.remote.LocalNetwork
import dev.muntedcrocodile.filexplorer.remote.LocalNetworkBlocked
import dev.muntedcrocodile.filexplorer.remote.LocalNetworkPause
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.ProtocolSession
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import dev.muntedcrocodile.filexplorer.remote.RemotePaths
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.WebDavSession
import dev.muntedcrocodile.filexplorer.remote.requireStage
import dev.muntedcrocodile.filexplorer.remote.sftpCapabilities
import dev.muntedcrocodile.filexplorer.remote.smbCapabilities
import dev.muntedcrocodile.filexplorer.remote.webDavCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread

/**
 * Every kind of job on a server for which Android starts to need the permission in the middle. Each
 * request of the app needs a new connection here, and each run blocks from another one on.
 */
class LocalNetworkJobsTest {
    private val root = TestEnv.init().also { ArchiveStaging.init(it.resolve("archive-copies").toFile()) }
    private val closers = mutableListOf<() -> Unit>()
    private val runs = AtomicInteger()

    @After fun cleanup() {
        closers.forEach { it() }
        FileSystems.register(FakeProviderFileSystem)
        FileSystems.register(JavaIoFileSystem)
        root.toFile().deleteRecursively()
    }

    private companion object { val SERVERS = listOf(Protocol.SMB, Protocol.WEBDAV) }

    private class Node(val bytes: ByteArray, val time: Long, val id: Long)

    /** Files in memory. What a blocked connection was for never gets here. */
    private class Server(val protocol: Protocol) {
        val folders = sortedSetOf("/")
        val files = sortedMapOf<String, Node>()
        val connections = AtomicInteger()
        @Volatile var blockedFrom = Int.MAX_VALUE
        /** WebDAV also connects in the middle of a session: for an upload, or after this many moves. */
        @Volatile var blockedUpload = false
        @Volatile var blockedAfterMoves = Int.MAX_VALUE
        /** Reading a file from the server. */
        @Volatile var blockedInput = false
        /** Runs in the middle of a file that is read from the server. */
        @Volatile var halfWay: (() -> Unit)? = null
        /** The file that is being read loses its connection, and with [offline] there is no new one. */
        @Volatile var lost = false
        @Volatile var offline = false
        /** The next upload loses its connection, and the next one is blocked. */
        @Volatile var lostUpload = false
        /** Blocks the first request after the time of a file was set. */
        @Volatile var blockedAfterTime = false
        @Volatile var chmod = false
        val modes = mutableListOf<String>()
        @Volatile var onConnect: () -> Unit = {}
        private var ids = 0L
        val dav get() = protocol == Protocol.WEBDAV

        fun put(path: String, text: String) { files[path] = Node(text.toByteArray(), 1_600_000_000_000, ++ids) }
        fun texts() = files.mapValues { it.value.bytes.decodeToString() }

        @Synchronized fun open(conn: Connection): ProtocolSession {
            onConnect()
            if (offline) throw FsException(FsError.DISCONNECTED, "Cannot reach it")
            if (connections.getAndIncrement() >= blockedFrom) throw blocked(conn)
            return Session(conn)
        }
        private fun blocked(conn: Connection) = LocalNetwork.blocked(conn,
            FsException(FsError.DISCONNECTED, "Cannot reach it", LocalNetworkBlocked(null)))!!
        fun allow() { blockedInput = false; blockedFrom = Int.MAX_VALUE; blockedUpload = false; blockedAfterMoves = Int.MAX_VALUE; blockedAfterTime = false }

        /** As a WebDAV server: status, further headers and contents. */
        fun answer(method: String, path: String, headers: Map<String, String>, body: ByteArray, decode: (String) -> String): Triple<String, String, ByteArray> {
            fun reply(status: String, extra: String = "", content: String = "") = Triple(status, extra, content.toByteArray())
            fun tag(path: String) = files[path]?.let { "ETag: \"${it.id}\"\r\n" }.orEmpty()
            fun exists(path: String) = path in files || path in folders
            when (method) {
                "PUT" -> {
                    if (exists(path)) return reply("412 Precondition Failed")
                    files[path] = Node(body, 1_600_000_005_000, ++ids)
                    return reply("201 Created", tag(path))
                }
                "MKCOL" -> return if (folders.add(path)) reply("201 Created") else reply("405 Method Not Allowed")
            }
            if (!exists(path)) return reply("404 Not Found")
            fun under(it: String) = it == path || it.startsWith("$path/")
            return when (method) {
                "GET" -> Triple("200 OK", tag(path), files.getValue(path).bytes)
                "DELETE" -> { files.keys.removeAll(::under); folders.removeAll(::under); reply("204 No Content") }
                "MOVE" -> {
                    val to = decode(java.net.URI(headers.getValue("destination")).rawPath)
                    if (exists(to)) return reply("412 Precondition Failed")
                    for (from in files.keys.filter(::under)) files[to + from.removePrefix(path)] = files.remove(from)!!
                    for (from in folders.filter(::under)) { folders.remove(from); folders.add(to + from.removePrefix(path)) }
                    reply("201 Created")
                }
                "PROPFIND" -> {
                    val shown = listOf(path) + if (headers["depth"] == "0") emptyList()
                        else (folders + files.keys).filter { it != "/" && it != path && RemotePaths.parent(it) == path }
                    reply("207 Multi-Status", content = shown.joinToString("", "<multistatus xmlns=\"DAV:\">", "</multistatus>") {
                        val file = files[it]
                        val props = if (file == null) "<resourcetype><collection/></resourcetype>"
                            else "<resourcetype/><getcontentlength>${file.bytes.size}</getcontentlength><getetag>\"${file.id}\"</getetag>"
                        "<response><href>$it${if (file == null && it != "/") "/" else ""}</href><propstat><prop>$props</prop>" +
                            "<status>HTTP/1.1 200 OK</status></propstat></response>"
                    })
                }
                else -> reply("405 Method Not Allowed")
            }
        }

        private inner class Session(private val conn: Connection) : ProtocolSession {
            override val alive get() = false
            override fun close() {}
            override val moveChangesValidators get() = false
            override fun capabilities() = if (dav) webDavCapabilities()
                else if (protocol == Protocol.SFTP) sftpCapabilities(posixRename = true, hardlink = true) else smbCapabilities("3.1.1").copy(chmod = chmod)
            override fun setMode(path: String, mode: Int) { modes += path }
            override fun stat(path: String): RemoteStat {
                if (blockedAfterMoves <= 0) throw blocked(conn)
                if (path in folders) return RemoteStat(path, RemotePaths.name(path), EntryType.DIRECTORY)
                val node = files[path] ?: throw FsException(FsError.NOT_FOUND, "Not found: $path")
                return RemoteStat(path, RemotePaths.name(path), EntryType.FILE, node.bytes.size.toLong(), node.time,
                    inode = node.id.takeIf { protocol == Protocol.SMB }, etag = "\"${node.id}\"".takeIf { dav })
            }
            override fun list(path: String) = (folders + files.keys).filter { it != "/" && RemotePaths.parent(it) == path }.map(::stat)
            override fun openInput(path: String, offset: Long): InputStream {
                while (blockedInput) blocked(conn).let { if (!LocalNetwork.waited(conn, it)) throw it }
                return (files[path] ?: throw FsException(FsError.NOT_FOUND, path)).bytes.let { bytes ->
                    val stop = halfWay ?: return bytes.inputStream().also { it.skip(offset) }
                    val half = bytes.size / 2
                    java.io.SequenceInputStream(bytes.inputStream(0, half), object : java.io.FilterInputStream(bytes.inputStream(half, bytes.size - half)) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int { stop(); return super.read(b, off, len) }
                    })
                }
            }
            private fun store(path: String) = object : ByteArrayOutputStream() {
                override fun close() { files[path] = Node(toByteArray(), 1_600_000_005_000, files[path]?.id?.takeUnless { dav } ?: ++ids) }
            }
            override fun openOutput(path: String, append: Boolean): OutputStream = store(path)
            override fun openStage(expected: RemoteStat): OutputStream { stat(expected.path).requireStage(expected); return store(expected.path) }
            override fun writeWithReceipt(path: String, write: (OutputStream) -> Unit): String? {
                while (blockedUpload) blocked(conn).let { if (!LocalNetwork.waited(conn, it)) throw it }
                store(path).use(write)
                if (lostUpload) {
                    lostUpload = false
                    blockedFrom = 0
                    throw FsException(FsError.DISCONNECTED, "Connection reset")
                }
                return if (dav) stat(path).etag else null
            }
            override fun mkdir(path: String) { if (!folders.add(path)) throw FsException(FsError.EXISTS, path) }
            override fun createFile(path: String) {
                if (path in files) throw FsException(FsError.EXISTS, path)
                files[path] = Node(ByteArray(0), 1_600_000_005_000, ++ids)
            }
            override fun delete(path: String) {
                if (files.remove(path) != null) return
                if (list(path).isNotEmpty()) throw FsException(FsError.NOT_EMPTY, path)
                if (!folders.remove(path)) throw FsException(FsError.NOT_FOUND, path)
            }
            override fun rename(from: String, to: String) {
                if (to in files || to in folders) throw FsException(FsError.EXISTS, to)
                files[to] = files.remove(from) ?: throw FsException(FsError.NOT_FOUND, from)
                if (blockedAfterMoves != Int.MAX_VALUE && --blockedAfterMoves == 0) blockedFrom = 0
            }
            override fun setModified(path: String, millis: Long): Boolean {
                files[path]?.let { files[path] = Node(it.bytes, millis, it.id) }
                if (blockedAfterTime) blockedFrom = 0
                return !dav
            }
        }
    }

    /** The files of [server] behind real HTTP. Every request needs a new connection. */
    private class Http(private val server: Server) : Closeable {
        private val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val url = "http://127.0.0.1:${listener.localPort}/".toHttpUrl()
        private val sockets = object : SocketFactory() {
            override fun createSocket(): Socket = object : Socket() {
                override fun connect(endpoint: SocketAddress?, timeout: Int) {
                    if (server.connections.getAndIncrement() >= server.blockedFrom) throw LocalNetworkBlocked(null)
                    super.connect(endpoint, timeout)
                }
            }
            override fun createSocket(host: String, port: Int): Socket = error("Not used")
            override fun createSocket(host: InetAddress, port: Int): Socket = error("Not used")
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = error("Not used")
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = error("Not used")
        }
        private val client = OkHttpClient.Builder().socketFactory(sockets).build()
        init {
            thread(isDaemon = true) { runCatching { while (true) listener.accept().use { runCatching { serve(it) } } } }
        }
        fun open(conn: Connection): ProtocolSession = WebDavSession(conn, client, url, HttpAuth("", "", "127.0.0.1", listener.localPort))
        override fun close() = listener.close()

        private fun serve(socket: Socket) {
            socket.soTimeout = 5_000
            val input = socket.getInputStream().buffered()
            fun line(): String {
                val text = StringBuilder()
                while (true) { val c = input.read(); if (c < 0 || c == 10) return text.toString().trimEnd('\r'); text.append(c.toChar()) }
            }
            val (method, target) = line().split(' ').ifEmpty { return }
            val headers = generateSequence { line().ifEmpty { null } }
                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
            val body = ByteArrayOutputStream()
            headers["content-length"]?.let { body.write(input.readNBytes(it.toInt())) }
            if (headers["transfer-encoding"] == "chunked") while (true) {
                val size = line().toInt(16)
                body.write(input.readNBytes(size)); line()
                if (size == 0) break
            }
            fun path(raw: String) = URLDecoder.decode(raw, "UTF-8").trimEnd('/').ifEmpty { "/" }
            val (status, extra, content) = synchronized(server) { server.answer(method, path(target), headers, body.toByteArray(), ::path) }
            socket.getOutputStream().write(("HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: ${content.size}\r\n$extra\r\n").toByteArray() + content)
        }
    }

    private inner class Setup(val server: Server, val local: Path, opener: (Connection) -> ProtocolSession = server::open) {
        private val number = runs.incrementAndGet()
        private val store = ConnectionStore(root.resolve("profiles-$number").toFile(), root.resolve("secrets-$number").toFile(), null).also {
            Remote.init(it)
            it.save(Connection("lan-$number", server.protocol, "NAS", "nas.example", username = "me", share = if (server.dav) "" else "s"))
        }
        val conn = store.get("lan-$number")!!
        private val pool = SessionPool(store::get, InteractiveCredentials(store), scheduleReaper = false, opener = opener)
        @Volatile var service: ForegroundSession? = null
            private set
        private val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) { service = session; session.promoted() }
            override fun stop(session: ForegroundSession) = Unit
        }
        private val journal = root.resolve("jobs-$number").toFile()
        var queue = queueOver(journal)
            private set

        private fun queueOver(folder: File): JobQueue {
            val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
            closers += { owner.shutdownNow(); owner.awaitTermination(5, TimeUnit.SECONDS) }
            return JobQueue({ JobJournal(folder) },
                listOf(DeleteJob, TransferJob, ChecksumJob, CreateJob, ExtractJob).associateBy { it.kind }, foreground,
                { error("No Android context") }, owner) { true }.also { it.start() }
        }

        /** What the next start of the app finds. The old queue never goes on. */
        suspend fun restart() {
            val copy = File(journal.path + "-restarted")
            journal.copyRecursively(copy)
            ArchiveStaging.init(root.resolve("archive-copies").toFile()) // finds complete copies only
            before = queue
            queue = queueOver(copy)
            queue.loaded.first { it }
        }
        private var before: JobQueue? = null

        /** A job that still waits would keep its thread from all later tests. */
        suspend fun end() {
            for (q in listOfNotNull(before, queue)) for (job in q.jobs.value.filter { !it.status.finished })
                withTimeoutOrNull(5_000) { q.cancel(job.id).first { it == CancelStatus.CANCELLED || it == CancelStatus.NOT_CANCELLED } }
        }

        fun at(path: String) = Location.Remote(conn.id, path, conn.address, conn.fingerprint)

        init {
            FileSystems.register(TransferTestFs(root))
            FileSystems.register(RemoteFileSystem(pool))
            closers += { pool.shutdown() }
        }

        suspend fun until(id: String, done: (JobSnapshot) -> Boolean): JobSnapshot {
            while (true) {
                val job = queue.jobs.first { all -> all.any { it.id == id && (done(it) || it.status == JobStatus.WAITING) } }.single { it.id == id }
                if (done(job)) return job
                job.question!!.answer.complete(ConflictDecision(ConflictChoice.REPLACE))
                queue.jobs.first { all -> all.single { it.id == id }.status != JobStatus.WAITING }
            }
        }
    }

    private class Case(val kind: JobKind, val spec: JSONObject, val check: (JobSnapshot) -> Unit)

    /**
     * Runs the job once without a block, then with the block at each of its connections. Returns
     * what went wrong. [allowed] is asked about a result that is not as without the block. With
     * [restart] the app ends while the job waits. With no [maxHolds] the job starts over from its checkpoint.
     */
    private fun sweep(protocol: Protocol, restart: Boolean = false, maxHolds: Int = 16, http: Boolean = false, mayEnd: Boolean = false, allowed: (JobSnapshot, Server) -> Boolean = { _, _ -> false }, prepare: Setup.() -> Case): List<String> {
        val problems = mutableListOf<String>()
        fun JobSnapshot.numbers() = listOf(itemsDone, itemsTotal, bytesDone, bytesTotal)
        var unblocked: JobSnapshot? = null
        fun run(blockAt: Int): Int = runBlocking {
            val server = Server(protocol)
            val folder = Files.createDirectory(root.resolve("run-${runs.incrementAndGet()}"))
            val web = if (http) Http(server).also { closers += it::close } else null
            val setup = if (web == null) Setup(server, folder) else Setup(server, folder, web::open)
            val case = setup.prepare()
            setup.queue.maxHolds = maxHolds
            server.connections.set(0)
            server.blockedFrom = blockAt
            try {
                withTimeout(8_000) {
                    val id = setup.queue.submit(case.kind.kind, "Job", case.spec)
                    var job = setup.until(id) { it.status == JobStatus.PAUSED || it.status.finished }
                    if (blockAt < Int.MAX_VALUE) {
                        if (job.status != JobStatus.PAUSED || "not allowed to connect to devices on your local network" !in job.current.orEmpty()) {
                            if (mayEnd && allowed(job, server)) return@withTimeout
                            problems += "$blockAt: not paused with the reason, but ${job.status} ${job.current} ${job.results}"
                            return@withTimeout
                        }
                        if (job.results.any { it.outcome == ItemOutcome.FAILED }) problems += "$blockAt: failure before the pause ${job.results}"
                        server.blockedFrom = Int.MAX_VALUE
                        val paused = job.current
                        // The item in hand is not counted, and neither total has changed.
                        val waiting = job.numbers()
                        val whole = unblocked!!
                        if (job.itemsDone > whole.itemsDone || job.bytesDone > whole.bytesDone ||
                            (job.itemsTotal ?: whole.itemsTotal) != whole.itemsTotal || (job.bytesTotal ?: whole.bytesTotal) != whole.bytesTotal)
                            problems += "$blockAt: waits at $waiting of ${whole.numbers()}"
                        if (job.results.size > job.itemsDone) problems += "$blockAt: ${job.results.size} results, but ${job.itemsDone} counted"
                        if (restart) {
                            setup.restart()
                            job = setup.queue.jobs.value.single()
                            if (job.numbers() != waiting) problems += "$blockAt: after the restart ${job.numbers()} and not $waiting"
                            // A deletion always asks once more after a restart.
                            val text = if (case.kind == DeleteJob) "Choose Resume to confirm deletion after restart." else paused
                            if (job.status != JobStatus.PAUSED || job.current != text) problems += "$blockAt: after the restart ${job.status} ${job.current}"
                        }
                        setup.queue.resume(id)
                        job = setup.until(id) { it.status.finished || (it.status == JobStatus.PAUSED && it.current != job.current) }
                    }
                    if (blockAt == Int.MAX_VALUE) unblocked = job
                    else {
                        // The bytes of a failed item don't count as done.
                        val failed = job.results.any { it.outcome == ItemOutcome.FAILED }
                        var whole = if (failed) unblocked!!.copy(bytesDone = job.bytesDone) else unblocked!!
                        // With only folders left to remove, a move that starts over names no total of bytes.
                        if (case.kind == TransferJob && maxHolds == 0 && job.bytesTotal == null) whole = whole.copy(bytesTotal = null)
                        if (job.numbers() != whole.numbers()) problems += "$blockAt: ends with ${job.numbers()} and not ${whole.numbers()}"
                    }
                    if (blockAt < Int.MAX_VALUE && allowed(job, server)) return@withTimeout
                    runCatching {
                        assertEquals("${job.current} ${job.error} ${job.results}", JobStatus.COMPLETED, job.status)
                        case.check(job)
                        assertTrue("left ${server.files.keys}", server.files.keys.none { "/.f" in it })
                    }.onFailure { problems += "$blockAt: ${it.message}" }
                }
            } catch (e: TimeoutCancellationException) {
                problems += "$blockAt: hangs at ${setup.queue.jobs.value.map { it.status to it.current }}"
            }
            server.allow()
            setup.end()
            server.connections.get()
        }
        val total = run(Int.MAX_VALUE)
        assertEquals(emptyList<String>(), problems)
        for (n in 0 until total step if (restart) maxOf(1, total / 10) else 1) run(n)
        println("$protocol: blocked at each of $total connections")
        return problems
    }

    private fun assertNone(problems: List<String>) = assertTrue("${problems.size}:\n" + problems.joinToString("\n") { it.take(400) }, problems.isEmpty())
    private fun json(items: List<Location>) = JSONArray(items.map { it.toJson() })

    private fun checksum(restart: Boolean = false, maxHolds: Int = 16) = assertNone(sweep(Protocol.SMB, restart, maxHolds) {
        for (i in 1..3) server.put("/$i", "text $i")
        Case(ChecksumJob, JSONObject().put("targets", json((1..3).map { at("/$it") })).put("algorithm", "SHA-256")) { job ->
            assertEquals(listOf("1", "2", "3"), job.results.map { it.name.substringAfterLast('/') })
        }
    })
    @Test fun aChecksumJobPauses() = checksum()
    @Test fun aChecksumJobGoesOnAfterARestart() = checksum(restart = true)
    @Test fun aChecksumJobStartsOverIfTooManyJobsWait() = checksum(maxHolds = 0)

    private fun createFromServer(restart: Boolean = false, maxHolds: Int = 16) = assertNone(sweep(Protocol.SMB, restart, maxHolds) {
        server.folders += "/f"
        for (i in 1..3) server.put("/f/$i", "text $i")
        Case(CreateJob, CreateJob.spec(listOf(at("/f")), local.loc(), "a.zip", ArchiveFormat.ZIP, null)) {
            java.util.zip.ZipFile(local.resolve("a.zip").toFile()).use { zip ->
                assertEquals(setOf("f/", "f/1", "f/2", "f/3"), zip.entries().toList().map { it.name }.toSet())
            }
            assertEquals(listOf("a.zip"), local.toFile().list()!!.toList())
        }
    })
    @Test fun anArchiveOfServerFilesIsNeverFinishedWithoutThem() = createFromServer()
    @Test fun anArchiveOfServerFilesIsCompleteAfterARestart() = createFromServer(restart = true)
    @Test fun anArchiveOfServerFilesIsCompleteIfTooManyJobsWait() = createFromServer(maxHolds = 0)

    private fun createOnServer(protocol: Protocol, restart: Boolean = false, maxHolds: Int = 16, http: Boolean = false) = assertNone(sweep(protocol, restart, maxHolds, http) {
        val source = Files.writeString(local.resolve("file"), "contents")
        Case(CreateJob, CreateJob.spec(listOf(source.loc()), at("/"), "a.zip", ArchiveFormat.ZIP, null)) {
            assertEquals(setOf("/a.zip"), server.files.keys)
        }
    })
    @Test fun anArchiveMadeOnSmbPauses() = createOnServer(Protocol.SMB)
    @Test fun anArchiveMadeOnWebDavPauses() = createOnServer(Protocol.WEBDAV)
    @Test fun anArchiveMadeOnAServerGoesOnAfterARestart() { for (p in SERVERS) createOnServer(p, restart = true) }
    @Test fun anArchiveMadeOnAServerStartsOverIfTooManyJobsWait() { for (p in SERVERS) createOnServer(p, maxHolds = 0) }

    private val contents = mapOf("f/two" to "f/two", "one" to "one", "three" to "three")

    private fun extract(protocol: Protocol, restart: Boolean = false, maxHolds: Int = 16, http: Boolean = false) = assertNone(sweep(protocol, restart, maxHolds, http) {
        val zip = local.resolve("a.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use { out ->
            for (name in listOf("one", "f/two", "three")) {
                out.putNextEntry(java.util.zip.ZipEntry(name)); out.write(name.toByteArray()); out.closeEntry()
            }
        }
        Case(ExtractJob, ExtractJob.spec(zip.loc(), null, at("/"), "out", null)) { job ->
            assertEquals(contents.mapKeys { "/out/${it.key}" }, server.texts())
            assertTrue(job.results.toString(), job.results.single().message!!.startsWith("4 extracted (")||job.results.single().message!!.startsWith("3 extracted ("))
        }
    })
    @Test fun anExtractionToSmbPauses() = extract(Protocol.SMB)
    @Test fun anExtractionToWebDavPauses() = extract(Protocol.WEBDAV)
    @Test fun anExtractionGoesOnAfterARestart() { for (p in SERVERS) extract(p, restart = true) }
    @Test fun anExtractionStartsOverIfTooManyJobsWait() { for (p in SERVERS) extract(p, maxHolds = 0) }

    private fun transfer(sources: List<Location>, dest: Location, move: Boolean) =
        JSONObject().put("sources", json(sources)).put("dest", dest.toJson()).put("move", move)

    /** After a restart a stage that was made on the server stays there. The item keeps its source and names that stage. */
    private fun unresolved(job: JobSnapshot, server: Server): Boolean {
        val stage = server.files.keys.singleOrNull { "/.f" in it }?.removePrefix("/") ?: return false
        val failed = job.results.singleOrNull { it.outcome == ItemOutcome.FAILED }?.message.orEmpty()
        return job.status == JobStatus.COMPLETED_WITH_ISSUES && "Source kept" in failed && stage in failed &&
            (server.texts() - "/$stage").all { (path, text) -> path == "/$text" }
    }

    private fun copyToServer(protocol: Protocol, restart: Boolean = false, maxHolds: Int = 16, http: Boolean = false) = assertNone(sweep(protocol, restart, maxHolds, http,
        allowed = { job, server -> (restart || maxHolds == 0) && unresolved(job, server) }) {
        val sources = listOf("one", "two").map { Files.writeString(local.resolve(it), it).loc() }
        Case(TransferJob, transfer(sources, at("/"), false)) {
            assertEquals(mapOf("/one" to "one", "/two" to "two"), server.texts())
        }
    })
    @Test fun aCopyToSmbPauses() = copyToServer(Protocol.SMB)
    @Test fun aCopyToWebDavPauses() = copyToServer(Protocol.WEBDAV)
    @Test fun aCopyGoesOnAfterARestart() { for (p in SERVERS) copyToServer(p, restart = true) }
    @Test fun aCopyStartsOverIfTooManyJobsWait() { for (p in SERVERS) copyToServer(p, maxHolds = 0) }

    @Test fun aReplaceOnSmbPauses() = assertNone(sweep(Protocol.SMB) {
        server.put("/one", "old")
        val source = Files.writeString(local.resolve("one"), "new one").loc()
        Case(TransferJob, transfer(listOf(source), at("/"), false)) { assertEquals(mapOf("/one" to "new one"), server.texts()) }
    })

    private fun moveFromServer(maxHolds: Int = 16) = assertNone(sweep(Protocol.SMB, maxHolds = maxHolds) {
        server.folders += listOf("/f", "/f/sub")
        server.put("/f/one", "one")
        server.put("/f/sub/two", "two")
        val dest = Files.createDirectory(local.resolve("dest"))
        Case(TransferJob, transfer(listOf(at("/f")), dest.loc(), true)) {
            assertEquals("one", Files.readString(dest.resolve("f/one")))
            assertEquals("two", Files.readString(dest.resolve("f/sub/two")))
            assertEquals(setOf("/"), server.folders)
            assertEquals(emptyMap<String, String>(), server.texts())
        }
    })

    @Test fun aMoveFromTheServerRemovesItsFoldersInTheEnd() = moveFromServer()
    @Test fun aMoveFromTheServerStartsOverIfTooManyJobsWait() = moveFromServer(maxHolds = 0)

    private fun delete(restart: Boolean = false, maxHolds: Int = 16) = assertNone(sweep(Protocol.SMB, restart, maxHolds) {
        server.folders += "/f"
        for (i in 1..2) server.put("/f/$i", "text $i")
        Case(DeleteJob, runBlocking { Operations.prepareDelete(listOf(FileSystems.of(at("/f")).stat(at("/f")))) }) {
            assertEquals(setOf("/"), server.folders)
            assertEquals(emptyMap<String, String>(), server.texts())
        }
    })
    @Test fun aDeletePauses() = delete()
    @Test fun aDeleteGoesOnAfterARestart() = delete(restart = true)
    @Test fun aDeleteStartsOverIfTooManyJobsWait() = delete(maxHolds = 0)

    /** Blocks a WebDAV server in the middle of a session, allows access at the pause and resumes. */
    private fun inSession(block: (Server) -> Unit, protocol: Protocol = Protocol.WEBDAV, prepare: Setup.() -> Pair<JobKind, JSONObject>): Pair<Server, JobSnapshot> = runBlocking {
        val server = Server(protocol)
        val setup = Setup(server, Files.createDirectory(root.resolve("run-${runs.incrementAndGet()}")))
        val (kind, spec) = setup.prepare()
        setup.queue.maxHolds = 0
        block(server)
        try { withTimeout(20_000) {
            val id = setup.queue.submit(kind.kind, "Job", spec)
            val paused = setup.until(id) { it.status == JobStatus.PAUSED || it.status.finished }
            assertEquals("${paused.error} ${paused.results}", JobStatus.PAUSED, paused.status)
            assertTrue("${paused.current}", "not allowed to connect to devices on your local network" in paused.current.orEmpty())
            assertEquals(emptyList<Any>(), paused.results)
            server.allow()
            setup.queue.resume(id)
            server to setup.until(id) { it.status.finished || (it.status == JobStatus.PAUSED && it.current != paused.current) }
        } } finally { setup.end() }
    }

    private fun Setup.newFile() = Files.writeString(local.resolve("one"), "one").loc()
    private fun Setup.newZip(): Path = local.resolve("a.zip").also { zip ->
        java.util.zip.ZipOutputStream(Files.newOutputStream(zip)).use {
            it.putNextEntry(java.util.zip.ZipEntry("one")); it.write("one".toByteArray()); it.closeEntry()
        }
    }

    /** Neither an upload that was never sent nor one whose last look was blocked is a failure. */
    @Test fun aJobGoesOnAfterABlockInTheMiddleOfASession() {
        for (block in listOf<(Server) -> Unit>({ it.blockedUpload = true }, { it.blockedAfterMoves = 1 })) {
            val (copied, copy) = inSession(block) { TransferJob to transfer(listOf(newFile()), at("/"), false) }
            assertEquals("${copy.results}", JobStatus.COMPLETED, copy.status)
            assertEquals(mapOf("/one" to "one"), copied.texts())
            val (packed, create) = inSession(block) { CreateJob to CreateJob.spec(listOf(newFile()), at("/"), "a.zip", ArchiveFormat.ZIP, null) }
            assertEquals("${create.error} ${create.results}", JobStatus.COMPLETED, create.status)
            assertEquals(setOf("/a.zip"), packed.files.keys)
            val (unpacked, extract) = inSession(block) { ExtractJob to ExtractJob.spec(newZip().loc(), null, at("/"), "out", null) }
            assertEquals("${extract.error} ${extract.results}", JobStatus.COMPLETED, extract.status)
            assertEquals(mapOf("/out/one" to "one"), unpacked.texts())
        }
    }

    @Test fun anArchiveWhoseCleanupIsBlockedPauses() {
        val (packed, create) = inSession({ it.lostUpload = true }) { CreateJob to CreateJob.spec(listOf(newFile()), at("/"), "a.zip", ArchiveFormat.ZIP, null) }
        assertEquals("${create.error} ${create.results}", JobStatus.COMPLETED, create.status)
        assertEquals(setOf("/a.zip"), packed.files.keys)
        val (unpacked, extract) = inSession({ it.lostUpload = true }) { ExtractJob to ExtractJob.spec(newZip().loc(), null, at("/"), "out", null) }
        assertEquals("${extract.error} ${extract.results}", JobStatus.COMPLETED, extract.status)
        assertEquals(mapOf("/out/one" to "one"), unpacked.texts())
    }

    @Test fun aFileWhoseTimeWasSetBeforeTheBlockIsFinished() {
        for (move in listOf(false, true)) {
            lateinit var source: Path
            val (server, job) = inSession({ it.blockedAfterTime = true; it.chmod = true }, Protocol.SMB) {
                val file = newFile()
                source = Path.of(file.path)
                TransferJob to transfer(listOf(file), at("/"), move)
            }
            assertEquals("$move: ${job.error} ${job.results}", JobStatus.COMPLETED, job.status)
            assertEquals(mapOf("/one" to "one"), server.texts())
            assertEquals(listOf("/one"), server.modes)
            assertEquals(!move, Files.exists(source))
        }
    }

    @Test fun aReplaceBlockedInTheMiddleOfASessionKeepsOneOfTheFiles() {
        for (moves in 1..2) {
            val (server, job) = inSession({ it.blockedAfterMoves = moves }) {
                server.put("/one", "old")
                TransferJob to transfer(listOf(newFile()), at("/"), false)
            }
            assertTrue("$moves: ${server.texts()} ${job.results}", server.texts()["/one"] in setOf("old", "one"))
            for (left in server.files.keys.filter { "/.f" in it })
                assertTrue("$moves: $left ${job.results}", job.results.any { left.removePrefix("/") in it.message.orEmpty() })
        }
    }

    /** A waiting job keeps its memory. Others that need some must not keep it from its turn. */
    @Test fun aResumedExtractionGetsItsTurnWhileOthersWaitForMemory() = runBlocking {
        val server = Server(Protocol.SMB)
        val setup = Setup(server, Files.createDirectory(root.resolve("run")))
        val before = ExtractJob.records
        ExtractJob.records = ExtractJob.Records(9_000)
        try {
            withTimeout(20_000) {
                val zip = setup.newZip().loc()
                suspend fun extract(to: Location, folder: String) = setup.queue.submit(ExtractJob.kind, "Extract", ExtractJob.spec(zip, null, to, folder, null))
                val from = AtomicInteger()
                fun taken() = with(ExtractJob.records) { if (take(limit)) false.also { giveBack(limit) } else true }
                // The first connection after the memory is taken makes the folder.
                server.onConnect = { if (taken() && from.getAndIncrement() == 0) server.blockedFrom = 0 }
                val first = extract(setup.at("/"), "out")
                setup.until(first) { it.status == JobStatus.PAUSED }
                val local = Files.createDirectory(setup.local.resolve("dest")).loc()
                val others = listOf("a", "b").map { extract(local, it) }
                for (id in others) setup.until(id) { it.current == "Waiting for another extraction to finish" }
                server.allow()
                setup.queue.resume(first)
                for (id in others + first) assertEquals(JobStatus.COMPLETED, setup.until(id) { it.status.finished }.status)
            }
        } finally {
            setup.end()
            ExtractJob.records = before
        }
        assertEquals(mapOf("/out/one" to "one"), server.texts())
    }

    @Test fun aCopyToARealWebDavSessionGoesOn() { for (n in listOf(16, 0)) copyToServer(Protocol.WEBDAV, maxHolds = n, http = true) }
    @Test fun anArchiveMadeInARealWebDavSessionGoesOn() { for (n in listOf(16, 0)) createOnServer(Protocol.WEBDAV, maxHolds = n, http = true) }
    @Test fun anExtractionToARealWebDavSessionGoesOn() { for (n in listOf(16, 0)) extract(Protocol.WEBDAV, maxHolds = n, http = true) }

    /** A folder that was hidden for its deletion gets its name back, and the result says so. */
    @Test fun aFolderIsDeletedOrRestoredInARealWebDavSession() {
        for (n in listOf(16, 0)) assertNone(sweep(Protocol.WEBDAV, maxHolds = n, http = true, allowed = { job, server ->
            job.results.singleOrNull { it.outcome == ItemOutcome.FAILED }?.message.orEmpty().startsWith("Deletion interrupted. Restored /f from ") &&
                server.folders == setOf("/", "/f")
        }) {
            server.folders += "/f"
            server.put("/f/1", "text")
            Case(DeleteJob, runBlocking { Operations.prepareDelete(listOf(FileSystems.of(at("/f")).stat(at("/f")))) }) {
                assertEquals(setOf("/"), server.folders)
                assertEquals(emptyMap<String, String>(), server.texts())
            }
        })
    }

    /** Once the new file is in place, a block of the last cleanup ends the item, and it names the old file. */
    @Test fun aReplaceInARealWebDavSessionKeepsOneOfTheFiles() {
        for (n in listOf(16, 0)) assertNone(sweep(Protocol.WEBDAV, maxHolds = n, http = true, mayEnd = true, allowed = { job, server ->
            val failed = job.results.single().message.orEmpty()
            val left = server.texts()
            job.status.finished && setOf("old", "new one").any { it in left.values } &&
                left.keys.all { it == "/one" || it.removePrefix("/") in failed }
        }) {
            server.put("/one", "old")
            val source = Files.writeString(local.resolve("one"), "new one").loc()
            Case(TransferJob, transfer(listOf(source), at("/"), false)) { assertEquals(mapOf("/one" to "new one"), server.texts()) }
        })
    }

    /** One tap leads to one question, also if an open session needs another connection. */
    @Test fun aRefusalInAnOpenSessionIsNotFollowedByAnotherQuestion() = runBlocking {
        val server = Server(Protocol.WEBDAV)
        val web = Http(server).also { closers += it::close }
        val setup = Setup(server, Files.createDirectory(root.resolve("run"))) { conn ->
            LocalNetwork.connecting(conn) { web.open(conn).also { it.stat("/") } }
        }
        val folder = setup.at("/")
        LocalNetwork.hosts.set(1)
        val questions = AtomicInteger()
        val answers = launch(Dispatchers.Default) {
            LocalNetwork.question.collect { if (it != null) { questions.incrementAndGet(); it.answer.complete(false) } }
        }
        try {
            withTimeout(20_000) {
                withContext(Dispatchers.IO) { FileSystems.of(folder).list(folder) }
                server.blockedFrom = 0
                val e = withContext(Dispatchers.IO + LocalNetwork.tapped()) {
                    runCatching { FileSystems.of(folder).list(folder) }.exceptionOrNull() as FsException
                }
                assertTrue("${e.cause}", e.cause is LocalNetworkPause)
                assertEquals(1, questions.get())
            }
        } finally {
            answers.cancel()
            LocalNetwork.hosts.set(0)
        }
    }

    /** The one that copies the archive waits for the permission. The others must not keep it from its turn. */
    @Test fun extractionsOfTheSameArchiveTakeTurns() = runBlocking {
        val server = Server(Protocol.SMB)
        val setup = Setup(server, Files.createDirectory(root.resolve("run")))
        server.files["/a.zip"] = Node(Files.readAllBytes(setup.newZip()), 1_600_000_000_000, 1_000)
        val zip = setup.at("/a.zip")
        val local = Files.createDirectory(setup.local.resolve("dest"))
        try {
            withTimeout(20_000) {
                val specs = listOf("a", "b", "c").map { folder ->
                    val request = ArchiveErrors.stagingNeeded(runCatching { ArchiveStaging.resolve(zip) }.exceptionOrNull()!!)!!
                    ExtractJob.spec(zip, null, local.loc(), folder, null, copyRequests = listOf(request))
                }
                server.blockedInput = true
                val first = setup.queue.submit(ExtractJob.kind, "Extract", specs[0])
                setup.until(first) { it.status == JobStatus.PAUSED }
                val others = specs.drop(1).map { setup.queue.submit(ExtractJob.kind, "Extract", it) }
                for (id in others) setup.until(id) { "Copying" in it.current.orEmpty() }
                server.allow()
                setup.queue.resume(first)
                for (id in others + first) setup.until(id) { it.status.finished }.let { assertEquals("${it.error}", JobStatus.COMPLETED, it.status) }
            }
        } finally { setup.end() }
        for (folder in listOf("a", "b", "c")) assertEquals("one", Files.readString(local.resolve(folder).resolve("one")))
    }

    private fun again(name: String) = "Approve the copy of $name again: cancel this job and start a new extraction."

    /**
     * An extraction from the server, with an approval for each copy it needs. None is made yet. If the
     * archive [changed] after the user approved its copy, there is an approval for each version.
     */
    private suspend fun Setup.fromServer(nested: Boolean, changed: Boolean = false, toServer: Boolean = false): JSONObject {
        val inner = Files.readAllBytes(newZip())
        val bytes = if (!nested) inner else ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { it.putNextEntry(java.util.zip.ZipEntry("inner.zip")); it.write(inner); it.closeEntry() }
        }.toByteArray()
        val outer = at("/a.zip")
        val requests = mutableListOf<ArchiveStaging.Request>()
        if (changed) {
            server.files["/a.zip"] = Node(bytes, 1_500_000_000_000, 999)
            requests += ArchiveStaging.needed(outer)!!
        }
        server.files["/a.zip"] = Node(bytes, 1_600_000_000_000, 1_000)
        requests += ArchiveStaging.needed(outer)!!
        val archive = if (nested) Location.Archive(Location.Archive(outer, "inner.zip"), "") else outer
        if (archive is Location.Archive) {
            ArchivePasswords.withTab("tab") {
                ArchiveStaging.stage(ArchiveStaging.needed(outer)!!)
                requests += ArchiveStaging.needed(archive)!!
            }
            assertEquals(archive.container, requests.last().container)
            // The jobs of these tests are not in the app's own queue.
            ArchiveStaging.clear()
            assertEquals(outer, ArchiveStaging.needed(archive)!!.container)
        }
        Files.createDirectory(local.resolve("dest"))
        return ExtractJob.spec(archive, null, if (toServer) at("/") else local.resolve("dest").loc(), "out", null, copyRequests = requests)
    }

    /**
     * Blocks an extraction at each of its connections. The text must say at once whether Resume can
     * go on: not if the approval of a copy is used and the copy is not there. Returns how many jobs
     * could go on, and how many could not. On SMB a copy belongs to its job, on WebDAV others may use it.
     */
    private fun copyInterrupted(protocol: Protocol, nested: Boolean, restart: Boolean, maxHolds: Int = 16, changed: Boolean = false,
        toServer: Boolean = false): Pair<Int, Int> = runBlocking {
        var wentOn = 0
        var ended = 0
        val dead = setOf(again("a.zip"), again("inner.zip"))
        for (blockAt in 0..200) {
            val server = Server(protocol)
            val folder = Files.createDirectory(root.resolve("run-${runs.incrementAndGet()}"))
            val setup = if (server.dav) Setup(server, folder, Http(server).also { closers += it::close }::open) else Setup(server, folder)
            try {
                withTimeout(20_000) {
                    val spec = setup.fromServer(nested, changed, toServer)
                    setup.queue.maxHolds = maxHolds
                    server.connections.set(0)
                    server.blockedFrom = blockAt
                    val id = setup.queue.submit(ExtractJob.kind, "Extract", spec)
                    var job = setup.until(id) { it.status == JobStatus.PAUSED || it.status.finished }
                    if (job.status == JobStatus.COMPLETED) return@withTimeout
                    assertEquals("$blockAt: ${job.error}", JobStatus.PAUSED, job.status)
                    if (restart) {
                        setup.restart()
                        job = setup.queue.jobs.value.single()
                    }
                    val text = job.current.orEmpty()
                    // The first Resume comes without the permission.
                    val before = server.connections.get()
                    setup.queue.resume(id)
                    if (text in dead) {
                        delay(200) // it pauses again too fast to be seen running
                        assertEquals("$blockAt", text, setup.until(id) { it.status == JobStatus.PAUSED || it.status.finished }.current)
                        assertEquals("$blockAt: the server was asked", before, server.connections.get())
                    } else {
                        assertTrue("$protocol $blockAt: $text", "Choose Resume to allow it and go on." in text)
                        while (server.connections.get() == before) delay(5)
                        assertEquals("$protocol $blockAt", JobStatus.PAUSED, setup.until(id) { it.status == JobStatus.PAUSED || it.status.finished }.status)
                    }
                    server.allow()
                    setup.queue.resume(id)
                    if (text in dead) {
                        delay(200) // it pauses again too fast to be seen running
                        assertEquals("$blockAt", text, setup.until(id) { it.status == JobStatus.PAUSED || it.status.finished }.current)
                        assertEquals("$blockAt: copied again", before, server.connections.get())
                        ended++
                    } else {
                        job = setup.until(id) { it.status.finished || it.current in dead }
                        assertEquals("$protocol $blockAt: $text ${job.current} ${job.error}", JobStatus.COMPLETED, job.status)
                        assertEquals("one", if (toServer) server.texts()["/out/one"] else Files.readString(setup.local.resolve("dest/out/one")))
                        wentOn++
                    }
                }
            } finally { setup.end() }
            if (server.blockedFrom == blockAt) return@runBlocking wentOn to ended // it had no more connections
        }
        error("The extraction never ended")
    }

    @Test fun aJobInterruptedInACopySaysAtOnceThatItCannotGoOn() {
        for (nested in listOf(false, true)) for (protocol in SERVERS) {
            val (wentOn, ended) = copyInterrupted(protocol, nested, restart = true)
            assertTrue("$protocol, nested $nested: $wentOn went on, $ended did not", wentOn > 1 && ended > 1)
        }
    }

    @Test fun theSameHoldsForADestinationOnTheServer() {
        for (protocol in SERVERS + Protocol.SFTP) {
            val (wentOn, ended) = copyInterrupted(protocol, nested = false, restart = true, toServer = true)
            assertTrue("$protocol: $wentOn went on, $ended did not", wentOn > 1 && ended > 1)
        }
    }

    @Test fun anApprovalForAnEarlierVersionDoesNotEndAJobWhoseCopyIsComplete() {
        for (protocol in SERVERS) assertEquals("$protocol", copyInterrupted(protocol, nested = true, restart = true),
            copyInterrupted(protocol, nested = true, restart = true, changed = true))
    }

    @Test fun aCopyThatFailsWithoutThePermissionSaysThatItNeedsANewApproval() {
        for (nested in listOf(false, true)) for (protocol in SERVERS) {
            val (wentOn, ended) = copyInterrupted(protocol, nested, restart = false, maxHolds = 0)
            assertTrue("$protocol, nested $nested: $wentOn went on, $ended did not", wentOn > 1 && ended > 1)
        }
    }

    @Test fun aCopyThatWaitsForThePermissionGoesOnWithoutANewApproval() {
        for (nested in listOf(false, true)) for (protocol in SERVERS) assertEquals(0, copyInterrupted(protocol, nested, restart = false).second)
    }

    /**
     * Stops an extraction in the middle of the copy's bytes with [cut], which also lets the copy go
     * on. With the destination on the phone and on the server, where the job looks at it as well.
     */
    private fun cutOff(cut: suspend Setup.(id: String, case: String, goOn: () -> Unit) -> Unit) = runBlocking {
        for (protocol in listOf(Protocol.SFTP, Protocol.SMB)) for (toServer in listOf(true, false)) {
            val server = Server(protocol)
            val setup = Setup(server, Files.createDirectory(root.resolve("run-${runs.incrementAndGet()}")))
            val copying = java.util.concurrent.CountDownLatch(1)
            val goOn = java.util.concurrent.CountDownLatch(1)
            try {
                withTimeout(20_000) {
                    val spec = setup.fromServer(nested = false, toServer = toServer)
                    server.halfWay = { copying.countDown(); goOn.await(); if (server.lost) throw FsException(FsError.DISCONNECTED, "Connection reset") }
                    val id = setup.queue.submit(ExtractJob.kind, "Extract", spec)
                    while (copying.count > 0) delay(5)
                    setup.cut(id, "$protocol, to the server $toServer", goOn::countDown)
                }
            } finally {
                goOn.countDown()
                setup.end()
            }
        }
    }

    private suspend fun Setup.cancelled(id: String, case: String) {
        queue.cancel(id)
        val job = until(id) { it.status.finished }
        assertEquals(case, JobStatus.CANCELLED, job.status)
        assertEquals(case, null, job.current)
        assertEquals(case, "Cancelled. Completed items were kept.", job.error)
    }

    /** The app or the phone ended while bytes arrived, so the job starts by itself afterwards. */
    @Test fun aJobStoppedInTheMiddleOfACopyAsksForNothing() {
        for (allowed in listOf(false, true)) cutOff { id, case, _ ->
            if (!allowed) server.blockedFrom = 0
            val before = server.connections.get()
            restart()
            val job = until(id) { it.status == JobStatus.PAUSED || it.status.finished }
            assertEquals("$case, allowed $allowed", again("a.zip"), job.current)
            assertEquals("$case, allowed $allowed: the server was asked", before, server.connections.get())
            cancelled(id, case)
        }
    }

    @Test fun aJobThatAndroidStopsInTheMiddleOfACopySaysThatItCannotGoOn() = cutOff { id, case, goOn ->
        service!!.unavailable("Open the app and resume.")
        assertEquals(case, again("a.zip"), until(id) { it.status == JobStatus.PAUSED || it.status.finished }.current)
        goOn()
        queue.resume(id)
        delay(200) // it pauses again too fast to be seen running
        assertEquals(case, again("a.zip"), until(id) { it.status == JobStatus.PAUSED || it.status.finished }.current)
        cancelled(id, case)
    }

    @Test fun aJobCancelledInTheMiddleOfACopyIsJustCancelled() = cutOff { id, case, goOn ->
        queue.cancel(id)
        goOn()
        cancelled(id, case)
    }

    /** It ends, so there is no Resume, and it does not copy again by itself. */
    @Test fun aJobThatLosesTheConnectionInTheMiddleOfACopyFails() {
        for (back in listOf(true, false)) cutOff { id, case, goOn ->
            server.lost = true
            server.offline = !back
            val before = server.connections.get()
            goOn()
            val job = until(id) { it.status == JobStatus.PAUSED || it.status.finished }
            assertEquals("$case: ${job.current}", JobStatus.FAILED, job.status)
            assertEquals("$case, back $back", "Connection reset", job.error)
            assertEquals("$case, back $back: copied again", before, server.connections.get())
        }
    }

    @Test fun aWaitingJobCanBeCancelledAndOthersRunMeanwhile() = runBlocking {
        val server = Server(Protocol.SMB)
        server.put("/file", "text")
        val setup = Setup(server, Files.createDirectory(root.resolve("run")))
        val queue = setup.queue
        server.blockedFrom = 0
        withTimeout(20_000) {
            val spec = JSONObject().put("targets", json(listOf(setup.at("/file")))).put("algorithm", "SHA-256")
            val (first, second, third) = List(3) { queue.submit(ChecksumJob.kind, "Job", spec) }
            for (id in listOf(first, second, third)) setup.until(id) { it.status == JobStatus.PAUSED }

            val source = Files.writeString(setup.local.resolve("one"), "one").loc()
            val dest = Files.createDirectory(setup.local.resolve("dest"))
            val copy = queue.submit(TransferJob.kind, "Copy", transfer(listOf(source), dest.loc(), false))
            assertEquals(JobStatus.COMPLETED, setup.until(copy) { it.status.finished }.status)

            val tries = server.connections.get()
            queue.resume(first)
            while (server.connections.get() == tries) delay(10)
            val again = setup.until(first) { it.status == JobStatus.PAUSED }
            assertEquals(emptyList<Any>(), again.results)

            assertEquals(CancelStatus.CANCELLED, queue.cancel(second).first { it == CancelStatus.CANCELLED || it == CancelStatus.NOT_CANCELLED })
            server.blockedFrom = Int.MAX_VALUE
            queue.resume(first)
            assertEquals(1, setup.until(first) { it.status.finished }.results.size)
            assertEquals("Resume is for one job", JobStatus.PAUSED, queue.jobs.value.single { it.id == third }.status)
        }
        assertEquals(setOf("/file"), server.files.keys)
    }
}
