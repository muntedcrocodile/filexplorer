package dev.muntedcrocodile.filexplorer.search

import android.test.InstrumentationTestCase
import android.system.Os
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import java.io.File

/** Compiled only. Parent owns any later Android execution and acceptance. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class SearchDeviceTest : InstrumentationTestCase() {
    private fun <T> value(result: Outcome<T>): T = when (result) { is Outcome.Success -> result.value; is Outcome.Failed -> error(result.failure.message) }
    fun testRecursiveRawNamesLinkCycleAndUtf16LiteralAcrossBuffers() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir, "search-${System.nanoTime()}").apply { mkdirs() }
        try {
            val directory = File(root, "subdirectory").apply { mkdir() }
            val body = "x".repeat(8190) + "β😀needle"
            val file = File(directory, ".raw\nname.txt").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + body.toByteArray(Charsets.UTF_16LE)) }
            Os.symlink(root.path, File(directory, "cycle").path)
            val service = SearchService(BackendFileWorkspace(BackendRegistry(listOf(LocalStorageBackend()))))
            val matches = mutableListOf<SearchMatch>()
            val result = value(service.search(SearchRequest(Location.Local(AbsolutePath(root.path)), NameQuery.Glob("*.txt"),
                content = LiteralContentQuery("β😀needle"))) { if (it is SearchEvent.Match) matches += it.value })
            assertTrue(result.complete); assertEquals(2, result.listedDirectories)
            assertEquals(Location.Local(AbsolutePath(file.path)), matches.single().entry.location)
            assertEquals(".raw\nname.txt", matches.single().entry.rawName)
            assertEquals(8190L, matches.single().content!!.firstUtf16Offset)
            assertTrue(result.observedContentBytes > 0)
        } finally { root.deleteRecursively() }
    }
}
