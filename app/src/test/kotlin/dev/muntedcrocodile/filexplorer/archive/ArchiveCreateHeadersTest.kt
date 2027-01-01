// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/** What each writer stores about a folder, files and a link, read with the libraries and not with the app's own reader. */
class ArchiveCreateHeadersTest {
    private lateinit var root: Path
    private lateinit var out: Path
    private val modified = 1_700_000_000_000

    @Before fun setup() { root = TestEnv.init(); out = Files.createDirectory(root.resolve("out")) }
    @After fun cleanup() { FileSystems.register(FakeProviderFileSystem) }

    /** Archives a new folder, whose items report what [change] makes of them. */
    private fun create(format: ArchiveFormat, password: String? = null, change: (Entry) -> Entry): Path = runBlocking {
        val dir = Files.createDirectories(Files.createTempDirectory(root, "case").resolve("dir"))
        Files.writeString(dir.resolve("plain"), "12345")
        Files.writeString(dir.resolve("unsized"), "1234567")
        Files.createSymbolicLink(dir.resolve("link"), Paths.get("plain"))
        val server = UUID.randomUUID().toString()
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location is Location.Remote
            override fun stat(location: Location) = change(FakeProviderFileSystem.stat(location))
            override fun list(dir: Location) = JavaIoFileSystem.list(Location.Local((dir as Location.Remote).path)).let { listing ->
                listing.copy(entries = listing.entries.map { stat(Location.Remote(server, (it.location as Location.Local).path)) })
            }
        })
        val name = dir.parent.fileName.toString() + format.extension
        val spec = CreateJob.spec(listOf(Location.Remote(server, dir.toString())), out.loc(), name, format,
            password?.let { ArchivePasswords.remember(it.toCharArray()) })
        try { CreateJob.run(spec, FakeJobContext()) } finally { CreateJob.onTerminal(spec) }
        out.resolve(name)
    }

    private fun known(e: Entry) = e.copy(modified = modified, uid = 1234, gid = 5678, owner = "ann", group = "staff",
        size = if (e.name == "unsized") null else e.size, mode = if (e.isDirectory) 0x1e8 else 0x1a0)
    private fun bare(e: Entry) = e.copy(modified = modified, uid = null, gid = null, owner = null, group = null, mode = null)

    private fun tar(format: ArchiveFormat, change: (Entry) -> Entry): Map<String, String> =
        ArchiveFormat.decompressor(format, Files.newInputStream(create(format, change = change)), ArchiveBudget()).use { raw ->
            val tar = TarArchiveInputStream(raw)
            generateSequence { tar.nextEntry as TarArchiveEntry? }.associate { e ->
                e.name to "${e.mode.toString(16)} ${e.size} ${e.longUserId}/${e.longGroupId} ${e.userName}/${e.groupName} " +
                    "'${e.linkName}' ${e.lastModifiedTime.toMillis()} '${String(tar.readBytes())}'"
            }
        }

    @Test fun tarKeepsTypeModeOwnerTimeAndSize() {
        for (format in listOf(ArchiveFormat.TAR, ArchiveFormat.TAR_GZ, ArchiveFormat.TAR_XZ)) assertEquals(format.name, mapOf(
            "dir/" to "41e8 0 1234/5678 ann/staff '' $modified ''",
            "dir/plain" to "81a0 5 1234/5678 ann/staff '' $modified '12345'",
            "dir/unsized" to "81a0 7 1234/5678 ann/staff '' $modified '1234567'",
            "dir/link" to "a1ff 0 1234/5678 ann/staff 'plain' $modified ''",
        ), tar(format, ::known))
    }

    @Suppress("DEPRECATION")
    private fun zip(password: String?, change: (Entry) -> Entry): Map<String, String> =
        org.apache.commons.compress.archivers.zip.ZipFile(create(ArchiveFormat.ZIP, password, change).toFile()).use { zip ->
            zip.entries.toList().associate { e ->
                assertEquals(ZipArchiveEntry.PLATFORM_UNIX, e.platform)
                assertEquals(e.name, modified, e.lastModifiedTime.toMillis())
                e.name to "${e.unixMode.toString(16)} ${e.size} " +
                    if (e.generalPurposeBit.usesEncryption()) "encrypted" else "'${String(zip.getInputStream(e).readBytes())}'"
            }
        }

    @Test fun zipKeepsTypeModeTimeAndSize() = assertEquals(mapOf(
        "dir/" to "41e8 0 ''", "dir/plain" to "81a0 5 '12345'", "dir/unsized" to "81a0 7 '1234567'", "dir/link" to "a1ff 5 'plain'",
    ), zip(null, ::known))

    @Test fun encryptedZipKeepsTypeModeTimeAndSize() = assertEquals(mapOf(
        "dir/" to "41e8 0 ''", "dir/plain" to "81a0 5 encrypted", "dir/unsized" to "81a0 7 encrypted", "dir/link" to "a1ff 5 encrypted",
    ), zip("secret", ::known))

    @Test fun itemsWithoutAModeGetTheUsualOne() {
        for (stored in listOf(tar(ArchiveFormat.TAR, ::bare), zip(null, ::bare), zip("secret", ::bare))) {
            assertEquals(listOf("41ed", "81a4", "81a4", "a1ff"), stored.values.map { it.take(4) }.sorted())
        }
    }

    /** The dialog doesn't offer these formats, but a saved job names its format itself. */
    @Test fun aSavedJobCannotCreateAFormatThatIsOnlyRead() {
        for (format in ArchiveFormat.entries - ArchiveFormat.creatable.toSet()) {
            val source = Files.writeString(root.resolve("file"), "x").loc()
            val spec = CreateJob.spec(listOf(source), out.loc(), "a", ArchiveFormat.TAR, null).put("format", format.name)
            val failure = assertThrows(FsException::class.java) { runBlocking { CreateJob.run(spec, FakeJobContext()) } }
            assertEquals(FsError.UNSUPPORTED, failure.error)
            assertEquals("Cannot create ${format.label} archives", failure.userMessage)
            assertEquals(emptyList<String>(), out.toFile().list()!!.toList())
        }
    }
}
