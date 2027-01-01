// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.FakeProviderFileSystem
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest

/** Cuts the connection at every request of a Replace, on each kind of server, and looks at both files afterwards. */
class PutBackTest {
    private enum class Kind { SFTP_LINKS, SFTP_NO_LINKS, SFTPGO, SMB, WEBDAV }

    /** What happens to the request that was on its way when the connection was lost. */
    private enum class Fate { LOST, DONE, LATER, AT_THE_END }

    private class Node(val bytes: ByteArray, val time: Long, val id: Long, val etag: String)

    private class Server(val kind: Kind) {
        val files = sortedMapOf<String, Node>()
        /** Requests that change a name, counted from the moment the original moves aside. */
        val changes = mutableListOf<String>()
        val cuts = mutableMapOf<Int, Fate>()
        val late = mutableListOf<() -> Unit>()
        /** Runs just before the change with this number arrives. */
        val before = mutableMapOf<Int, () -> Unit>()
        /** Refuses the app's test files, so that nobody can tell what a rename does. */
        var refusesProbes = false
        var down = false
        /** Android refuses each new connection because the permission is missing. The reason can be [certain] or not. */
        var blocked = false
        var certain = true
        private var generation = 0
        private var started = false
        private var ids = 0L

        fun node(text: String, time: Long = 1) = Node(text.toByteArray(), time, ++ids, "\"${++ids}\"")

        fun change(what: String, path: String, act: () -> Unit) {
            if (".fx-backup-" in path) started = true
            val probe = ".fx-probe-" in path
            if (probe && refusesProbes) throw SFTPException(StatusCode.PERMISSION_DENIED, "no")
            if (!started || probe) return act()
            val number = changes.size
            changes += what
            before.remove(number)?.invoke()
            when (val fate = cuts.remove(number)) {
                null -> { act(); arrive() }
                else -> {
                    when (fate) {
                        Fate.DONE -> act()
                        Fate.LATER, Fate.AT_THE_END -> late += act
                        Fate.LOST -> {}
                    }
                    atTheEnd = fate == Fate.AT_THE_END
                    down = true
                    generation++
                    throw SFTPException("Connection reset")
                }
            }
        }
        private var atTheEnd = false
        private fun arrive() { if (!atTheEnd) deliver() }
        /** Requests that a slow server only now carries out. A refusal reaches nobody. */
        fun deliver() {
            val waiting = late.toList()
            late.clear()
            waiting.forEach { runCatching(it) }
        }

        fun move(from: String, to: String) {
            val node = files[from] ?: throw SFTPException(StatusCode.NO_SUCH_FILE, "gone")
            if (to in files && kind != Kind.SFTPGO) throw SFTPException(StatusCode.FAILURE, "taken")
            files.remove(from)
            // A WebDAV server gives a moved file a new validator.
            files[to] = if (kind == Kind.WEBDAV) Node(node.bytes, node.time, node.id, "\"${++ids}\"") else node
        }

        fun open(conn: Connection): ProtocolSession {
            if (blocked) throw LocalNetwork.blocked(conn, FsException(FsError.DISCONNECTED, "No answer.", LocalNetworkBlocked(null, certain)))!!
            if (down) throw FsException(FsError.DISCONNECTED, "Cannot reach the server")
            return Session(generation)
        }

