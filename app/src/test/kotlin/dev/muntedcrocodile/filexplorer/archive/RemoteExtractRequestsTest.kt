// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.documentCapabilities
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ConflictDecision
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.FakeSftpServer
import dev.muntedcrocodile.filexplorer.remote.InteractiveCredentials
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.ProtocolSession
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import dev.muntedcrocodile.filexplorer.remote.RemotePaths
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.SftpSession
import dev.muntedcrocodile.filexplorer.remote.WebDavSession
import dev.muntedcrocodile.filexplorer.remote.requireStage
import dev.muntedcrocodile.filexplorer.remote.smbCapabilities
import dev.muntedcrocodile.filexplorer.remote.webDavCapabilities
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** How often extraction asks a server something, and that it still checks every folder before each change. */
class RemoteExtractRequestsTest {
    private val root = TestEnv.init()
    private val pools = mutableListOf<SessionPool>()

    @After fun cleanup() {
        pools.forEach { it.shutdown() }
        // Both backends stay registered for the whole run. Put the usual fixtures back on top.
        FileSystems.register(FakeProviderFileSystem)
        FileSystems.register(JavaIoFileSystem)
        root.toFile().deleteRecursively()
    }

    /**
     * SMB or WebDAV in memory. Each entry of [requests] stands for one request that the real session
     * sends for the same call: SMB opens, asks and closes for one stat, and WebDAV sends one PROPFIND.
     */
    private class MemorySession(private val protocol: Protocol, folders: Set<String>) : ProtocolSession {
        private class Node(var data: ByteArray, var version: Long, var modified: Long = 1_600_000_000_000, var weakLooks: Int = 0)

        private val smb = protocol == Protocol.SMB
        private val folders = folders.toMutableSet()
        private val files = HashMap<String, Node>()
        private var versions = 0L
        val requests = CopyOnWriteArrayList<String>()
        /** The ETag in the answer to a PUT, made from the real one. Apache sends none. */
        var uploadTag: (String) -> String? = { it }
        /** How many looks at a new file still show its ETag as weak, as Apache does for about a second. */
        var weakLooks = 0
        /** Runs before each write of an upload. */
        var onWrite: () -> Unit = {}
        /** Whether the part of an upload that arrived before it broke stays on the server. */
        var keepsBroken = true
        /** The answer to every PUT, instead of storing it. */
        var refusal: FsException? = null

        fun contents() = files.mapValues { it.value.data.decodeToString() }
        fun put(path: String, text: String) { files[path] = Node(text.toByteArray(), ++versions) }

        private fun sent(path: String, vararg kinds: String) { kinds.forEach { requests.add("$it $path") } }
        private fun missing(path: String): Nothing = throw FsException(FsError.NOT_FOUND, path)
        private fun node(path: String) = files[path] ?: missing(path)
        private fun observe(path: String): RemoteStat {
            if (path in folders) return RemoteStat(path, RemotePaths.name(path), EntryType.DIRECTORY)
            val node = node(path)
            val tag = (if (node.weakLooks > 0) "W/" else "") + "\"${node.version}\""
            return RemoteStat(path, RemotePaths.name(path), EntryType.FILE, node.data.size.toLong(), node.modified,
                inode = node.version.takeIf { smb }, etag = tag.takeUnless { smb })
        }
        private fun look(path: String) = if (smb) sent(path, "OPEN", "QUERY", "CLOSE") else sent(path, "PROPFIND")

