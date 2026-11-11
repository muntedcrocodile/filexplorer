package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Executes production JNI/renameat2 on actual Linux names/inodes/bytes. Not Android Os/PFD proof. */
internal object NativeRenameHostSupport {
    init { System.loadLibrary("filexplorer_storage_noreplace") }
    external fun open0(path: ByteArray): Int
    external fun close0(fd: Int): Int
    external fun sync0(fd: Int): Int
    external fun classification0(index: Int): Int
    external fun unlinkClassification0(index: Int): Int
}
class NativeRenameHostTest {
    private class Directory(val path: Path) : AutoCloseable {
        val fd = NativeRenameHostSupport.open0(path.toString().toByteArray(Charsets.UTF_8)).also { check(it >= 0) }
        val token = token(path)
        fun validate() { if (token(path) != token || token(Paths.get("/proc/self/fd/$fd"), follow = true) != token) fail(FailureCode.CHANGED, "Held directory lineage changed") }
        fun sync() { check(NativeRenameHostSupport.sync0(fd) == 0) }
        override fun close() { check(NativeRenameHostSupport.close0(fd) == 0) }
    }
    companion object {
        private fun token(path: Path, follow: Boolean = false): String = Files.readAttributes(path, BasicFileAttributes::class.java,
            *if (follow) emptyArray() else arrayOf(LinkOption.NOFOLLOW_LINKS)).fileKey().toString()
        private fun evidence(path: Path) = ObjectEvidence(token(path), "${Files.getAttribute(path, "unix:ctime", LinkOption.NOFOLLOW_LINKS)}:${Files.size(path)}:${Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)}")
    }
    private fun fixture(block: (Path, Directory, Directory) -> Unit) {
        val root = Files.createTempDirectory("rename-native-")
        try {
            Directory(Files.createDirectory(root.resolve("from"))).use { from ->
                Directory(Files.createDirectory(root.resolve("to"))).use { to -> block(root, from, to) }
            }
        } finally { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    private fun failure(expected: FailureCode, action: () -> Unit) {
        try { action(); fail("Expected $expected") } catch (e: StorageFailure) { assertEquals(expected, e.failure.code) }
    }
    @Test fun movesActualBytesUnicodeAndPreservesBorrowedDescriptors() = fixture { _, from, to ->
        val name = "raw \nβ🙂"; val source = Files.write(from.path.resolve(name), byteArrayOf(0, 1, -1, 10)); val key = token(source)
        NativeNoReplace.rename(from.fd, name, to.fd, name)
        assertFalse(Files.exists(source)); assertEquals(key, token(to.path.resolve(name))); assertArrayEquals(byteArrayOf(0, 1, -1, 10), Files.readAllBytes(to.path.resolve(name)))
        // Both owner descriptors remain live after native success and failure.
        from.sync(); to.sync()
        val second = Files.writeString(from.path.resolve("second"), "retain")
        failure(FailureCode.CONFLICT) { NativeNoReplace.rename(from.fd, "second", to.fd, name) }
        from.sync(); to.sync(); assertEquals("retain", Files.readString(second))
    }
    @Test fun realDestinationArrivalAtCallBoundaryNeverOverwritesFilesDirectoriesOrSymlinks() = fixture { _, from, to ->
        val source = Files.writeString(from.path.resolve("source"), "original")
        for (kind in 0..2) {
            val destination = to.path.resolve("arrival-$kind"); assertFalse(Files.exists(destination, LinkOption.NOFOLLOW_LINKS))
            // Arrives AFTER the caller's absence observation, immediately before the syscall.
            when (kind) { 0 -> Files.writeString(destination, "arrival"); 1 -> Files.createDirectory(destination); else -> Files.createSymbolicLink(destination, Paths.get("absent-target")) }
            val key = token(destination)
            failure(FailureCode.CONFLICT) { NativeNoReplace.rename(from.fd, "source", to.fd, "arrival-$kind") }
            assertEquals(key, token(destination)); assertEquals("original", Files.readString(source))
        }
    }
    @Test fun competingActualRenamesAdmitOneWholeFileWithoutClobber() = fixture { _, from, to ->
        Files.writeString(from.path.resolve("a"), "A"); Files.writeString(from.path.resolve("b"), "B")
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = listOf("a", "b").map { name -> pool.submit<FailureCode?> {
                try { NativeNoReplace.rename(from.fd, name, to.fd, "winner"); null } catch (e: StorageFailure) { e.failure.code }
            } }.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it == null }); assertEquals(1, results.count { it == FailureCode.CONFLICT })
            assertEquals(1, listOf("a", "b").count { Files.exists(from.path.resolve(it)) })
            assertTrue(Files.readString(to.path.resolve("winner")) in listOf("A", "B"))
        } finally { pool.shutdownNow() }
    }
    @Test fun noReplaceActsOnDirectoryAndRawSymlinkAndNeverFollowsTarget() = fixture { root, from, to ->
        val outside = Files.writeString(root.resolve("outside"), "outside")
        val dir = Files.createDirectory(from.path.resolve("tree")); Files.writeString(dir.resolve("child"), "child")
        NativeNoReplace.rename(from.fd, "tree", to.fd, "new-tree")
        assertEquals("child", Files.readString(to.path.resolve("new-tree/child"))); assertFalse(Files.exists(dir))
        Files.createSymbolicLink(from.path.resolve("link"), Paths.get("../outside"))
        NativeNoReplace.rename(from.fd, "link", to.fd, "new-link")
        assertEquals(Paths.get("../outside"), Files.readSymbolicLink(to.path.resolve("new-link")))
        assertEquals("outside", Files.readString(outside))
    }
    @Test fun actualHeldDirectoryPersistsAcrossRelocationButLineageMustRejectAcknowledgement() = fixture { root, from, to ->
        Files.writeString(from.path.resolve("source"), "pinned bytes")
        val relocated = root.resolve("relocated"); Files.move(to.path, relocated); Files.createDirectory(to.path)
        // Native semantics intentionally follow held fd. Production validates original lineage
        // BEFORE effect (CHANGED), and AGAIN after effect (AMBIGUOUS), rather than adopt new path.
        failure(FailureCode.CHANGED) { to.validate() }
        NativeNoReplace.rename(from.fd, "source", to.fd, "output")
        assertEquals("pinned bytes", Files.readString(relocated.resolve("output"))); assertFalse(Files.exists(to.path.resolve("output")))
        failure(FailureCode.CHANGED) { to.validate() }; from.sync(); to.sync()
    }
    @Test fun sourceReplacementAtSyscallBoundaryIsDetectableAfterEffectAndNeverConditional() = fixture { _, from, to ->
        val path = Files.writeString(from.path.resolve("source"), "original"); val expected = evidence(path)
        assertEquals(expected, evidence(path)) // last CHECKED source evidence observation
        Files.move(path, from.path.resolve("original-retained")); Files.writeString(path, "new occupant")
        NativeNoReplace.rename(from.fd, "source", to.fd, "result")
        val observed = evidence(to.path.resolve("result"))
        assertNotEquals(expected.objectToken, observed.objectToken)
        assertEquals("original", Files.readString(from.path.resolve("original-retained")))
        assertEquals("new occupant", Files.readString(to.path.resolve("result")))
        // Raw syscall cannot compare expected source inode/version. Backend must return
        // AMBIGUOUS; it must NOT claim that the syscall selected the original conditional object.
    }
    @Test fun aliasNameConflictAndStrictStringConversionNeverBecomeSuccessfulNoops() = fixture { _, from, to ->
        val source = Files.writeString(from.path.resolve("source"), "retain")
        Files.createLink(to.path.resolve("alias"), source)
        failure(FailureCode.CONFLICT) { NativeNoReplace.rename(from.fd, "source", to.fd, "alias") }
        failure(FailureCode.CONFLICT) { NativeNoReplace.rename(from.fd, "source", from.fd, "source") }
        failure(FailureCode.UNSUPPORTED) { NativeNoReplace.rename(from.fd, "source", to.fd, "bad\uD800") }
        for (name in listOf("", ".", "..", "bad/name", "bad\u0000name")) failure(FailureCode.INVALID_INPUT) { NativeNoReplace.rename(from.fd, "source", to.fd, name) }
        failure(FailureCode.CHANGED) { NativeNoReplace.rename(from.fd, "missing", to.fd, "new") }
        assertEquals("retain", Files.readString(source)); from.sync(); to.sync()
    }
    @Test fun unsupportedClassificationNeverTreatsInterruptedOrUnexpectedNativeResultsAsSafeReplay() {
        // Pure errno classification test, not a fabricated IO/unsupported-kernel success claim.
        for (i in 0..3) assertEquals(2, NativeRenameHostSupport.classification0(i))
        for (i in 4..8) assertEquals(6, NativeRenameHostSupport.classification0(i))
    }

    @Test fun actualLocalBackendConditionalAdmissionRefusesBeforeAnyAndroidOrNativeIo() = fixture { _, from, to ->
        val file = Files.writeString(from.path.resolve("source"), "strict source")
        val source = SourceObject(Location.Local(AbsolutePath(file.toString())), evidence(file))
        val parent = Location.Local(AbsolutePath(to.path.toString()))
        val backend = LocalStorageBackend()
        kotlinx.coroutines.runBlocking {
            val binding = DirectoryBinding(DirectoryIdentity(parent, to.token))
            val cleanup = backend.cleanupPublishedStage(StagedObject(backend.id, "guard", source.location, source.expected), source.expected,
                source, binding, MutationGuarantee.CONDITIONAL)
            assertEquals(FailureCode.UNSUPPORTED, (cleanup as Outcome.Failed).failure.code)
            val bound = backend.rename(source, binding, "not-created", DestinationExpectation.Absent, MutationGuarantee.CONDITIONAL)
            val legacy = backend.rename(source, parent, "not-created", DestinationExpectation.Absent, MutationGuarantee.CONDITIONAL)
            assertEquals(FailureCode.UNSUPPORTED, (bound as Outcome.Failed).failure.code)
            assertEquals(FailureCode.UNSUPPORTED, (legacy as Outcome.Failed).failure.code)
        }
        assertEquals("strict source", Files.readString(file)); assertFalse(Files.exists(to.path.resolve("not-created")))
    }

    @Test fun aliasUnlinkDropsExactlyOneRealLinkAndKeepsBorrowedFdAndTargetBytes() = fixture { _, from, _ ->
        val published = Files.writeString(from.path.resolve("published"), "immutable published bytes")
        val alias = Files.createLink(from.path.resolve("stage β🙂"), published)
        val before = evidence(published); assertEquals(2, Files.getAttribute(published, "unix:nlink"))
        NativeNoReplace.unlinkAlias(from.fd, alias.fileName.toString())
        from.sync(); java.nio.channels.FileChannel.open(published, StandardOpenOption.READ).use { it.force(true) }
        assertFalse(Files.exists(alias)); assertEquals(1, Files.getAttribute(published, "unix:nlink"))
        assertEquals(before.objectToken, evidence(published).objectToken); assertNotEquals(before.revisionToken, evidence(published).revisionToken)
        assertEquals("immutable published bytes", Files.readString(published)); from.sync()
    }
    @Test fun aliasUnlinkCannotRmdirDirectoryArrivingAfterTheLastFileObservation() = fixture { _, from, _ ->
        val published = Files.writeString(from.path.resolve("published"), "retained")
        val alias = Files.createLink(from.path.resolve("alias"), published)
        val expected = evidence(alias)
        Files.move(alias, from.path.resolve("retained-alias")); Files.createDirectory(alias)
        failure(FailureCode.AMBIGUOUS_OUTCOME) { NativeNoReplace.unlinkAlias(from.fd, "alias") }
        assertTrue(Files.isDirectory(alias)); assertEquals("retained", Files.readString(published))
        assertEquals(expected.objectToken, evidence(from.path.resolve("retained-alias")).objectToken)
    }
    @Test fun aliasUnlinkOfRacedSymlinkNeverFollowsOutsideAndCannotAcknowledgeExpectedLinkDelta() = fixture { root, from, _ ->
        val outside = Files.writeString(root.resolve("outside"), "outside bytes stay")
        val published = Files.writeString(from.path.resolve("published"), "published")
        val alias = Files.createLink(from.path.resolve("alias"), published)
        val before = Files.getAttribute(published, "unix:nlink")
        Files.move(alias, from.path.resolve("retained-alias")); Files.createSymbolicLink(alias, outside)
        NativeNoReplace.unlinkAlias(from.fd, "alias")
        assertFalse(Files.exists(alias, LinkOption.NOFOLLOW_LINKS))
        assertEquals(before, Files.getAttribute(published, "unix:nlink")) // Local backend must reject this missing -1 transition.
        assertEquals("outside bytes stay", Files.readString(outside)); assertEquals("published", Files.readString(published))
    }

    @Test fun unlinkClassificationDoesNotReuseRenameFlagOrCrossDeviceUnsupportedCases() {
        for (i in 0..1) assertEquals(2, NativeRenameHostSupport.unlinkClassification0(i))
        for (i in 2..7) assertEquals(6, NativeRenameHostSupport.unlinkClassification0(i))
    }

    @Test fun racedParentRelocationUnlinksOnlyHeldNamespaceButCannotAcknowledgeOriginalLineage() = fixture { root, from, _ ->
        val published = Files.writeString(from.path.resolve("published"), "held published bytes")
        Files.createLink(from.path.resolve("alias"), published)
        from.validate() // last checked lineage before the syscall
        val relocated = root.resolve("relocated-alias-parent")
        Files.move(from.path, relocated); Files.createDirectory(from.path)
        val replacement = Files.writeString(from.path.resolve("alias"), "new pathname occupant")
        NativeNoReplace.unlinkAlias(from.fd, "alias"); from.sync()
        assertFalse(Files.exists(relocated.resolve("alias")))
        assertEquals(1, Files.getAttribute(relocated.resolve("published"), "unix:nlink"))
        assertEquals("held published bytes", Files.readString(relocated.resolve("published")))
        assertEquals("new pathname occupant", Files.readString(replacement))
        failure(FailureCode.CHANGED) { from.validate() } // post-effect failure => AMBIGUOUS in backend, never success.
    }

    @Test fun cleanupRejectsMissingCurrentAliasOrPublicationRevisionBeforeAnyPlatformIo() = kotlinx.coroutines.runBlocking {
        val backend = LocalStorageBackend()
        val stage = StagedObject(backend.id, "valid-owned-stage", Location.Local(AbsolutePath("/guard/stage")), ObjectEvidence("original-inode", "creation-revision"))
        val parent = DirectoryBinding(DirectoryIdentity(Location.Local(AbsolutePath("/guard")), "original-parent"))
        val good = ObjectEvidence("original-inode", "current-after-link")
        val missingRevision = good.copy(revisionToken = null)
        val cases = listOf(missingRevision to good, good to missingRevision, missingRevision to missingRevision,
            good.copy(objectToken = null) to good, good to good.copy(objectToken = null))
        for ((alias, publication) in cases) {
            val result = backend.cleanupPublishedStage(stage, alias, SourceObject(Location.Local(AbsolutePath("/guard/published")), publication), parent, MutationGuarantee.CHECKED)
            assertEquals(FailureCode.UNSUPPORTED, (result as Outcome.Failed).failure.code)
            assertTrue(result.failure.message.contains("Strong current alias"))
        }
        val conditional = backend.cleanupPublishedStage(stage, missingRevision, SourceObject(Location.Local(AbsolutePath("/guard/published")), missingRevision), parent, MutationGuarantee.CONDITIONAL)
        assertEquals(FailureCode.UNSUPPORTED, (conditional as Outcome.Failed).failure.code)
        assertTrue(conditional.failure.message.contains("Source identity/version"))
    }

}