        inner class Session(private val mine: Int) : ProtocolSession {
            private fun check() { if (down || mine != generation) throw SFTPException("Connection reset") }
            private fun <T> run(path: String, block: () -> T): T = try {
                check()
                block()
            } catch (e: SFTPException) {
                if (e.statusCode == StatusCode.FAILURE && kind in setOf(Kind.SMB, Kind.WEBDAV)) throw FsException(FsError.EXISTS, "Taken: $path", e)
                throw Ssh.sftpError(path, e)
            }
            private val names = SftpNames(object : SftpRequests {
                override fun lstat(path: String): FileAttributes? {
                    check()
                    val node = files[path] ?: return null
                    return FileAttributes.Builder().withType(FileMode.Type.REGULAR).withPermissions(420)
                        .withSize(node.bytes.size.toLong()).withAtimeMtime(node.time, node.time).withUIDGID(1, 1).build()
                }
                override fun create(path: String) { check(); change("create", path) {
                    if (path in files) throw SFTPException(StatusCode.FAILURE, "taken")
                    files[path] = node("", 9)
                } }
                override fun rename(from: String, to: String) { check(); change("rename", "$from $to") { move(from, to) } }
                override fun link(existing: String, path: String) { check(); change("link", "$existing $path") {
                    if (kind != Kind.SFTP_LINKS || path in files) throw SFTPException(StatusCode.FAILURE, "no")
                    files[path] = files.getValue(existing)
                } }
                override fun remove(path: String) { check(); change("remove", path) {
                    files.remove(path) ?: throw SFTPException(StatusCode.NO_SUCH_FILE, "gone")
                } }
            }, linksOffered = kind != Kind.SFTPGO, profile = this@Server)
            private val sftp get() = kind != Kind.SMB && kind != Kind.WEBDAV

            override val alive get() = !down && mine == generation
            override val moveChangesValidators get() = kind == Kind.WEBDAV
            override fun capabilities() = when (kind) {
                Kind.SMB -> smbCapabilities("3.1.1")
                Kind.WEBDAV -> webDavCapabilities()
                else -> sftpCapabilities(true, kind != Kind.SFTPGO)
            }
            override fun stat(path: String): RemoteStat = run(path) {
                if (path == "/d" || path == "/") return@run RemoteStat(path, RemotePaths.name(path), EntryType.DIRECTORY)
                val node = files[path] ?: throw FsException(FsError.NOT_FOUND, "Not found: $path")
                RemoteStat(path, RemotePaths.name(path), EntryType.FILE, size = node.bytes.size.toLong(), modified = node.time * 1000,
                    etag = node.etag.takeIf { kind == Kind.WEBDAV }, inode = node.id.takeIf { kind == Kind.SMB },
                    smbWriteTime = node.time.takeIf { kind == Kind.SMB })
            }
            override fun list(path: String) = files.keys.filter { RemotePaths.parent(it) == path }.map(::stat)
            override fun openInput(path: String, offset: Long): InputStream = run(path) { files.getValue(path).bytes.inputStream() }
            override fun openOutput(path: String): OutputStream = error("unexpected write")
            override fun writeWithReceipt(path: String, write: (OutputStream) -> Unit): String? {
                val out = ByteArrayOutputStream()
                write(out)
                run(path) { files[path] = Node(out.toByteArray(), 5, ++ids, "\"${++ids}\"") }
                return null
            }
            override fun mkdir(path: String) = error("unexpected mkdir")
            override fun createFile(path: String) = run(path) {
                if (sftp) names.createFile(path) else files[path] = node("", 9)
            }
            override fun checkNewFile(path: String) { if (sftp) run(path) { names.checkNewFile(path) } }
            override fun delete(path: String): Unit = run(path) { change("remove", path) { files.remove(path) } }
            override fun rename(from: String, to: String) = run(from) {
                if (sftp) names.rename(from, to) else change("move", "$from $to") { move(from, to) }
            }
            override fun publishNoReplace(from: String, to: String, expected: dev.muntedcrocodile.filexplorer.fs.Entry) = run(from) {
                if (sftp) names.publish(from, to) else rename(from, to)
            }
            override fun setAside(from: String, to: String, expected: dev.muntedcrocodile.filexplorer.fs.Entry) = run(from) {
                if (sftp) names.setAside(from, to) else rename(from, to)
            }
            override fun restoreBackup(from: String, to: String, type: EntryType) = run(from) {
                if (sftp) names.publish(from, to) else rename(from, to)
            }
            override fun checkRestore(path: String) { if (sftp) run(path) { names.checkRestore(path) } }
            override val nameGuaranteed get() = !sftp || names.guaranteed
            override fun close() {}
        }

        fun hashes() = files.mapValues { hash(it.value.bytes) }
    }

    private companion object {
        fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        const val TARGET = "/d/file"
        const val SHOW = "To see them, turn on Show hidden entries in Settings."
    }

    private val old = hash("the old file".toByteArray())
    private val new = hash("the new contents".toByteArray())
    private val root = TestEnv.init()
    private val source = Files.writeString(root.resolve("file"), "the new contents")
    private val pools = mutableListOf<SessionPool>()

    @After fun cleanup() {
        pools.forEach { it.shutdown() }
        FileSystems.register(FakeProviderFileSystem)
        FileSystems.register(JavaIoFileSystem)
        root.toFile().deleteRecursively()
    }