        override val alive get() = true
        override fun close() {}
        override fun list(path: String): List<RemoteStat> = error("Not listed")
        override fun stat(path: String): RemoteStat {
            look(path)
            return observe(path).also { files[path]?.run { if (weakLooks > 0) weakLooks-- } }
        }
        override fun capabilities(): Capabilities = if (smb) smbCapabilities("3.1.1") else webDavCapabilities()
        override fun openInput(path: String, offset: Long): InputStream {
            look(path)
            val data = node(path).data
            if (smb) sent(path, "OPEN", "QUERY", "READ", "READ", "CLOSE") else sent(path, "GET")
            return data.inputStream()
        }
        private fun store(path: String, finished: () -> Unit = {}) = object : FilterOutputStream(ByteArrayOutputStream()) {
            private var broken = false
            override fun write(b: ByteArray, off: Int, len: Int) {
                broken = true
                onWrite()
                broken = false
                out.write(b, off, len)
            }
            override fun close() {
                if (broken && !keepsBroken) return
                files.getOrPut(path) { Node(ByteArray(0), ++versions, weakLooks = weakLooks) }.data = (out as ByteArrayOutputStream).toByteArray()
                finished()
            }
        }
        override fun openOutput(path: String, append: Boolean): OutputStream = error("Not opened in place")
        override fun openStage(expected: RemoteStat): OutputStream {
            look(expected.path)
            observe(expected.path).requireStage(expected)
            sent(expected.path, "WRITABLE-OPEN", "QUERY")
            return store(expected.path) { sent(expected.path, "WRITE", "FLUSH", "CLOSE") }
        }
        override fun writeWithReceipt(path: String, write: (OutputStream) -> Unit): String? {
            sent(path, "PUT")
            refusal?.let { throw it }
            store(path).use(write)
            return if (smb) null else uploadTag("\"${node(path).version}\"")
        }
        override fun createFile(path: String) {
            sent(path, "WRITABLE-OPEN", "CLOSE")
            files[path] = Node(ByteArray(0), ++versions)
        }
        override fun mkdir(path: String) {
            if (smb) sent(path, "MKDIR", "CLOSE") else sent(path, "MKCOL")
            folders.add(path)
        }
        override fun rename(from: String, to: String) {
            if (smb) sent(from, "OPEN", "RENAME", "CLOSE") else { look(from); sent(from, "MOVE") }
            if (to in files) throw FsException(FsError.EXISTS, to)
            // The real session waits for a strong ETag before a MOVE.
            files[to] = (files.remove(from) ?: missing(from)).also { it.weakLooks = 0 }
        }
        override fun setModified(path: String, millis: Long): Boolean {
            sent(path, "OPEN", "SETSTAT", "CLOSE")
            node(path).modified = millis
            return true
        }
        override fun delete(path: String) {
            sent(path, "REMOVE")
            files.remove(path) ?: missing(path)
        }
    }

    /**
     * A document tree in memory. It asks the provider in the same steps as DocumentFileSystem, which
     * needs Android: a lookup by name lists the folder, and creating lists, creates and looks again.
     */
    private class MemoryDocuments(tree: String) : FileSystem by JavaIoFileSystem {
        class Doc(var name: String, var parent: String?, val folder: Boolean, var data: ByteArray = ByteArray(0), var version: Long = 1)

        val dir = Location.Document(tree, "root")
        val docs = linkedMapOf("root" to Doc("root", null, true))
        val requests = CopyOnWriteArrayList<String>()
        var onRequest: (String) -> Unit = {}
        private var ids = 0

        private fun id(location: Location) = (location as Location.Document).documentId
        private fun sent(kind: String, id: String) { "$kind $id".let { requests.add(it); onRequest(it) } }
        private fun doc(id: String) = docs[id] ?: throw FsException(FsError.NOT_FOUND, id)
        private fun entry(id: String) = doc(id).let {
            Entry(dir.copy(documentId = id), it.name, if (it.folder) EntryType.DIRECTORY else EntryType.FILE,
                size = it.data.size.toLong().takeUnless { _ -> it.folder }, modified = it.version, synthetic = setOf("writable", "deletable"))
        }
        fun add(name: String, parent: String, folder: Boolean) = "doc${++ids}".also { docs[it] = Doc(name, parent, folder) }

