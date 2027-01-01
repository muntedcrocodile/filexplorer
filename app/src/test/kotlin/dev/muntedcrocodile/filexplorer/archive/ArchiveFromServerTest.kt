// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.ConnectionStore
import dev.muntedcrocodile.filexplorer.remote.FakeSftpServer
import dev.muntedcrocodile.filexplorer.remote.InteractiveCredentials
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import dev.muntedcrocodile.filexplorer.remote.SessionPool
import dev.muntedcrocodile.filexplorer.remote.SftpSession
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.sftp.FileMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** New ZIP archives with a password, made from files that are not on the phone. */
class ArchiveFromServerTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectories(root.resolve("out"))
    private var pool: SessionPool? = null

    @After fun cleanUp() {
        pool?.shutdown()
        FileSystems.register(FakeProviderFileSystem)
        FileSystems.register(JavaIoFileSystem)
        root.toFile().deleteRecursively()
    }

    private fun create(sources: List<Location>, ctx: FakeJobContext) {
        val spec = CreateJob.spec(sources, out.loc(), "new.zip", ArchiveFormat.ZIP, ArchivePasswords.remember("secret".toCharArray()))
        try { runBlocking { CreateJob.run(spec, ctx) } } finally { CreateJob.onTerminal(spec) }
    }

    @Test fun namesFromAServer() {
        val server = FakeSftpServer(folders = setOf("/", "/from"))
        fun file(name: String, text: String) { server.files["/from/$name"] = FakeSftpServer.Node(text.toByteArray()) }
        fun link(name: String) {
            server.files["/from/$name"] = FakeSftpServer.Node(mode = 511, type = FileMode.Type.SYMLINK, target = "/from/plain.txt")
        }
        server.linkTarget = "plain.txt"
        file("plain.txt", "text of plain")
        file("in\\side.txt", "text of inside")
        file("last\\", "text of last")
        link("link")
        link("link\\")

        val store = ConnectionStore(root.resolve("profiles").toFile(), root.resolve("secrets").toFile(), null)
        Remote.init(store)
        store.save(Connection("archive-${root.fileName}", Protocol.SFTP, "label", "server.invalid", username = "me"))
        val saved = store.get("archive-${root.fileName}")!!
        val sessions = SessionPool(store::get, InteractiveCredentials(store), scheduleReaper = false, opener = { SftpSession(it, server.client()) })
        pool = sessions
        FileSystems.register(RemoteFileSystem(sessions))

        val ctx = FakeJobContext()
        create(listOf("plain.txt", "in\\side.txt", "last\\", "link", "link\\").map {
            Location.Remote(saved.id, "/from/$it", saved.address, saved.fingerprint)
        }, ctx)

        val (done, failed) = ctx.results.partition { it.outcome == ItemOutcome.DONE }
        assertEquals(listOf("last\\", "link\\"), failed.map { it.name })
        assertTrue(failed.toString(), failed.all { it.outcome == ItemOutcome.FAILED && "name ends with a backslash" in it.message.orEmpty() })
        assertTrue(done.toString(), done.single().message.orEmpty().startsWith("3 items"))
        @Suppress("DEPRECATION")
        org.apache.commons.compress.archivers.zip.ZipFile(out.resolve("new.zip").toFile()).use { zip ->
            val entries = zip.entries.toList()
            assertEquals(listOf("plain.txt", "in\\side.txt", "link"), entries.map { it.name })
            for (entry in entries) {
                assertTrue(entry.name, entry.generalPurposeBit.usesEncryption())
                assertEquals(entry.name, 99, entry.method) // AES
            }
        }
        net.lingala.zip4j.ZipFile(out.resolve("new.zip").toFile(), "secret".toCharArray()).use { zip ->
            val texts = zip.fileHeaders.associate { header -> header.fileName to zip.getInputStream(header).use { String(it.readBytes()) } }
            assertEquals(mapOf("plain.txt" to "text of plain", "in\\side.txt" to "text of inside", "link" to "plain.txt"), texts)
        }
    }

    /** A source whose name the ZIP library reads as a folder in a way that the job does not know. */
    @Test fun anUnexpectedEntryEndsTheJobWithoutAnArchive() {
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location).let {
                if (it.name == "odd.txt") it.copy(name = "odd.txt/") else it
            }
        })
        val sources = listOf("first.txt", "odd.txt").map {
            Location.Remote("conn", Files.writeString(root.resolve(it), "text of $it").toString())
        }
        val ctx = FakeJobContext()
        val error = assertThrows(FsException::class.java) { create(sources, ctx) }
        assertEquals(FsError.IO, error.error)
        assertTrue(error.message, "odd.txt/ could not be encrypted" in error.message.orEmpty())
        assertFalse(ctx.results.any { it.outcome == ItemOutcome.DONE })
        assertEquals(emptyList<String>(), Files.list(out).use { all -> all.toList().map { it.fileName.toString() } })
        assertEquals("text of odd.txt", Files.readString(root.resolve("odd.txt")))
    }
}
