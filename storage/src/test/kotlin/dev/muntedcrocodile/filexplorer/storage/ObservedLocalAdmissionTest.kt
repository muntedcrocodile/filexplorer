package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Pure admission before Android stub IO, NOT Local Os runtime execution. */
class ObservedLocalAdmissionTest {
    private val backend = LocalStorageBackend()
    private val source = ObservedPathSource(Location.Local(AbsolutePath("/guard/file")), PathObservation("file", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.REGULAR_FILE))))
    @Test fun observedOffsetResumeIsRefusedWithoutInventingSourceIdentity() = runBlocking {
        val result = backend.openReadObserved(source, 1)
        assertEquals(FailureCode.UNSUPPORTED, (result as Outcome.Failed).failure.code)
        assertNull(source.expected.evidence.objectToken); assertNull(source.expected.evidence.revisionToken)
    }
    @Test fun malformedLocalUtf16NameRefusesBeforeParentOrMutationIo() = runBlocking {
        val parent = ObservedPathDirectory(Location.Local(AbsolutePath("/guard")), PathObservation("guard", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.DIRECTORY))))
        var retained = false
        val result = backend.createFileObserved(parent, "bad\uD800", "explicit-owned-operation", 100) { retained = true }
        assertEquals(FailureCode.UNSUPPORTED, (result as Outcome.Failed).failure.code); assertFalse(retained)
    }
}