        override fun handles(location: Location) = location is Location.Document && location.treeUri == dir.treeUri
        override fun localPath(location: Location): String? = null
        override fun stat(location: Location): Entry { sent("QUERY", id(location)); return entry(id(location)) }
        override fun list(dir: Location): Listing {
            sent("CHILDREN", id(dir))
            return Listing(docs.filterValues { it.parent == id(dir) }.keys.map(::entry))
        }
        override fun child(dir: Location, name: String): Location =
            list(dir).entries.singleOrNull { it.name == name }?.location ?: throw FsException(FsError.NOT_FOUND, name)
        override fun parent(location: Location): Location? = doc(id(location)).parent?.let { dir.copy(documentId = it) }
        override fun capabilities(location: Location) = documentCapabilities(stat(location))
        private fun create(dir: Location, name: String, folder: Boolean): Location {
            if (list(dir).entries.any { it.name == name }) throw FsException(FsError.EXISTS, name)
            sent("CREATE", id(dir))
            return stat(this.dir.copy(documentId = add(name, id(dir), folder))).location
        }
        override fun createFile(dir: Location, name: String) = create(dir, name, false)
        override fun createDirectory(dir: Location, name: String) = create(dir, name, true)
        override fun openInput(location: Location, offset: Long): InputStream {
            sent("READ-OPEN", id(location))
            return doc(id(location)).data.inputStream()
        }
        override fun openOutput(location: Location): OutputStream {
            sent("WRITABLE-OPEN", id(location))
            val doc = doc(id(location))
            return object : FilterOutputStream(ByteArrayOutputStream()) {
                override fun close() { doc.data = (out as ByteArrayOutputStream).toByteArray(); doc.version++ }
            }
        }
        override fun delete(location: Location) {
            stat(location)
            sent("REMOVE", id(location))
            docs.remove(id(location))
        }
    }

    private class Server(val dest: Location, val requests: List<String>, val sftp: FakeSftpServer?, val memory: MemorySession)

    private fun parents(path: String): List<String> =
        generateSequence(path) { if (it == "/") null else RemotePaths.parent(it) }.toList().asReversed()

