package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** Actual POSIX/JDK failures used by Local directory enumeration; no Android syscall stubs. */
class StorageIoClassificationTest {
    private fun location(path: Path) = Location.Local(AbsolutePath(path.toString()))
    private fun failure(result: Outcome<*>, code: FailureCode, path: Path) {
        assertTrue("Expected failure, never an empty successful listing", result is Outcome.Failed)
        val actual = (result as Outcome.Failed).failure
        assertEquals(code, actual.code)
        assertEquals(location(path), actual.location)
    }
    private fun fixture(block: (Path, Path) -> Unit) {
        val root = Files.createTempDirectory("storage-io-classification-")
        val denied = Files.createDirectory(root.resolve("denied"))
        try {
            Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("---------"))
            block(root, denied)
        } finally {
            Files.setPosixFilePermissions(denied, PosixFilePermissions.fromString("rwx------"))
            Files.deleteIfExists(root.resolve("effect")); Files.delete(denied); Files.delete(root)
        }
    }
    @Test fun unreadableActualDirectoryReportsDenied() = fixture { _, denied -> runBlocking {
        val result = guarded(location(denied)) { Files.newDirectoryStream(denied).use { it.toList() } }
        failure(result, FailureCode.DENIED, denied)
    } }
    @Test fun missingActualDirectoryReportsNotFound() = fixture { root, _ -> runBlocking {
        val missing = root.resolve("missing")
        val result = guarded(location(missing)) { Files.newDirectoryStream(missing).use { it.toList() } }
        failure(result, FailureCode.NOT_FOUND, missing)
    } }
    @Test fun failedObservationAfterActualEffectRetainsAmbiguousOutcome() = fixture { root, denied -> runBlocking {
        for (target in listOf(denied, root.resolve("missing"))) {
            val result = guarded(location(target), mutation = true) {
                Files.writeString(root.resolve("effect"), "already changed")
                Files.newDirectoryStream(target).use { it.toList() }
            }
            failure(result, FailureCode.AMBIGUOUS_OUTCOME, target)
            assertEquals("already changed", Files.readString(root.resolve("effect")))
        }
    } }
}
