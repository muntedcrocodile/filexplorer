// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.TransferTestFs
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Files

/** ADR-0013: a published document is flushed before the stage and the source it was copied from are deleted. */
class DocumentFlushTest {
    private val root = TestEnv.init()
    private val dir = Location.Document("content://test/tree/${root.fileName}", "folder")
    private val source = root.resolve("name")
    private fun doc(name: String) = dir.copy(documentId = "folder/$name")

    @After fun cleanup() { root.toFile().deleteRecursively() }

    /** Records what each document's stream was asked to do. [errno] answers the fsync of a named document. */
    private inner class Provider(private val errno: (String) -> Int = { 0 }) : FileSystem {
        val bytes = mutableMapOf<Location, ByteArray>()
        val log = mutableListOf<String>()
        var unsupported = 0

        private fun label(location: Location) = if (location.name.startsWith(".fx-stage-")) "stage" else location.name

        override fun handles(location: Location) = location is Location.Document && location.treeUri == dir.treeUri
        override fun parent(location: Location) = if (location == dir) null else dir
        override fun list(dir: Location) = Listing(bytes.keys.map(::stat))
        override fun child(dir: Location, name: String): Location =
            doc(name).takeIf { it in bytes } ?: throw FsException(FsError.NOT_FOUND, name)
        override fun stat(location: Location): Entry {
            if (location == dir) return Entry(dir, "folder", EntryType.DIRECTORY, synthetic = setOf("writable"))
            val data = bytes[location] ?: throw FsException(FsError.NOT_FOUND, "missing")
            return Entry(location, location.name, EntryType.FILE, data.size.toLong(), synthetic = setOf("deletable"))
        }
        override fun capabilities(location: Location) = documentCapabilities(stat(location))
        override fun createFile(dir: Location, name: String): Location {
            if (doc(name) in bytes) throw FsException(FsError.EXISTS, name)
            return doc(name).also { bytes[it] = ByteArray(0) }
        }
        override fun createDirectory(dir: Location, name: String) = error("unused")
        override fun rename(location: Location, newName: String) = error("unused")
        override fun openInput(location: Location, offset: Long) = bytes.getValue(location).inputStream()
        private fun raw(location: Location): OutputStream = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                log.add("write ${label(location)}")
                super.write(b, off, len)
                bytes[location] = toByteArray()
            }
            override fun close() { log.add("close ${label(location)}") }
        }
        // As in DocumentFileSystem: only the stage is written without a flush.
        override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? {
            raw(location).use(write)
            return null
        }
        override fun openOutput(location: Location) = documentOutput(raw(location), fsync = {
            log.add("fsync ${label(location)}")
            errno(label(location))
        }, onUnsupported = { unsupported++ })
        override fun delete(location: Location) {
            log.add("delete ${label(location)}")
            bytes.remove(location)
        }
    }

    private fun move(provider: Provider): FakeJobContext {
        FileSystems.register(provider)
        FileSystems.register(object : TransferTestFs(root) {
            override fun delete(location: Location) {
                provider.log.add("delete source")
                JavaIoFileSystem.delete(location)
            }
        })
        Files.writeString(source, "new content")
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson())).put("dest", dir.toJson())
            .put("move", true)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec, job) }
        return job
    }

    @Test fun moveFlushesTheCopyBeforeTheStageAndTheSourceAreDeleted() {
        val provider = Provider()
        val job = move(provider)
        assertEquals(job.results.toString(), ItemOutcome.DONE, job.results.single().outcome)
        assertEquals(listOf("write stage", "close stage", "write name", "fsync name", "close name",
            "delete stage", "delete source"), provider.log)
        assertEquals(0, provider.unsupported)
        assertEquals("new content", provider.bytes.getValue(doc("name")).decodeToString())
    }

    @Test fun storageErrorDuringTheFlushKeepsTheSourceAndTheStage() {
        // EIO, EROFS after a file system shut itself down, ENOSPC and EDQUOT.
        for (code in listOf(5, 30, 28, 122)) {
            val provider = Provider { code }
            val job = move(provider)
            assertEquals("$code", ItemOutcome.FAILED, job.results.single().outcome)
            assertEquals("new content", Files.readString(source))
            assertTrue(provider.log.none { it.startsWith("delete") })
            assertEquals("close name", provider.log.last())
            assertEquals(0, provider.unsupported)
        }
    }

    @Test fun providerWithoutFlushSupportStillCompletesAndIsRemembered() {
        // EBADF from a proxy descriptor without onFsync, EINVAL from a pipe, ENOSYS and EOPNOTSUPP.
        for (code in listOf(9, 22, 38, 95)) {
            val provider = Provider { code }
            val job = move(provider)
            assertEquals(job.results.toString(), ItemOutcome.DONE, job.results.single().outcome)
            assertEquals(1, provider.unsupported)
            assertFalse(Files.exists(source))
        }
    }

    @Test fun aFailedFlushExplainsTheStorageProblem() {
        for ((code, failure) in listOf(5 to Failure.STORAGE, 30 to Failure.READ_ONLY, 28 to Failure.FULL,
            122 to Failure.FULL, 999 to Failure.STORAGE)) {
            val output = documentOutput(ByteArrayOutputStream(), { code }, { fail("supported") })
            val error = assertThrows(FsException::class.java) { output.close() }
            assertEquals(failure.text(""), error.userMessage)
        }
    }

    @Test fun closingTwiceFlushesOnce() {
        var flushes = 0
        val output = documentOutput(ByteArrayOutputStream(), { flushes++; 0 }, { fail("supported") })
        output.write(1)
        output.close()
        output.close()
        assertEquals(1, flushes)
    }
}
