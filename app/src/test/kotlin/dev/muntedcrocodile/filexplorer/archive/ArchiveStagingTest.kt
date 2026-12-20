// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ArchiveStagingTest {
    @Test fun concurrentCopiesShareOneGenerationAndValidateConsent() = runBlocking {
        val root = TestEnv.init()
        val source = Files.write(root.resolve("source"), ByteArray(1024))
        val remote = Location.Remote("conn", source.toString())
        val request = ArchiveStaging.needed(remote)!!
        val copies = List(4) { async(Dispatchers.IO) { ArchiveStaging.stage(request) } }.awaitAll()
        assertEquals(1, copies.distinct().size)
        assertEquals(1024L, ArchiveStaging.usedBytes())
        ArchiveStaging.init(root.resolve("staging").toFile())
        assertNull(ArchiveStaging.needed(remote))
        Files.write(source, ByteArray(2048))
        assertTrue(runCatching { ArchiveStaging.stage(request) }.exceptionOrNull() is FsException)
        val next = ArchiveStaging.stage(ArchiveStaging.needed(remote)!!)
        assertNotEquals(copies.first(), next)
        ArchiveStaging.clear()
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun quotaAndClearDuringCopy() = runBlocking {
        val root = TestEnv.init()
        val source = Files.write(root.resolve("source"), ByteArray(1024))
        val request = ArchiveStaging.needed(Location.Remote("conn", source.toString()))!!
        val previous = ArchiveStaging.budgetBytes
        try {
            ArchiveStaging.budgetBytes = 1023
            assertTrue(runCatching { ArchiveStaging.stage(request) }.exceptionOrNull() is FsException)
            assertTrue(runCatching { ArchiveStaging.spool(ByteArray(1024).inputStream()) {} }.exceptionOrNull() is FsException)
            ArchiveStaging.budgetBytes = 2048
            assertTrue(runCatching { ArchiveStaging.stage(request) { _, _ -> ArchiveStaging.clear() } }.exceptionOrNull() is FsException)
            val first = ArchiveStaging.spool(ByteArray(1024).inputStream()) {}
            val second = ArchiveStaging.spool(ByteArray(1024).inputStream()) {}
            assertNotEquals(first, second)
            assertTrue(runCatching { ArchiveStaging.stage(request) }.exceptionOrNull() is FsException)
            ArchiveStaging.discard(first)
            ArchiveStaging.discard(second)
            assertEquals(0L, ArchiveStaging.usedBytes())
            assertTrue(root.resolve("staging").toFile().list()!!.isEmpty())
        } finally {
            ArchiveStaging.budgetBytes = previous
        }
    }
}
