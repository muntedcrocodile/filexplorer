// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.msfscc.fileinformation.FileInformationFactory
import com.hierynomus.protocol.commons.buffer.Endian
import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import dev.muntedcrocodile.filexplorer.search.Search
import dev.muntedcrocodile.filexplorer.search.SearchEvent
import dev.muntedcrocodile.filexplorer.search.SearchQuery
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import com.hierynomus.protocol.commons.buffer.Buffer as SmbBuffer

/**
 * A server decides how long a listing is. One that never ends must fail before it fills the
 * heap, and must not pass for the whole folder. What is sent here does end, just past the
 * limit, so that code without one fails these tests instead of hanging them.
 */
class ListingLimitTest {
    private val root = TestEnv.init()
    private val conn = Connection("limit-${root.fileName}", Protocol.SFTP, "label", "server.invalid", username = "me")
    private val folder = Location.Remote(conn.id, "/dest", conn.address, conn.fingerprint)
    private val pools = mutableListOf<SessionPool>()

    @After fun cleanup() {
        pools.forEach { it.shutdown() }
        root.toFile().deleteRecursively()
    }

    private fun server(members: Sequence<FakeSftpServer.Member>, batch: Int = 100) = FakeSftpServer().also {
        it.members = members
        it.batch = batch
    }

    private fun files(count: Int) = (1..count).asSequence().map { FakeSftpServer.Member("file-$it") }

    /** 20,000 characters of name and path in each entry, 40 million in all by default. */
    private fun longNames(count: Int = 2_000, letter: Char = 'x') =
        server((1..count).asSequence().map { FakeSftpServer.Member("$it".padEnd(10_000, letter)) }, batch = 10)

    private fun assertTooLarge(server: FakeSftpServer) {
        SftpSession(conn, server.client()).use { session ->
            val failure = assertThrows(FsException::class.java) { session.list("/dest") }
            assertEquals(FsError.IO, failure.error)
            assertTrue(failure.userMessage, "more than 200,000 entries" in failure.userMessage)
            assertEquals("The folder was left open on the server", 0, server.openListings)
            assertEquals(EntryType.DIRECTORY, session.stat("/dest").type)
        }
    }

    private fun connect(server: FakeSftpServer): FileSystem {
        val credentials = InteractiveCredentials(ConnectionStore(root.toFile(), root.toFile(), null))
        val pool = SessionPool({ conn }, credentials, scheduleReaper = false, opener = { SftpSession(it, server.client()) })
        pools.add(pool)
        val remote = RemoteFileSystem(pool)
        return object : FileSystem by remote {
            override fun handles(location: Location) = location is Location.Remote && location.connectionId == conn.id
        }
    }

    @Test fun ordinaryFolderIsListedWhole() {
        val server = server(files(250) + FakeSftpServer.Member("link", link = true))
        SftpSession(conn, server.client()).use { session ->
            val entries = session.list("/dest")
            assertEquals((1..250).map { "file-$it" } + "link", entries.map { it.name })
            assertEquals("/dest/file-1", entries.first().path)
            assertEquals(EntryType.FILE, entries.first().type)
            assertEquals(EntryType.SYMLINK, entries.last().type)
            assertEquals("missing", entries.last().linkTarget)
            assertEquals(0, server.openListings)
        }
    }

    @Test fun folderOfTwoHundredThousandEntriesIsListedWhole() {
        SftpSession(conn, server(files(200_000)).client()).use { assertEquals(200_000, it.list("/dest").size) }
    }

    @Test fun moreEntriesFailTheListing() = assertTooLarge(server(files(200_001)))

    @Test fun longNamesFailTheListingSooner() = assertTooLarge(longNames())

    /** Android stores a string outside ASCII in two bytes a character. */
    @Test fun namesOutsideAsciiReachTheLimitAtHalfTheCharacters() {
        SftpSession(conn, longNames(1_000).client()).use { assertEquals(1_000, it.list("/dest").size) }
        assertTooLarge(longNames(1_000, 'é'))
    }

    @Test fun longLinkTargetsFailTheListingSooner() {
        val server = server((1..2_000).asSequence().map { FakeSftpServer.Member("link-$it", link = true) })
        server.linkTarget = "t".repeat(20_000)
        assertTooLarge(server)
    }

    @Test fun deletingAFolderStopsReadingAtItsFirstEntry() {
        val server = server(files(1_000))
        SftpSession(conn, server.client()).use { session ->
            val failure = assertThrows(FsException::class.java) { session.delete("/dest") }
            assertEquals(FsError.NOT_EMPTY, failure.error)
        }
        assertEquals(1, server.listingReplies)
        assertEquals(0, server.openListings)
    }

    @Test fun folderIsNotEmptyWhenOnlyItsFirstReplyHoldsNothingButDotEntries() {
        val server = server(sequenceOf(".", "..", "file").map { FakeSftpServer.Member(it) }, batch = 2)
        SftpSession(conn, server.client()).use { session ->
            val failure = assertThrows(FsException::class.java) { session.delete("/dest") }
            assertEquals(FsError.NOT_EMPTY, failure.error)
        }
        assertEquals(2, server.listingReplies)
        assertEquals(emptyList<String>(), server.log.toList())
    }