    private fun server(protocol: Protocol, dest: String): Server {
        val conn = Connection("requests-${pools.size}-${root.fileName}", protocol, "label", "server.invalid",
            username = "me", share = if (protocol == Protocol.SMB) "share" else "")
        val store = ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null)
        Remote.init(store)
        store.save(conn)
        val sftp = FakeSftpServer(folders = parents(dest).toSet()).takeIf { protocol == Protocol.SFTP }
        val memory = MemorySession(protocol, parents(dest).toSet())
        var connections = 0
        val pool = SessionPool(store::get, InteractiveCredentials(store), scheduleReaper = false, opener = {
            assertEquals("Extraction needs one connection", 1, ++connections)
            if (sftp != null) SftpSession(it, sftp.client()) else memory
        })
        pools.add(pool)
        FileSystems.register(RemoteFileSystem(pool))
        val saved = store.get(conn.id)!!
        return Server(Location.Remote(saved.id, dest, saved.address, saved.fingerprint), sftp?.traffic ?: memory.requests, sftp, memory)
    }

    private fun archive(count: Int) = root.resolve("files.tar").also { path ->
        TarFixtures.write(path) { tar -> repeat(count) { tar.file("one/two/file$it", "contents $it".toByteArray()) } }
    }

    private fun extract(server: Server, count: Int, job: JobContext = FakeJobContext()) = runBlocking {
        ExtractJob.run(ExtractJob.spec(archive(count).loc(), null, server.dest, null, null), job)
    }

    private fun upload(server: Server, count: Int) = runBlocking {
        FileSystems.register(TransferTestFs(root))
        val sources = JSONArray()
        repeat(count) { sources.put(Files.writeString(root.resolve("up$it"), "contents $it").loc().toJson()) }
        val job = FakeJobContext()
        TransferJob.run(JSONObject().put("sources", sources).put("dest", server.dest.toJson()).put("move", false), job)
        assertTrue(job.results.toString(), job.results.all { it.outcome == ItemOutcome.DONE })
    }

    /** Requests for one more file, without those that carry its contents. The fixed cost of a job drops out. */
    private fun perFile(protocol: Protocol, dest: String, run: (Server, Int) -> Unit): Int {
        val counts = listOf(2, 7).map { files ->
            val server = server(protocol, dest)
            run(server, files)
            server.requests.count { it.substringBefore(' ') !in setOf("READ", "WRITE") }
        }
        assertEquals("Every file costs the same", 0, (counts[1] - counts[0]) % 5)
        return (counts[1] - counts[0]) / 5
    }

    /** The host has no android.net.Uri, so the job's last step cannot name a document folder. All files are out by then. */
    private fun extractDocuments(docs: MemoryDocuments, count: Int, newDirectory: String?) {
        val job = FakeJobContext()
        val end = runCatching {
            runBlocking { ExtractJob.run(ExtractJob.spec(archive(count).loc(), null, docs.dir, newDirectory, null), job) }
        }.exceptionOrNull()
        if (end?.stackTrace.orEmpty().none { it.methodName == "getDisplay" }) throw AssertionError("Stopped early", end)
        assertEquals(count, job.state.getInt("extracted"))
    }

    private fun documents() = MemoryDocuments("content://test/${registered++}/${root.fileName}").also(FileSystems::register)
    private var registered = 0

    private fun limit(what: String, most: Int, actual: Int) {
        assertTrue("$what: $actual requests per file, more than $most", actual <= most)
    }

    @Test fun sftpExtractAsksForEachFolderOnlyBeforeAChange() {
        limit("SFTP /a", 59, perFile(Protocol.SFTP, "/a") { s, n -> extract(s, n) })
        limit("SFTP /a/b/c/d", 80, perFile(Protocol.SFTP, "/a/b/c/d") { s, n -> extract(s, n) })
    }

    @Test fun aWindowsNameRefusalIdentifiesTheAffectedItem() {
        val server = server(Protocol.SMB, "/a")
        val bad = "report:1.txt"
        FileSystems.register(TransferTestFs(root))
        val sources = listOf("ok", bad).map { Files.createFile(root.resolve(it)).loc() }
        val refusal = runCatching {
            runBlocking { Operations.checkDestination(sources.map { FileSystems.of(it).stat(it) }, server.dest) }
        }.exceptionOrNull() as FsException
        assertEquals(FsError.INVALID, refusal.error)
        assertTrue(refusal.userMessage, bad in refusal.userMessage)
        val tar = root.resolve("bad.tar")
        TarFixtures.write(tar) { it.file(bad, byteArrayOf(1)) }
        val error = runCatching { runBlocking { ExtractJob.run(spec(tar, server), FakeJobContext()) } }.exceptionOrNull() as FsException
        assertEquals(FsError.INVALID, error.error)
        assertTrue(error.userMessage, bad in error.userMessage)
    }

    @Test fun smbExtractAsksForEachFolderOnlyBeforeAChange() {
        limit("SMB /a", 111, perFile(Protocol.SMB, "/a") { s, n -> extract(s, n) })
        limit("SMB /a/b/c/d", 156, perFile(Protocol.SMB, "/a/b/c/d") { s, n -> extract(s, n) })
    }

    @Test fun webDavExtractAsksForEachFolderOnlyBeforeAChange() {
        limit("WebDAV /a", 26, perFile(Protocol.WEBDAV, "/a") { s, n -> extract(s, n) })
        limit("WebDAV /a/b/c/d", 35, perFile(Protocol.WEBDAV, "/a/b/c/d") { s, n -> extract(s, n) })
    }

    @Test fun documentExtractAsksForEachFolderOnlyBeforeAChange() {
        for ((newDirectory, most) in listOf(null to 69, "new" to 79)) {
            val counts = listOf(2, 7).map { files -> documents().also { extractDocuments(it, files, newDirectory) }.requests.size }
            assertEquals("Every file costs the same", 0, (counts[1] - counts[0]) % 5)
            limit("Document folder, new directory $newDirectory", most, (counts[1] - counts[0]) / 5)
        }
    }

    /** Copying to a server never depended on the depth. It must stay that way. */
    @Test fun ordinaryUploadCostsTheSameAtEveryDepth() {
        for ((protocol, most) in mapOf(Protocol.SFTP to 44, Protocol.SMB to 84, Protocol.WEBDAV to 26)) {
            for (dest in listOf("/a", "/a/b/c/d")) limit("Upload $protocol $dest", most, perFile(protocol, dest, ::upload))
        }
    }

    private val changes = setOf("WRITABLE-OPEN", "SETSTAT", "RENAME", "REMOVE", "MKDIR", "PUT", "MOVE", "MKCOL")
    /** The files with which FileXplorer tries out what an SFTP server refuses, once per folder. */
    private fun probes(request: String) = "/.fx-probe-" in request
    private fun changes(requests: List<String>) = requests.filter { it.substringBefore(' ') in changes && !probes(it) }

    /** ADR-0013: every folder from the root down is looked at between the previous change and the next one. */
    private fun assertWalkBeforeEachChange(requests: List<String>, look: String) {
        var start = 0
        var probing = false
        requests.forEachIndexed { i, request ->
            if (request.substringBefore(' ') !in changes) return@forEachIndexed
            val since = requests.subList(start, i)
            // One check of a folder counts as one change. Its files are the app's own.
            val another = probing && probes(request)
            probing = probes(request)
            if (!another) for (folder in parents(RemotePaths.parent(request.substringAfter(' '))!!)) {
                assertTrue("$request without a look at $folder", "$look $folder" in since)
            }
            start = i + 1
        }
    }

    @Test fun everyFolderIsCheckedBeforeEachChangeOnAServer() {
        for ((protocol, look) in mapOf(Protocol.SFTP to "LSTAT", Protocol.SMB to "QUERY", Protocol.WEBDAV to "PROPFIND")) {
            val server = server(protocol, "/a/b")
            extract(server, 3)
            assertTrue(changes(server.requests).size >= 3)
            assertWalkBeforeEachChange(server.requests, look)
        }
    }

    private fun occupied(): Server = server(Protocol.SFTP, "/a/b/one/two").let { inner ->
        inner.sftp!!.files["/a/b/one/two/file0"] = FakeSftpServer.Node("original".toByteArray())
        Server((inner.dest as Location.Remote).copy(path = "/a/b"), inner.requests, inner.sftp, inner.memory)
    }

    private fun webDav(weakLooks: Int, uploadTag: (String) -> String?) = server(Protocol.WEBDAV, "/a").also {
        it.memory.weakLooks = weakLooks
        it.memory.uploadTag = uploadTag
    }

    /** Apache answers a PUT without an ETag, and the ETag that it lists can turn strong between any two looks. */
    @Test fun webDavServerThatSendsNoTagAfterAnUploadGetsEveryFile() {
        for (weakLooks in 0..8) for (replace in listOf(false, true)) {
            val what = "$weakLooks weak looks, replace $replace"
            val extracted = webDav(weakLooks) { null }
            if (replace) {
                extracted.memory.mkdir("/a/one")
                extracted.memory.mkdir("/a/one/two")
                extracted.memory.put("/a/one/two/file0", "older")
            }
            extract(extracted, 2)
            assertEquals(what, mapOf("/a/one/two/file0" to "contents 0", "/a/one/two/file1" to "contents 1"), extracted.memory.contents())

            val created = webDav(weakLooks) { null }
            if (replace) created.memory.put("/a/new.tar", "older")
            val job = FakeJobContext()
            runBlocking { CreateJob.run(CreateJob.spec(listOf(archive(1).loc()), created.dest, "new.tar", ArchiveFormat.TAR, null), job) }
            assertEquals(what, listOf(ItemOutcome.DONE), job.results.map { it.outcome })
            assertEquals(what, setOf("/a/new.tar"), created.memory.contents().keys)
            assertTrue(what, "contents 0" in created.memory.contents().getValue("/a/new.tar"))
        }
    }

    @Test fun webDavUploadThatListsAnotherTagIsRefused() {
        val server = webDav(0) { "\"other\"" }
        val error = assertThrows(FsException::class.java) { extract(server, 1) }
        assertTrue(error.userMessage, error.userMessage.startsWith("Cannot verify staged upload"))
        assertEquals(emptyMap<String, String>(), server.memory.contents())
    }

    @Test fun replacingOnAServerChecksEveryFolderBeforeEachMoveAndTheDeletion() {
        val server = occupied()
        extract(server, 1)
        assertEquals("contents 0", server.sftp!!.files.getValue("/a/b/one/two/file0").data.decodeToString())
        assertEquals(listOf("RENAME", "RENAME", "REMOVE"), changes(server.requests).takeLast(3).map { it.substringBefore(' ') })
        assertWalkBeforeEachChange(server.requests, "LSTAT")
    }

    @Test fun folderSwappedDuringTheConflictQuestionChangesNothing() {
        val server = occupied()
        val sftp = server.sftp!!
        val job = FakeJobContext { _, _ -> sftp.swapped.add("/a/b/one"); ConflictDecision(ConflictChoice.REPLACE) }
        assertEquals(FsError.EXISTS, assertThrows(FsException::class.java) { extract(server, 1, job) }.error)
        assertEquals(listOf("file0"), job.conflicts)
        assertEquals(emptyList<String>(), changes(server.requests))
        assertEquals("original", sftp.files.getValue("/a/b/one/two/file0").data.decodeToString())
    }

    @Test fun folderSwappedAfterAnyChangeStopsTheNextOne() {
        val steps = server(Protocol.SFTP, "/a/b").let { extract(it, 2); changes(it.requests) }
        assertEquals(listOf("MKDIR", "MKDIR") + List(2) { listOf("WRITABLE-OPEN", "WRITABLE-OPEN", "SETSTAT", "SETSTAT", "RENAME") }.flatten(),
            steps.map { it.substringBefore(' ') })
        for (last in 1 until steps.size) {
            val server = server(Protocol.SFTP, "/a/b")
            server.sftp!!.onRequest = { if (changes(server.requests).size == last) server.sftp.swapped.add("/a/b") }
            assertThrows("after $last changes", FsException::class.java) { extract(server, 2) }
            assertEquals("after $last changes", last, changes(server.requests).size)
        }
    }

    /** Documents are changed by ID, so another folder of the same name is noticed by its ID. */
    @Test fun documentFolderSwappedAfterAnyChangeStopsTheNextOne() {
        val kinds = setOf("CREATE", "WRITABLE-OPEN", "REMOVE")
        fun changed(docs: MemoryDocuments) = docs.requests.map { it.substringBefore(' ') }.filter { it in kinds }
        val steps = documents().let { extractDocuments(it, 1, null); changed(it) }
        assertEquals(listOf("CREATE", "CREATE", "CREATE", "WRITABLE-OPEN", "CREATE", "WRITABLE-OPEN", "REMOVE"), steps)
        for (last in 3 until steps.size) {
            val docs = documents()
            docs.onRequest = {
                if (changed(docs).size == last && docs.docs.values.none { it.name == "moved" }) {
                    docs.docs.values.single { it.name == "one" }.name = "moved"
                    docs.add("one", "root", folder = true)
                }
            }
            val error = runCatching {
                runBlocking { ExtractJob.run(ExtractJob.spec(archive(1).loc(), null, docs.dir, null, null), FakeJobContext()) }
            }.exceptionOrNull()
            assertTrue("after $last changes: $error", error is FsException)
            // The publisher fills the document that it has just created without another look at the folders.
            assertEquals("after $last changes", steps.take(if (last == 5) 6 else last), changed(docs))
        }
    }

    /** Pause may keep an upload open for long, and a server can drop it then. So a small file is finished first. */
    @Test fun slowUploadStopsForCancelButNotForPause() {
        val tar = root.resolve("slow.tar").also { TarFixtures.write(it) { tar -> tar.file("file", ByteArray(3 shl 20)) } }
        for (protocol in listOf(Protocol.SMB, Protocol.WEBDAV)) {
            val server = server(protocol, "/a")
            val writes = AtomicInteger()
            val paused = CopyOnWriteArrayList<Int>()
            val shown = CopyOnWriteArrayList<Long>()
            server.memory.onWrite = { writes.incrementAndGet(); Thread.sleep(20) }
            val job = object : JobContext by FakeJobContext() {
                override suspend fun checkpoint() { paused.add(writes.get()) }
                override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                    shown.add(bytesDone)
                }
            }
            runBlocking { ExtractJob.run(spec(tar, server), job) }
            val all = writes.get()
            assertTrue("$protocol: $all writes", all in 40..60)
            assertEquals("$protocol: Pause looked at inside the file", emptyList<Int>(), paused.filter { it in 1 until all })
            assertTrue("$protocol: $shown", shown.any { it in 1 until (3L shl 20) })

            val other = server(protocol, "/b")
            writes.set(0)
            runBlocking {
                val work = async(Dispatchers.IO, CoroutineStart.LAZY) { ExtractJob.run(spec(tar, other), FakeJobContext()) }
                other.memory.onWrite = { if (writes.incrementAndGet() == 5) work.cancel(); Thread.sleep(20) }
                work.join()
                assertTrue("$protocol", work.isCancelled)
            }
            assertTrue("$protocol: ${writes.get()} writes", writes.get() in 5..20)
            assertEquals("$protocol", emptyMap<String, String>(), other.memory.contents())
        }
    }

    private fun spec(tar: java.nio.file.Path, server: Server) = ExtractJob.spec(tar.loc(), null, server.dest, null, null)

    /** Extracts one large file. Its first upload breaks after a pause. */
    private fun extractAcrossAPause(server: Server): FakeJobContext {
        val tar = root.resolve("large.tar").also { path -> TarFixtures.write(path) { it.file("file", ByteArray(6 shl 20)) } }
        var writing = false
        var paused = false
        var broken = false
        server.memory.onWrite = {
            writing = true
            if (paused && !broken) {
                broken = true
                throw FsException(FsError.IO, "Upload broken")
            }
        }
        val fake = FakeJobContext()
        val job = object : JobContext by fake {
            override suspend fun checkpoint() {
                if (!writing || paused) return
                kotlinx.coroutines.delay(1100)
                paused = true
            }
        }
        runBlocking { ExtractJob.run(spec(tar, server), job) }
        assertTrue(broken)
        return fake
    }

    private fun stages(server: Server) =
        server.requests.map { it.substringAfter(' ') }.filter { "/.fxpart-" in it }.distinct().size

    @Test fun uploadBrokenByAPauseIsMadeAgainOnceItsPartIsDeleted() {
        for (protocol in listOf(Protocol.SMB, Protocol.WEBDAV)) {
            val server = server(protocol, "/a")
            val job = extractAcrossAPause(server)
            assertEquals("$protocol", setOf("/a/file"), server.memory.contents().keys)
            assertEquals("$protocol", ItemOutcome.DONE, job.results.single().outcome)
            assertEquals("$protocol", 6L shl 20, job.state.getLong("bytes"))
            assertEquals("$protocol", 2, stages(server))
        }
    }

    /** The server could still finish the first upload, and then two partial files would be left. */
    @Test fun uploadThatCouldStillAppearIsNotMadeAgain() {
        val server = server(Protocol.WEBDAV, "/a")
        server.memory.keepsBroken = false
        val job = extractAcrossAPause(server)
        assertEquals(emptySet<String>(), server.memory.contents().keys)
        assertEquals(ItemOutcome.FAILED, job.results.single { it.name == "file" }.outcome)
        assertEquals(1, stages(server))
        assertEquals(1, job.state.getInt("failed"))
        assertTrue(job.results.last().message.orEmpty().contains("1 failed"))
        assertNamed(server, job)
    }

    private fun stage(server: Server) =
        server.requests.map { it.substringAfterLast('/') }.first { it.startsWith(".fxpart-") }

    /** One result names the first upload's stage, and the state no longer needs to. */
    private fun assertNamed(server: Server, job: FakeJobContext) {
        val lost = job.results.single { it.name.startsWith(".fxpart-") }
        assertEquals(stage(server) to ItemOutcome.FAILED, lost.name to lost.outcome)
        assertTrue(lost.message, "Check stage ${stage(server)}" in lost.message.orEmpty())
        assertFalse(job.state.has("pending"))
    }

    private fun assertNoneNamed(job: FakeJobContext) =
        assertTrue(job.results.toString(), job.results.none { ".fxpart-" in it.toString() })

    /** The last saved state that [wanted] accepts while one file is extracted, as a crash would leave it. */
    private fun stateWhen(server: Server, wanted: (JSONObject) -> Boolean): JSONObject {
        var saved: String? = null
        val fake = FakeJobContext()
        val job = object : JobContext by fake {
            override fun saveState(vararg paths: List<String>) = saveState()
            override fun saveState() {
                if (fake.state.optJSONObject("pending")?.let(wanted) == true) saved = fake.state.toString()
            }
        }
        runBlocking { ExtractJob.run(spec(archive(1), server), job) }
        return JSONObject(saved!!)
    }

    private fun resume(server: Server, state: JSONObject) = FakeJobContext(recovered = true, state = state).also { job ->
        runBlocking { ExtractJob.run(spec(root.resolve("files.tar"), server), job) }
    }

    private fun breakUploads(server: Server) {
        server.memory.onWrite = { throw FsException(FsError.IO, "Upload broken") }
    }

    @Test fun uploadThatCouldStillAppearIsNamedAfterARestart() {
        val server = server(Protocol.WEBDAV, "/a")
        server.memory.keepsBroken = false
        breakUploads(server)
        val state = stateWhen(server) { !it.has("owner") }
        server.memory.onWrite = {}
        val job = resume(server, state)
        assertNamed(server, job)
        assertEquals(setOf("/a/one/two/file0"), server.memory.contents().keys)
    }

    @Test fun deletedPartIsNotNamedAfterARestart() {
        val server = server(Protocol.WEBDAV, "/a")
        breakUploads(server)
        val state = stateWhen(server) { it.has("removing") }
        assertTrue(server.memory.contents().isEmpty())
        server.memory.onWrite = {}
        assertNoneNamed(resume(server, state))
    }

    @Test fun refusedUploadIsNotNamed() {
        val server = server(Protocol.WEBDAV, "/a")
        server.memory.refusal = FsException(FsError.IO, "The server is out of space", WebDavSession.HttpStatus(507))
        val job = FakeJobContext()
        extract(server, 1, job)
        assertEquals(ItemOutcome.FAILED, job.results.first().outcome)
        assertNoneNamed(job)
    }

    @Test fun newArchiveThatCouldStillAppearIsNamed() {
        val server = server(Protocol.WEBDAV, "/a")
        server.memory.keepsBroken = false
        breakUploads(server)
        val source = Files.writeString(root.resolve("source"), "text").loc()
        val job = FakeJobContext()
        val failure = runCatching {
            runBlocking { CreateJob.run(CreateJob.spec(listOf(source), server.dest, "a.zip", ArchiveFormat.ZIP, null), job) }
        }.exceptionOrNull()
        assertEquals("Upload broken", failure?.message)
        assertNamed(server, job)
    }

    @Test fun finishedJobShowsAsManyItemsAsItsTotal() {
        fun shown(selection: List<String>?, build: (TarFixtures.Builder) -> Unit): Pair<Int, Int?> {
            val tar = root.resolve("count.tar").also { TarFixtures.write(it, build) }
            val out = Files.createTempDirectory(root, "out")
            var last: Pair<Int, Int?>? = null
            val job = object : JobContext by FakeJobContext() {
                override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                    last = itemsDone to itemsTotal
                }
            }
            runBlocking { ExtractJob.run(ExtractJob.spec(tar.loc(), selection, out.loc(), null, null), job) }
            return last!!
        }
        fun files(tar: TarFixtures.Builder) = repeat(4) { tar.file("one/two/file$it", byteArrayOf(1)) }
        assertEquals("Folders without an entry of their own", 4 to 4, shown(null, ::files))
        assertEquals("Folders with entries", 6 to 6, shown(null) { it.dir("one/"); it.dir("one/two/"); files(it) })
        assertEquals("A selected folder", 4 to 4, shown(listOf("one")) { files(it); it.file("other", byteArrayOf(1)) })
        assertEquals("The archive's own root", 4 to 4, shown(null) { it.dir("./"); files(it) })
        assertEquals("The same name twice", 5 to 5, shown(null) { files(it); it.file("one/two/file0", byteArrayOf(2)) })
        assertEquals("A skipped unsafe name", 5 to 5, shown(null) { files(it); it.file("../up", byteArrayOf(2)) })
    }
}
