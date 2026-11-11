package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class RuntimeObservedAdapterTest {
    @Test fun typedStrictCreateUsesActualFixtureWhileOtherInterpretationsRefuseBeforeEffect() = runBlocking {
        val root = Files.createTempDirectory("runtime-typed-create-")
        try {
            val disk = RuntimeObservedDiskBackend(root)
            val port: StorageBackend = disk
            val chosen = disk.entry(disk.location(root)).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
            val captured = mutableListOf<ObservedPathOutput>()
            for (kind in ObservedPathInterpretation.entries.filter { it != ObservedPathInterpretation.REPORTED_REGULAR_FILE }) {
                val refused = port.createFileObserved(chosen, "new", "operation", 64, false, kind) { captured += it }
                assertEquals(FailureCode.UNSUPPORTED, (refused as Outcome.Failed).failure.code)
            }
            assertEquals(0, disk.createCalls)
            assertTrue(captured.isEmpty())
            assertTrue(Files.list(root).use { it.findAny().isEmpty })
            val result = port.createFileObserved(chosen, "raw%+\nβ", "operation", 64, false,
                ObservedPathInterpretation.REPORTED_REGULAR_FILE) { captured += it }
            assertTrue(result is Outcome.Success)
            assertEquals(1, disk.createCalls)
            assertEquals(0, disk.writerOpens)
            assertTrue(captured.isNotEmpty())
            assertTrue(captured.all { it.backendId == disk.id && it.operationId == "operation" &&
                it.interpretation == ObservedPathInterpretation.REPORTED_REGULAR_FILE && it.location == disk.location(root.resolve("raw%+\nβ")) })
            assertEquals(0L, Files.size(root.resolve("raw%+\nβ")))
            assertFalse(ObservedPathVerb.CREATE_FILE_STREAM in port.observedPathCapabilities())
        } finally {
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