    @Test fun emptyFolderIsDeleted() {
        val server = server(sequenceOf(".", "..").map { FakeSftpServer.Member(it) })
        SftpSession(conn, server.client()).use { it.delete("/dest") }
        assertEquals(listOf("rmdir /dest"), server.log.toList())
        assertEquals(0, server.openListings)
    }

    /** A partial listing would be shown, searched and copied as the whole folder. */
    @Test fun tooLargeFolderFailsTheTabWithoutAskingTheServerAgain() {
        val server = longNames()
        val failure = assertThrows(FsException::class.java) { connect(server).list(folder) }
        assertTrue(failure.userMessage, "more than 200,000 entries" in failure.userMessage)
        assertEquals(1, server.listings)
    }

    @Test fun searchReportsTheFolderInsteadOfSearchingPartOfIt() {
        FileSystems.register(connect(longNames()))
        val events = runBlocking { Search.run(SearchQuery(folder, "x")).toList() }
        val problem = events.filterIsInstance<SearchEvent.Problem>().single()
        assertEquals(folder, problem.location)
        assertTrue(problem.message, "more than 200,000 entries" in problem.message)
        assertEquals(emptyList<SearchEvent.Match>(), events.filterIsInstance<SearchEvent.Match>())
    }

    @Test fun moveStopsBeforeChangingAnything() {
        val server = longNames()
        FileSystems.register(connect(server))
        FileSystems.register(TransferTestFs(root))
        val target = Files.createDirectory(root.resolve("target"))
        val spec = JSONObject().put("sources", JSONArray().put(folder.toJson())).put("dest", target.loc().toJson())
            .put("move", true)
        val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, FakeJobContext()) } }
        assertTrue(failure.userMessage, "more than 200,000 entries" in failure.userMessage)
        assertEquals(emptyList<String>(), server.log.toList())
        assertEquals(0, target.toFile().list()!!.size)
    }

    /** One entry as a server sends it. The one after it starts [next] bytes further on, or 0 ends the reply. */
    private fun smbBytes(name: String, next: Long = 0L): ByteArray {
        val bytes = name.toByteArray(Charsets.UTF_16LE)
        val buffer = SmbBuffer.PlainBuffer(Endian.LE)
        buffer.putUInt32(next).putUInt32(0L)
        repeat(4) { buffer.putLong(133_000_000_000_000_000L) }
        buffer.putLong(1L).putLong(4096L).putUInt32(0x80L).putUInt32(bytes.size.toLong()).putUInt32(0L)
        buffer.putByte(0).putByte(0).putRawBytes(ByteArray(24)).putUInt16(0).putLong(7L).putRawBytes(bytes)
        return buffer.compactData
    }

    private fun smbEntry(name: String): FileIdBothDirectoryInformation =
        FileInformationFactory.parseFileIdBothDirectoryInformation(SmbBuffer.PlainBuffer(smbBytes(name), Endian.LE))

    private fun smbNames(names: Sequence<String>) = smbListing("/folder", names.map(::smbEntry).iterator())

    @Test fun smbFolderIsListedWhole() {
        val entries = smbNames(sequenceOf(".", "..", "a", "b"))
        assertEquals(listOf("/folder/a", "/folder/b"), entries.map { it.path })
        assertEquals(EntryType.FILE, entries.first().type)
        assertEquals(1L, entries.first().size)
        assertEquals(200_000, smbNames((1..200_000).asSequence().map { "file-$it" }).size)
    }

    @Test fun smbListingHasTheSameLimits() {
        for (names in listOf((1..200_001).asSequence().map { "file-$it" },
            (1..70_000).asSequence().map { "$it".padEnd(255, 'x') })) {
            val failure = assertThrows(FsException::class.java) { smbNames(names) }
            assertEquals(FsError.IO, failure.error)
            assertTrue(failure.userMessage, "more than 200,000 entries" in failure.userMessage)
        }
    }

    /** smbj goes round such a reply without asking the server again, so closing the connection doesn't end it. */
    @Test fun smbReplyThatPointsBackAtItselfFails() {
        val reply = smbBytes(".", next = 112L).copyOf(112) + smbBytes(".", next = 0xFFFFFF90L) // -112
        val found = FileInformationFactory.createFileInformationIterator(reply,
            FileInformationFactory.getDecoder(FileIdBothDirectoryInformation::class.java))
        // It never ends by itself. Stop it past the limit, so that code without one fails here.
        val bounded = found.asSequence().onEachIndexed { index, _ -> check(index < 300_000) { "Read past the limit" } }
        val failure = assertThrows(FsException::class.java) { smbListing("/folder", bounded.iterator()) }
        assertEquals(FsError.IO, failure.error)
        assertTrue(failure.userMessage, "more than 200,000 entries" in failure.userMessage)
    }

    /** The sign-in worked, so only the folder is reported. Any other error still fails the test. */
    @Test fun connectionTestPassesWhenOnlyTheStartFolderIsTooLarge() {
        SftpSession(conn, server(files(3)).client()).use {
            assertEquals("Opened /dest (3 items)", Remote.openStart(it, "/dest"))
            assertThrows(FsException::class.java) { Remote.openStart(it, "/missing") }
        }
        SftpSession(conn, longNames().client()).use {
            val line = Remote.openStart(it, "/dest")
            assertTrue(line, "/dest" in line && "more than 200,000 entries" in line)
        }
    }
}
