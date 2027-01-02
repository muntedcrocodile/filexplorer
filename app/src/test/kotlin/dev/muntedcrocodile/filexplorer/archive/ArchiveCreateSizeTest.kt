// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

/** A source whose stream does not match its reported size must not become a finished archive. */
class ArchiveCreateSizeTest {
    private val root = TestEnv.init()
    private val out = Files.createDirectory(root.resolve("out"))

    /** Archives a file that reports [reported] bytes and returns [actual], and gives the failure. */
    private fun create(reported: Long?, actual: Int, encrypted: Boolean, format: ArchiveFormat = ArchiveFormat.ZIP): Throwable? = runBlocking {
        val file = Files.write(root.resolve("source"), ByteArray(actual) { 1 })
        val source = Location.Remote(UUID.randomUUID().toString(), file.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == source
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location).copy(size = reported)
        })
        val ref = if (encrypted) ArchivePasswords.remember("pw".toCharArray()) else null
        val spec = CreateJob.spec(listOf(source), out.loc(), "a" + format.extension, format, ref)
        try {
            runCatching { CreateJob.run(spec, FakeJobContext()) }.exceptionOrNull()
        } finally {
            CreateJob.onTerminal(spec)
        }
    }

    private fun refused(reported: Long, actual: Int, encrypted: Boolean, message: String, format: ArchiveFormat = ArchiveFormat.ZIP) {
        val failure = create(reported, actual, encrypted, format)
        assertTrue("expected a failure, got $failure", failure is FsException)
        assertEquals("source $message while it was being archived", (failure as FsException).userMessage)
        assertEquals("nothing is published or left behind", emptyList<String>(), out.toFile().list()!!.toList())
    }

    @Test fun plainZipRefusesAShortSource() = refused(10, 5, encrypted = false, message = "became shorter")
    @Test fun encryptedZipRefusesAShortSource() = refused(10, 5, encrypted = true, message = "became shorter")
    @Test fun plainZipRefusesASourceThatGrew() = refused(10, 20, encrypted = false, message = "grew")
    @Test fun encryptedZipRefusesASourceThatGrew() = refused(10, 20, encrypted = true, message = "grew")

    @Test fun tarRefusesAShortSource() = refused(10, 5, encrypted = false, message = "became shorter", format = ArchiveFormat.TAR)
    @Test fun tarRefusesASourceThatGrew() = refused(10, 20, encrypted = false, message = "grew", format = ArchiveFormat.TAR)

    @Test fun zipAcceptsMatchingAndUnknownSizes() {
        for (encrypted in listOf(false, true)) for (reported in listOf(10L, null)) {
            assertNull(create(reported, 10, encrypted))
            Files.delete(out.resolve("a.zip"))
        }
    }
}
