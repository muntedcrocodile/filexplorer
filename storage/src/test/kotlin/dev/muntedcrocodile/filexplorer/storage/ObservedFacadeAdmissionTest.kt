package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ObservedFacadeAdmissionTest {
    @Test fun oversizedObservedConsentReturnsFailureBeforeCallingTheQueue() = runBlocking {
        val location = Location.Local(AbsolutePath("/chosen"))
        val evidence = ObjectEvidence(null, null)
        val observation = PathObservation("chosen", evidence, EntryMetadata())
        val selected = ObservedPathSource(location, observation)
        val request = OperationRequest.Copy(listOf(SourceObject(location, evidence)), location,
            observedPath = ObservedPathConsent(listOf(selected, selected), null, Instant.EPOCH, ObservedPathLimits(maxFiles = 1)))
        val queue = object : JobControlPort by UnavailableJobs {
            override suspend fun submit(request: OperationRequest): Outcome<JobId> = error("Invalid request reached the queue")
        }
        val actual = BackendFileWorkspace(BackendRegistry(emptyList()), queue).submit(request)
        assertTrue(actual is Outcome.Failed)
        assertEquals(FailureCode.INVALID_INPUT, (actual as Outcome.Failed).failure.code)
    }
}
