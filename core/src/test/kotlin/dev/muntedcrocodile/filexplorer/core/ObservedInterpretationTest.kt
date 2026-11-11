package dev.muntedcrocodile.filexplorer.core

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ObservedInterpretationTest {
    @Test fun strictDefaultsAndExplicitChoicesNeverRewriteSyntheticProvenance() {
        val endpoint = RemoteEndpoint(EndpointId("account"), RemoteProtocol.SMB3, "example.invalid", 445, "chosen")
        val location = Location.Remote(endpoint, AbsolutePath("/raw β"))
        val facts = PathObservation("raw β", ObjectEvidence(null, "original-revision"),
            EntryMetadata(type = Metadata.Synthetic(EntryType.REGULAR_FILE, "Protocol non-directory; POSIX unknown")))
        val strict = ObservedPathSource(location, facts)
        assertEquals(ObservedPathInterpretation.REPORTED_REGULAR_FILE, strict.interpretation)
        val chosen = strict.copy(interpretation = ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
        val caller = mutableListOf(chosen)
        val consent = ObservedPathConsent(caller, null, Instant.EPOCH)
        val request = OperationRequest.Delete(PermanentDeletionConsent(listOf(SourceObject(location, facts.evidence)), Instant.EPOCH), consent)
        val frozen = request.freezeObservedPath(); caller.clear()
        assertEquals(chosen, frozen.observedPathConsent()!!.sources.single())
        assertEquals(facts, chosen.expected); assertTrue(chosen.expected.metadata.type is Metadata.Synthetic)
        assertEquals("original-revision", chosen.expected.evidence.revisionToken)
        assertEquals(ObservedPathInterpretation.REPORTED_REGULAR_FILE, consent.outputInterpretation)
        assertNull(ObservedPathResult(null, null, emptyList()).streamedBodyBytesWritten)
    }
    @Test fun protocolInterpretationsAreExactContextChoicesNotGenericWeakPermission() {
        val smb = Location.Remote(RemoteEndpoint(EndpointId("a"), RemoteProtocol.SMB3, "example.invalid", 445, "one"), AbsolutePath("/name"))
        val dav = Location.Remote(RemoteEndpoint(EndpointId("a"), RemoteProtocol.HTTPS_WEBDAV, "example.invalid", 443), AbsolutePath("/name"))
        assertTrue(ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE.accepts(smb))
        assertFalse(ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE.accepts(dav))
        assertTrue(ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION.accepts(dav))
        assertFalse(ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION.accepts(Location.Local(AbsolutePath("/name"))))
        val sftp = Location.Remote(RemoteEndpoint(EndpointId("a"), RemoteProtocol.SFTP, "example.invalid", 22), AbsolutePath("/name"))
        assertTrue(ObservedPathInterpretation.SFTP_PATH_RESOLUTION.accepts(sftp))
        assertFalse(ObservedPathInterpretation.SFTP_PATH_RESOLUTION.accepts(smb))
        assertFalse(ObservedPathInterpretation.SFTP_PATH_RESOLUTION.accepts(dav))
        assertNull(OperationRequest.Create(smb, "name", CreationKind.EMPTY_FILE).observedPathConsent())
    }
}
