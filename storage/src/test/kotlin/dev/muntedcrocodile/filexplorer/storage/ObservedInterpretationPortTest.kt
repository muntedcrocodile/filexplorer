package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ObservedInterpretationPortTest {
    @Test fun newNonStrictAndStreamingDefaultsRefuseBeforeAndroidOrCallbacks() = runBlocking {
        val backend = LocalStorageBackend()
        assertEquals(setOf(ObservedPathVerb.READ, ObservedPathVerb.READ_OWNED, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH,
            ObservedPathVerb.REPLACE_FILE, ObservedPathVerb.RENAME, ObservedPathVerb.DELETE), backend.observedPathCapabilities())
        val location = Location.Remote(RemoteEndpoint(EndpointId("dav"), RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443), AbsolutePath("/root/"))
        val parent = ObservedPathDirectory(location, PathObservation("root", ObjectEvidence(null, null), EntryMetadata(type = Metadata.Reported(EntryType.DIRECTORY))))
        val kind = ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION
        var captures = 0
        val create = backend.createFileObserved(parent, "new", "op", 10, false, kind) { captures++ }
        assertEquals(FailureCode.UNSUPPORTED, (create as Outcome.Failed).failure.code)
        val stream = backend.openCreateObserved(ObservedPathCreateRequest(parent, "new", "op", kind, 10, 100)) { captures++ }
        assertEquals(FailureCode.UNSUPPORTED, (stream as Outcome.Failed).failure.code)
        assertEquals(FailureCode.UNSUPPORTED, (backend.inspectObservedFile(ObservedPathSource(location, parent.expected, kind)) as Outcome.Failed).failure.code)
        val replacement = backend.openReplaceOwnedObserved(ObservedPathReplaceRequest(ObservedPathSource(location, parent.expected, kind), parent, "op", 10, 100)) { captures++ }
        assertEquals(FailureCode.UNSUPPORTED, (replacement as Outcome.Failed).failure.code)
        assertEquals(0, captures)
        assertEquals(setOf(ObservedPathInterpretation.REPORTED_REGULAR_FILE), backend.observedPathInterpretations())
    }
}
