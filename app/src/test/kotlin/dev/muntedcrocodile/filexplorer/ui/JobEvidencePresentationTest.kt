package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.runtime.*
import org.junit.Assert.*
import org.junit.Test

class JobEvidencePresentationTest {
    @Test fun metadataActionNeverEnablesForActiveFailedIncompleteOrPendingOwner() {
        val issuer = Any()
        val lease = JobCustodyLease(JobCustodyGeneration("test-generation"), issuer)
        val address = ObservedPathCustody(JobId("job"), ItemId("item"), ObservedPathCustodyOperation.COPY,
            "backend", "operation", Location.Local(AbsolutePath("/owned-output")), null)
        val complete = JobOwnerCustodySnapshot(false, true, true, ObservedPathCustodySnapshot(listOf(address), false))
        fun inspection(phase: ApplicationCustodyPhase = ApplicationCustodyPhase.ATTENTION,
            owner: JobOwnerCustodySnapshot? = complete, pending: Int = 0) = ApplicationJobInspection(issuer, lease, phase, owner, pending, null)
        assertTrue(jobCustodyPresentation(inspection()).canAcknowledgeAddressFacts)
        for (unsafe in listOf(
            inspection(phase = ApplicationCustodyPhase.ACTIVE), inspection(phase = ApplicationCustodyPhase.CLOSE_FAILED),
            inspection(owner = null), inspection(pending = 1), inspection(owner = complete.copy(admissionOpen = true)),
            inspection(owner = complete.copy(quiescent = false)), inspection(owner = complete.copy(journalCloseConfirmed = false)),
            inspection(owner = complete.copy(unconfirmed = complete.unconfirmed.copy(truncated = true))),
            inspection(owner = complete.copy(unconfirmed = ObservedPathCustodySnapshot(emptyList(), false)))
        )) assertFalse(jobCustodyPresentation(unsafe).canAcknowledgeAddressFacts)
        assertTrue(jobCustodyPresentation(inspection()).summary.contains("no file repair, retry, deletion or durability authority"))
        assertTrue(jobCustodyPresentation(inspection(phase = ApplicationCustodyPhase.CLOSE_FAILED)).summary.contains("cannot release or repair"))
    }
    @Test fun observedDigestDisplayKeepsNonSnapshotAndUnknownDurabilityLabels() {
        val source = ObservedObject(Location.Local(AbsolutePath("/line\nname")), ObjectEvidence(null, null, unknown(), unknown()))
        val digest = Digest(ChecksumAlgorithm.SHA256, "a".repeat(64))
        val result = ObservedPathResult(null, null, listOf(ObservedPathCheck.DESTINATION_SHA256_READ_BACK),
            VerificationReceipt(source, digest, 5), observedReadBytes = 10)
        val text = observedJobResultText(result)
        assertTrue(text.contains("OBSERVED_PATH · NON-SNAPSHOT · durability NOT_CONFIRMED"))
        assertTrue(text.contains("10 B; not wire/provider cost"))
        assertTrue(text.contains("Stream/read-back SHA256: ${digest.hex}"))
        assertTrue(text.contains("/line\\nname"))
        assertTrue(text.contains("does not establish an immutable source version or confirmed durability"))
        assertFalse(text.contains("request-body sink writes")) // unavailable is not zero
        val streamed = observedJobResultText(result.copy(streamedBodyBytesWritten = 5))
        assertTrue(streamed.contains("Completed request-body sink writes: 5 B; not server persistence or wire overhead"))
    }
}