    private class Run(val job: FakeJobContext, val rests: List<Long>, val texts: List<String>, val paused: String?) {
        val message get() = job.results.single().message.orEmpty()
        fun hidden(key: String): String = job.state.getJSONObject("item0").getString(key)
        /** The text of the pause, which must also name the folder. */
        fun pausedWithoutPlace(): String? = paused?.replaceFirst(Regex(" Check the job result\\. Look in \\S*/d\\."), "")
        fun hiddenFiles() = "The old file may be ${hidden("backup")}, the new one ${hidden("stageName")}. Both are hidden. $SHOW"
    }

    /** One start of the job. [onRest] gets the number of the wait. */
    private fun Server.run(state: JSONObject? = null, onRest: (Int) -> Unit = { if (it == 2) down = false }): Run {
        val protocol = when (kind) { Kind.SMB -> Protocol.SMB; Kind.WEBDAV -> Protocol.WEBDAV; else -> Protocol.SFTP }
        val conn = Connection("server", protocol, "Server", "127.0.0.1", share = if (kind == Kind.SMB) "s" else "")
        val credentials = object : RemoteCredentials {
            override fun password(c: Connection, retry: Boolean) = error("unexpected sign-in")
            override fun privateKey(c: Connection, retry: Boolean) = error("unexpected sign-in")
            override fun passphrase(c: Connection, retry: Boolean) = error("unexpected sign-in")
            override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = error("rejected")
            override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = error("unexpected sign-in")
        }
        val pool = SessionPool({ conn }, credentials, opener = { open(it) }).also { pools += it }
        FileSystems.register(TransferTestFs(root))
        FileSystems.register(RemoteFileSystem(pool))
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson())).put("move", false)
            .put("dest", Location.Remote(conn.id, "/d", conn.address, conn.fingerprint).toJson())
        val fake = FakeJobContext(recovered = state != null, state = state ?: JSONObject())
        val rests = mutableListOf<Long>()
        val texts = mutableListOf<String>()
        val job = object : JobContext by fake {
            override suspend fun rest(millis: Long) { rests += millis; onRest(rests.size) }
            override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) { current?.let(texts::add) }
        }
        val paused = try {
            runBlocking { TransferJob.run(spec, job) }
            null
        } catch (e: FsException) {
            (e.cause as? InvalidCheckpoint ?: throw e).prompt
        }
        return Run(fake, rests, texts, paused)
    }

    private fun server(kind: Kind, vararg cuts: Pair<Int, Fate>) = Server(kind).apply {
        files[TARGET] = node("the old file")
        this.cuts += cuts
    }

    private fun Server.name() = hashes()[TARGET]

    /** Whatever happened, no contents are lost, and a file that stayed hidden is named with what to do. */
    private fun Server.check(what: String, run: Run) {
        val there = hashes()
        assertEquals(what, "the new contents", Files.readString(source))
        assertTrue("$what: the new file is gone, $there", new in there.values)
        assertTrue("$what: the old file is gone, $there", old in there.values || (there[TARGET] == new && "remove" == changes.last()))
        val result = run.job.results.single()
        if (result.outcome == ItemOutcome.DONE) return assertEquals(what, mapOf(TARGET to new), there)
        for ((path, contents) in there) {
            val hidden = path.substringAfterLast('/').takeIf { it.startsWith(".fx-") } ?: continue
            assertTrue("$what: $hidden is not in ${result.message}", hidden in result.message.orEmpty())
            if (TARGET in there && there[TARGET] == old) continue
            val which = if (contents == old) "The old file may (still )?be ${Regex.escape(hidden)}" else "the new one ${Regex.escape(hidden)}"
            assertTrue("$what: ${result.message}", Regex(which).containsMatchIn(result.message.orEmpty()))
            assertTrue("$what: ${result.message}", "If file is missing, rename" in result.message.orEmpty() || there[TARGET] == new)
        }
    }

    private fun changesOf(kind: Kind) = server(kind).let { server ->
        val run = server.run()
        assertEquals("${run.job.results}", ItemOutcome.DONE, run.job.results.single().outcome)
        server.changes.toList()
    }

    @Test fun eachServerNeedsTheseRequests() {
        assertEquals(listOf("rename", "link", "remove", "remove"), changesOf(Kind.SFTP_LINKS))
        assertEquals(listOf("rename", "rename", "remove"), changesOf(Kind.SFTP_NO_LINKS))
        assertEquals(listOf("rename", "create", "rename", "remove"), changesOf(Kind.SFTPGO))
        assertEquals(listOf("move", "move", "remove"), changesOf(Kind.SMB))
        assertEquals(listOf("move", "move", "remove"), changesOf(Kind.WEBDAV))
    }

    @Test fun aConnectionLostAtAnyRequestLosesNoFileAndTheNameComesBack() {
        for (kind in Kind.entries) for (at in changesOf(kind).indices) for (fate in Fate.entries) {
            val server = server(kind, at to fate)
            val run = server.run()
            val what = "$kind, cut at $at, $fate"
            assertEquals(what, null, run.paused)
            if (kind != Kind.SFTPGO && fate in setOf(Fate.LOST, Fate.DONE))
                assertTrue("$what: ${server.files.keys}", server.name() in setOf(old, new))
            server.deliver()
            server.check(what, run)
        }
    }

    @Test fun aSecondLossAtAnyRequestLosesNoFile() {
        for (kind in Kind.entries) for (first in changesOf(kind).indices) for (fate in Fate.entries)
            for (second in first + 1..first + 4) for (again in Fate.entries) {
                val server = server(kind, first to fate, second to again)
                val what = "$kind, cut at $first $fate and $second $again"
                // Back again after two waits, each time.
                val run = server.run { if (it % 2 == 0) server.down = false }
                assertEquals(what, null, run.paused)
                if (kind != Kind.SFTPGO && setOf(fate, again).all { it in setOf(Fate.LOST, Fate.DONE) })
                    assertTrue("$what: ${server.files.keys}", server.name() in setOf(old, new))
                server.deliver()
                server.check(what, run)
            }
    }

    @Test fun aRunningJobPutsTheOldFileBack() {
        for (kind in Kind.entries - Kind.SFTPGO) {
            val server = server(kind, 1 to Fate.LOST)
            val run = server.run()
            assertEquals("$kind", old, server.name())
            val stage = run.hidden("stageName")
            assertEquals("$kind", mapOf(TARGET to old, "/d/$stage" to new), server.hashes())
            assertEquals("$kind", "Restored file after interrupted publication. Source kept. Check $stage", run.message.removeSuffix("."))
            assertEquals("$kind", listOf(2_000L, 5_000L), run.rests)
            assertTrue("${run.texts}", "Connection lost. Trying to put the old file back." in run.texts)
        }
    }

    /** The server put the old file back, but its answer was lost. The result must not send the user to a file that is gone. */
    @Test fun aRestoreWithALostAnswerDoesNotNameTheBackup() {
        for (kind in listOf(Kind.SFTP_NO_LINKS, Kind.SMB, Kind.WEBDAV)) {
            val server = server(kind, 0 to Fate.DONE, 1 to Fate.DONE)
            val run = server.run { if (it % 2 == 0) server.down = false }
            assertEquals("$kind", old, server.name())
            assertEquals("$kind", listOf(server.changes[0], server.changes[0]), server.changes)
            assertTrue(run.message, run.message.startsWith(
                if (kind == Kind.WEBDAV) "The original should be back under its own name. Check file. Source kept." else "Restored file after interrupted publication."))
            assertFalse(run.message, run.hidden("backup") in run.message)
        }
    }

    /** SFTPGo replaces files when it renames, so a late request could replace the old file after its return. */
    @Test fun aServerWhoseRenameReplacesKeepsBothFilesAndSaysWhatToDo() {
        for (state in listOf("running", "restarted")) {
            val server = server(Kind.SFTPGO, 0 to Fate.DONE)
            val run = if (state == "running") server.run() else server.run(server.killedWhileWaiting())
            val backup = run.hidden("backup")
            val stage = run.hidden("stageName")
            assertEquals(state, mapOf("/d/$backup" to old, "/d/$stage" to new), server.hashes())
            assertEquals(state, "The old file was not put back, because this server can replace files when it renames one. " +
                "The old file may be $backup, the new one $stage. Both are hidden. $SHOW " +
                "If file is missing, rename one of them to file. Source kept.", run.message.substringBefore(" Look in "))
            assertEquals(state, null, run.paused)
        }
    }

    @Test fun aFileAtTheNormalNameIsKeptAlongsideHiddenCopies() {
        val server = server(Kind.SFTPGO, 2 to Fate.LOST)
        val run = server.run()
        assertEquals(hash(ByteArray(0)), server.name())
        assertTrue(run.message, "The old file may be ${run.hidden("backup")}, the new one ${run.hidden("stageName")}. Both are hidden. $SHOW " +
            "If file is missing, rename one of them to file. Keep file and the hidden copies until you know which ones you need." in run.message)
    }

    /** The new file's own RENAME arrives late, after somebody removed the placeholder. The old file must not be in its way. */
    @Test fun aLateInstallNeverMeetsARestoredFile() {
        for (state in listOf("running", "restarted", "restarted, and nobody can tell what a rename does")) {
            val server = server(Kind.SFTPGO, 2 to Fate.AT_THE_END)
            val run = if (state == "running") server.run {
                server.files.remove(TARGET)
                server.down = false
            } else {
                val saved = server.killedWhileWaiting()
                server.files.remove(TARGET)
                server.refusesProbes = "nobody" in state
                server.run(saved)
            }
            val backup = run.hidden("backup")
            assertEquals(state, old, server.hashes()["/d/$backup"])
            server.deliver()
            assertEquals(state, mapOf("/d/$backup" to old, TARGET to new), server.hashes())
            assertTrue(run.message, "The old file may be $backup" in run.message)
            assertTrue(run.message, "If file is missing, rename one of them to file." in run.message)
        }
    }

    /** Unknown is not safe, also on a server that would refuse. */
    @Test fun withoutAnAnswerAboutRenamesNothingIsPutBack() {
        for (kind in listOf(Kind.SFTP_LINKS, Kind.SFTP_NO_LINKS, Kind.SFTPGO)) {
            val server = server(kind, 0 to Fate.DONE)
            val saved = server.killedWhileWaiting()
            server.refusesProbes = true
            val run = server.run(saved)
            assertEquals("$kind", mapOf("/d/${run.hidden("backup")}" to old, "/d/${run.hidden("stageName")}" to new), server.hashes())
            assertTrue(run.message, "The old file may be ${run.hidden("backup")}, the new one ${run.hidden("stageName")}." in run.message)
        }
    }

    /** The app ends while it waits. What it saved is what the next start gets. */
    private fun Server.killedWhileWaiting(): JSONObject {
        lateinit var saved: JSONObject
        val state = JSONObject()
        assertThrows(CancellationException::class.java) {
            run(state) { saved = JSONObject(state.toString()); throw CancellationException("killed") }
        }
        down = false
        return saved
    }

    @Test fun theNextStartPutsTheOldFileBack() {
        for (kind in Kind.entries - Kind.SFTPGO) for (at in 0..1) for (fate in listOf(Fate.LOST, Fate.DONE)) {
            val server = server(kind, at to fate)
            val run = server.run(server.killedWhileWaiting())
            val what = "$kind, cut at $at, $fate"
            assertTrue("$what: ${server.files.keys}", server.name() in setOf(old, new))
            server.check(what, run)
        }
    }

    /** 1.0.0 gave up if the connection was lost again just after a restart. */
    @Test fun aLossAfterARestartIsWaitedForToo() {
        for (kind in Kind.entries - Kind.SFTPGO) {
            val server = server(kind, 0 to Fate.DONE, 1 to Fate.LOST)
            val run = server.run(server.killedWhileWaiting())
            assertEquals("$kind: ${run.message}", old, server.name())
        }
    }

    @Test fun theJobPausesWhenTheServerStaysAwayAndResumePutsTheOldFileBack() {
        for (kind in Kind.entries - Kind.SFTPGO) {
            val server = server(kind, 1 to Fate.LOST)
            val first = server.run { }
            assertEquals("$kind", "file may be missing on the server. When the server can be reached, choose Resume to try to restore the old file. " +
                first.hiddenFiles(), first.pausedWithoutPlace())
            assertTrue("$kind", first.job.results.isEmpty())
            assertEquals("$kind", listOf(2, 5, 10, 20, 30, 30, 30).map { it * 1000L }, first.rests)
            val offline = server.run(JSONObject(first.job.state.toString())) { }
            assertEquals("$kind", "The server can't be reached. Choose Resume when it can be reached again.", offline.paused)
            assertTrue("$kind", offline.job.results.isEmpty())
            server.down = false
            val last = server.run(JSONObject(offline.job.state.toString()))
            assertEquals("$kind", old, server.name())
            server.check("$kind", last)
        }
    }

    /** The phone comes home onto its Wi-Fi in the middle of a Replace, and Android then wants the permission. */
    @Test fun aBlockedRestorePausesAtOnceAndNamesTheFileAndThePermission() {
        for (kind in Kind.entries - Kind.SFTPGO) for (at in 0..1) for (newer in listOf(false, true)) {
            val what = "$kind, cut at $at, newer: $newer"
            val server = server(kind, at to if (at == 0) Fate.DONE else Fate.LOST)
            server.before[at] = { server.blocked = true }
            val first = server.run { }
            assertEquals(what, "file may be missing on the server. FileXplorer could not reach 127.0.0.1. It is not allowed to connect to " +
                "devices on your local network. Choose Resume to allow it and try to restore the old file. " + first.hiddenFiles(), first.pausedWithoutPlace())
            assertEquals(what, emptyList<Long>(), first.rests)
            val again = server.run(JSONObject(first.job.state.toString())) { }
            assertTrue("$what: ${again.paused}", "not allowed to connect to devices on your local network" in again.paused!!)
            assertTrue(what, again.job.results.isEmpty())
            server.blocked = false
            server.down = false
            if (newer) server.files[TARGET] = server.node("somebody else's", 7)
            val last = server.run(JSONObject(again.job.state.toString()))
            assertEquals(what, if (newer) hash("somebody else's".toByteArray()) else old, server.name())
            if (newer) assertTrue("$what: the old file is gone", old in server.hashes().values)
            else server.check(what, last)
        }
    }

    /** The server may also be off, or behind a VPN. So the job waits as usual, and says both. */
    @Test fun aRestoreThatIsPerhapsBlockedWaitsFirst() {
        val server = server(Kind.SMB, 1 to Fate.LOST)
        server.certain = false
        server.before[1] = { server.blocked = true }
        val run = server.run { }
        assertEquals(7, run.rests.size)
        assertTrue("${run.paused}", run.paused!!.startsWith("file may be missing on the server. FileXplorer can't reach it. It may also need your permission"))
        assertTrue("${run.paused}", run.paused.endsWith(run.hiddenFiles()))
    }

    /** Another program's file with the normal name stays as it is, whenever it arrives. */
    @Test fun aFileThatTookTheNameIsKept() {
        val theirs = "somebody else's"
        for (kind in Kind.entries) for (during in listOf(false, true)) {
            val server = server(kind, 0 to Fate.DONE)
            fun take() { server.files[TARGET] = server.node(theirs, 7) }
            if (during) server.before[1] = ::take
            val run = server.run {
                if (!during) take()
                server.down = false
            }
            if (during && kind == Kind.SFTPGO) continue // It sends no request that another program could meet.
            val backup = run.hidden("backup")
            val stage = run.hidden("stageName")
            assertEquals("$kind $during", mapOf("/d/$backup" to old, "/d/$stage" to new, TARGET to hash(theirs.toByteArray())), server.hashes())
            assertTrue(run.message, "The old file may be $backup, the new one $stage. Both are hidden. $SHOW" in run.message)
            assertTrue(run.message, "Check file." in run.message)
        }
    }

    @Test fun aBackupThatSomebodyChangedIsLeft() {
        for (kind in Kind.entries) {
            val server = server(kind, 0 to Fate.DONE)
            val run = server.run {
                val backup = server.files.keys.single { ".fx-backup-" in it }
                server.files[backup] = server.node("longer than the old file", 8)
                server.down = false
            }
            val backup = run.hidden("backup")
            assertEquals("$kind", setOf("/d/$backup", "/d/${run.hidden("stageName")}"), server.files.keys)
            assertEquals("$kind", hash("longer than the old file".toByteArray()), server.hashes()["/d/$backup"])
            assertTrue(run.message, "Cannot confirm the original, so it was not put back. The old file may be $backup" in run.message)
        }
    }

    @Test fun cancelWhileWaitingSendsNothingMore() {
        val server = server(Kind.SMB, 0 to Fate.DONE)
        server.killedWhileWaiting()
        assertEquals(listOf("move"), server.changes)
        assertFalse(TARGET in server.files)
        assertEquals(setOf(old, new), server.hashes().values.toSet())
    }
}
