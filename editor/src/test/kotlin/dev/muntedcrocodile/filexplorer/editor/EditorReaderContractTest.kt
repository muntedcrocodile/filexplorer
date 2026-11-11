package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class EditorReaderContractTest {
    private fun <T> Outcome<T>.ok(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failed -> error("Fixture failed: ${failure.code}")
    }
    private suspend fun scenario(bound: Boolean, invalid: (Int) -> Int) {
        val root = Files.createTempDirectory("editor-reader-contract-")
        val disk = DiskBackend()
        val base = BackendFileWorkspace(BackendRegistry(listOf(disk)))
        val bytes = "actual source café\r\n".toByteArray()
        val path = Files.write(root.resolve("input"), bytes)
        val source = base.inspect(disk.location(path)).ok().let { SourceObject(it.location, it.evidence) }
        var reads = 0
        var closes = 0
        var injected = true
        var passed: ObjectEvidence? = null
        val files = object : FileWorkspace by base {
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
                passed = expected
                val reader = base.openRead(location, expected, offsetBytes).ok()
                return Outcome.Success(object : ContentReader {
                    override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        reads++
                        assertTrue(length in 1..65)
                        return if (injected) invalid(length) else reader.read(buffer, offset, length)
                    }
                    override fun close() { closes++; reader.close() }
                })
            }
        }
        val editor = EditorService(files, FileDraftStore(root.resolve("drafts")), EditorLimits(editingBytes = 64))
        try {
            val result = if (bound) editor.open(source) else editor.open(source.location)
            assertTrue("Malformed count must not create an editable draft or oversized viewer", result is Outcome.Failed)
            assertEquals(FailureCode.IO, (result as Outcome.Failed).failure.code)
            assertEquals(1, reads)
            assertEquals(1, closes)
            assertEquals(source.expected, passed)
            assertTrue(editor.drafts().ok().isEmpty())
            assertArrayEquals(bytes, Files.readAllBytes(path))
            // Reader contract failure does not poison an otherwise healthy private store.
            injected = false
            val opened = editor.open(source).ok() as OpenedDocument.Editable
            assertEquals(String(bytes, Charsets.UTF_8), editor.snapshot(opened.id).ok().text)
            assertEquals(listOf(opened.id), editor.drafts().ok())
        } finally {
            editor.close()
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
    @Test fun selectedSourceReadRejectsInvalidCountsBeforeDraftCommit() = runBlocking {
        for (bad in listOf<(Int) -> Int>({ -2 }, { 0 }, { it + 1 }, { Int.MAX_VALUE })) scenario(true, bad)
    }
    @Test fun legacyLocationReadRejectsInvalidCountsBeforeDraftCommit() = runBlocking {
        for (bad in listOf<(Int) -> Int>({ -2 }, { 0 }, { it + 1 }, { Int.MAX_VALUE })) scenario(false, bad)
    }
}
