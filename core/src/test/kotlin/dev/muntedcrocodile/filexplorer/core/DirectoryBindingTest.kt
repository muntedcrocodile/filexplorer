package dev.muntedcrocodile.filexplorer.core

import org.junit.Assert.*
import org.junit.Test

class DirectoryBindingTest {
    private fun local(path: String, token: String) = DirectoryIdentity(Location.Local(AbsolutePath(path)), token)
    @Test fun finalParentRetainsExactBackendSpellingWithoutUsingRevision() {
        val a = local("/chosen//spelling", "directory-1")
        val child = local("/chosen//spelling/child", "directory-2")
        assertEquals(a, DirectoryBinding(a).parent)
        assertEquals(child, DirectoryBinding(a, listOf(child)).parent)
    }
    @Test fun cyclesDuplicateLocationsCrossContextsAndExcessChainsAreRejected() {
        val a = local("/a", "one")
        for (chain in listOf(listOf(a), listOf(local("/b", "one")), listOf(local("/a", "different")),
            listOf(DirectoryIdentity(Location.Document("content://p/document/x", "content://p/tree/g"), "document")))) {
            assertTrue(runCatching { DirectoryBinding(a, chain) }.isFailure)
        }
        assertTrue(runCatching { DirectoryBinding(a, (1..257).map { local("/a/$it", "token-$it") }) }.isFailure)
    }
    @Test fun serverAccountShareAndGrantBoundariesRemainExact() {
        val endpoint = RemoteEndpoint(EndpointId("account"), RemoteProtocol.SFTP, "example.invalid", 22)
        val a = DirectoryIdentity(Location.Remote(endpoint, AbsolutePath("/chosen")), "one")
        val otherAccount = DirectoryIdentity(Location.Remote(endpoint.copy(id = EndpointId("other")), AbsolutePath("/chosen/child")), "two")
        assertTrue(runCatching { DirectoryBinding(a, listOf(otherAccount)) }.isFailure)
        val grant = DirectoryIdentity(Location.Document("content://p/document/a", "content://p/tree/g"), "one")
        val otherGrant = DirectoryIdentity(Location.Document("content://p/document/b", "content://p/tree/other"), "two")
        assertTrue(runCatching { DirectoryBinding(grant, listOf(otherGrant)) }.isFailure)
    }
    @Test fun recursiveConsentNullIsNotWildcardAndEmptyMembershipIsInvalid() {
        val root = SourceObject(Location.Local(AbsolutePath("/tree")), ObjectEvidence("directory", "revision"))
        val ordinary = PermanentDeletionConsent(listOf(root), java.time.Instant.EPOCH)
        assertNull(ordinary.recursiveScope)
        assertTrue(runCatching { PermanentDeletionConsent(listOf(root), java.time.Instant.EPOCH, emptyList()) }.isFailure)
        assertEquals(listOf(root), PermanentDeletionConsent(listOf(root), java.time.Instant.EPOCH, listOf(root)).recursiveScope)
    }

}
