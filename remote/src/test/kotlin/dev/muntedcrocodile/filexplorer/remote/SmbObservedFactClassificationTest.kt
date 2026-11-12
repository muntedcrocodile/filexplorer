package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.InvocationTargetException
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes

/** Actual private-file facts through the ACTUAL owned c.io mapper, no connect/server proof.
 * Reflection accesses only our project-private classifier, not a platform/protocol API.
 */
class SmbObservedFactClassificationTest {
    @Test fun changedOriginalFailureSurvivesActualConnectionIoWithoutRefreshingFacts() = runBlocking {
        val path = Files.createTempFile("smb-original-facts", ".private")
        val endpoint = RemoteEndpoint(EndpointId("fact-classifier-only"), RemoteProtocol.SMB3, "example.invalid", 445, "files")
        val profile = SmbProfile(endpoint, SmbCredentials { error("No network/credentials permitted") })
        val backend = SmbStorageBackend(listOf(profile))
        val location = Location.Remote(endpoint, AbsolutePath("/original"))
        fun actualEntry(): DirectoryEntry {
            val a = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val size = Metadata.Reported(a.size()); val time = Metadata.Reported(a.lastModifiedTime().toInstant())
            return DirectoryEntry(location, "original", EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE), sizeBytes = size, modified = time),
                ObjectEvidence(null, null, size, time))
        }
        val method = SmbStorageBackend::class.java.getDeclaredMethod("smbObservedCheck", DirectoryEntry::class.java, ObservedPathSource::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        try {
            Files.write(path, byteArrayOf(1, 2, 3)); val original = actualEntry()
            val source = ObservedPathSource(location, PathObservation.from(original), ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
            Files.write(path, ByteArray(11) { 7 }); val changed = actualEntry()
            for (afterRead in listOf(false, true)) {
                val expected = observedPathMismatch(changed, source, afterRead)!!
                val held = SmbOwnedCustody(); val actual = SmbConnection.owned(profile, {}, held)
                try {
                    try {
                        actual.io { try { method.invoke(backend, changed, source, afterRead) } catch (wrapped: InvocationTargetException) { throw wrapped.targetException } }
                        fail("Changed facts cannot succeed")
                    } catch (error: SmbIoException) { assertEquals(FailureCode.CHANGED, error.failure.code); assertEquals(expected, error.failure) }
                    assertEquals(PathObservation.from(original), source.expected)
                } finally { retireSmb(actual); assertEquals(0, held.size()) }
            }
        } finally { backend.close(); Files.delete(path) }
    }
}
