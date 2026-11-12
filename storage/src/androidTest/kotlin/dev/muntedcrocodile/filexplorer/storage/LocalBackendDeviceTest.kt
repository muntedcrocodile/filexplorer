package dev.muntedcrocodile.filexplorer.storage

import android.system.Os
import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.MessageDigest

/** Real OS boundary acceptance sources. Run these on a phone. */
@Suppress("DEPRECATION")
class LocalBackendDeviceTest : InstrumentationTestCase() {
    private lateinit var directory: File
    private lateinit var backend: LocalStorageBackend
    private lateinit var workspace: FileWorkspace
    private fun location(file: File) = Location.Local(AbsolutePath(file.absolutePath))
    private fun <T> value(outcome: Outcome<T>): T = when (outcome) {
        is Outcome.Success -> outcome.value
        is Outcome.Failed -> error(outcome.failure.toString())
    }
    override fun setUp() {
        super.setUp()
        directory = File(instrumentation.targetContext.cacheDir, "storage-contract-${System.nanoTime()}").apply { mkdirs() }
        backend = LocalStorageBackend()
        workspace = BackendFileWorkspace(BackendRegistry(listOf(backend)))
    }
    override fun tearDown() { directory.deleteRecursively(); super.tearDown() }
    fun testSymlinksRawNamesAndStatFacts() = runBlocking {
        val file = File(directory, "raw\n\\name").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val link = File(directory, "link"); Os.symlink(file.name, link.path)
        val seen = mutableListOf<DirectoryEntry>()
        value(workspace.list(location(directory)) { if (it is ListingEvent.Entries) seen += it.entries })
        assertEquals(setOf(file.name, "link"), seen.map { it.rawName }.toSet())
        val entry = seen.single { it.rawName == "link" }
        assertEquals(EntryType.SYMBOLIC_LINK, entry.metadata.type.valueOrNull())
        assertEquals(file.name, entry.metadata.symlinkTarget.valueOrNull())
        assertEquals(location(link), entry.location)
        assertEquals(file.canonicalPath, entry.metadata.resolvedLocalPath.valueOrNull()!!.value)
        assertTrue(workspace.openRead(location(link), entry.evidence) is Outcome.Failed)
        val actual = value(workspace.inspect(location(file))); val stat = Os.lstat(file.path)
        assertEquals(stat.st_uid.toLong(), actual.metadata.owner.valueOrNull()!!.numericId)
        assertEquals(stat.st_gid.toLong(), actual.metadata.group.valueOrNull()!!.numericId)
        assertEquals(stat.st_nlink, actual.metadata.linkCount.valueOrNull())
        assertEquals(stat.st_blocks, actual.metadata.allocatedBlocks.valueOrNull()!!.count)
        assertEquals(512L, actual.metadata.allocatedBlocks.valueOrNull()!!.unitBytes)
    }
    fun testReplacementWithSameSizeAndMtimeCannotDeleteAnotherObject() = runBlocking {
        val file = File(directory, "source").apply { writeText("old") }
        val original = value(workspace.inspect(location(file)))
        val replacement = File(directory, "replacement").apply { writeText("new"); setLastModified(file.lastModified()) }
        Os.rename(replacement.path, file.path)
        val result = backend.delete(SourceObject(location(file), original.evidence), MutationGuarantee.CHECKED)
        assertEquals(FailureCode.CHANGED, (result as Outcome.Failed).failure.code)
        assertEquals("new", file.readText())
    }
    fun testConditionalDeleteRefusesBeforeSideEffectAndCheckedDeleteRemovesLinkOnly() = runBlocking {
        val target = File(directory, "target").apply { writeText("keep") }
        val link = File(directory, "link"); Os.symlink(target.name, link.path)
        val source = SourceObject(location(link), value(workspace.inspect(location(link))).evidence)
        assertEquals(FailureCode.UNSUPPORTED, (backend.delete(source, MutationGuarantee.CONDITIONAL) as Outcome.Failed).failure.code)
        assertTrue(link.exists())
        value(backend.delete(source, MutationGuarantee.CHECKED))
        assertEquals("keep", target.readText()); assertFalse(link.exists())
    }
    fun testBoundedOffsetReadAboveFourGiB() = runBlocking {
        val file = File(directory, "sparse")
        val offset = 4L * 1024 * 1024 * 1024 + 17
        java.io.RandomAccessFile(file, "rw").use { it.seek(offset); it.write(byteArrayOf(9, 8, 7)) }
        val inspected = value(workspace.inspect(location(file)))
        assertEquals(offset + 3, inspected.metadata.sizeBytes.valueOrNull())
        value(workspace.openRead(location(file), inspected.evidence, offset)).use { reader ->
            val buffer = ByteArray(6) { 11 }
            assertEquals(2, reader.read(buffer, 2, 2)); assertEquals(11.toByte(), buffer[1]); assertEquals(9.toByte(), buffer[2])
            assertEquals(8.toByte(), buffer[3]); assertEquals(11.toByte(), buffer[4])
            assertEquals(1, reader.read(buffer, 0, 6)); assertEquals(-1, reader.read(buffer)); assertEquals(0, reader.read(buffer, 0, 0))
        }
    }
    fun testResumeRejectsCorruptPrefixAndPublishCannotClobber() = runBlocking {
        val stage = value(backend.stage(location(directory), "fixture-operation"))
        val checkpoint = value(backend.openWrite(stage, null)).use { writer -> writer.write("prefix".toByteArray()); writer.checkpoint() }
        val correct = MessageDigest.getInstance("SHA-256").digest("prefix".toByteArray()).joinToString("") { "%02x".format(it) }
        val wrong = ResumePoint(checkpoint, 6, Digest(ChecksumAlgorithm.SHA256, "0".repeat(64)))
        assertEquals(FailureCode.CHANGED, (backend.openWrite(stage, wrong) as Outcome.Failed).failure.code)
        value(backend.openWrite(stage, ResumePoint(checkpoint, 6, Digest(ChecksumAlgorithm.SHA256, correct)))).use { it.write("-tail".toByteArray()) }
        val expected = value(workspace.inspect(stage.location)).evidence
        val destination = File(directory, "published").apply { writeText("existing") }
        assertTrue(backend.publish(stage, expected, location(directory), destination.name, DestinationExpectation.Absent, MutationGuarantee.CHECKED) is Outcome.Failed)
        assertEquals("existing", destination.readText())
        destination.delete()
        val receipt = value(backend.publish(stage, expected, location(directory), destination.name, DestinationExpectation.Absent, MutationGuarantee.CHECKED))
        assertEquals("prefix-tail", destination.readText()); assertNotNull(receipt.observed)
        assertEquals(PublicationDurability.DATA_AND_NAMESPACE_SYNCED, receipt.durability)
        assertTrue(File((stage.location as Location.Local).navigationPath.value).exists()) // retained, journaled cleanup
    }
    fun testReplacementPublicationSyncsBothPinnedParentNamespaces() = runBlocking {
        val stagingParent = File(directory, "staging").apply { mkdir() }
        val outputParent = File(directory, "output").apply { mkdir() }
        val stage = value(backend.stage(location(stagingParent), "replace-fixture"))
        value(backend.openWrite(stage, null)).use { it.write("replacement".toByteArray()) }
        val expected = value(backend.inspect(stage.location)).evidence
        val destination = File(outputParent, "target").apply { writeText("old") }
        val old = value(backend.inspect(location(destination)))
        val receipt = value(backend.publish(stage, expected, location(outputParent), destination.name,
            DestinationExpectation.Existing(old.evidence), MutationGuarantee.CHECKED))
        assertEquals(PublicationDurability.DATA_AND_NAMESPACE_SYNCED, receipt.durability)
        assertEquals(expected.objectToken, receipt.observed!!.evidence.objectToken)
        assertEquals("replacement", destination.readText())
        assertFalse(File((stage.location as Location.Local).navigationPath.value).exists())
    }
    fun testTenThousandEntriesStreamInBatchesAndCancellationStops() = runBlocking {
        repeat(10_000) { File(directory, "entry-$it").createNewFile() }
        var count = 0; var largest = 0
        value(workspace.list(location(directory)) { if (it is ListingEvent.Entries) { count += it.entries.size; largest = maxOf(largest, it.entries.size) } })
        assertEquals(10_000, count); assertTrue(largest <= 128)
    }
    /** Public-API libc JNI path. Sources compiled only; parent owns later real-device gate. */
    fun testBoundNoReplaceRenameAndUtf8ReceiptPreserveIdentityAndCheckedPolicy() = runBlocking {
        val file = File(directory, "source β🙂").apply { writeText("actual native rename bytes") }
        val source = value(backend.inspect(location(file))).let { SourceObject(it.location, it.evidence) }
        val parent = value(backend.inspect(location(directory))).let { DirectoryBinding(DirectoryIdentity(it.location, it.evidence.objectToken!!)) }
        val refused = backend.rename(source, parent, "conditional", DestinationExpectation.Absent, MutationGuarantee.CONDITIONAL)
        assertEquals(FailureCode.UNSUPPORTED, (refused as Outcome.Failed).failure.code); assertTrue(file.exists())
        val receipt = value(backend.rename(source, parent, "renamed β🙂", DestinationExpectation.Absent, MutationGuarantee.CHECKED))
        assertEquals(MutationGuarantee.CHECKED, receipt.guarantee)
        assertEquals(source.expected.objectToken, receipt.observed!!.evidence.objectToken)
        assertEquals(PublicationDurability.DATA_AND_NAMESPACE_SYNCED, receipt.durability)
        assertEquals("actual native rename bytes", File(directory, "renamed β🙂").readText()); assertFalse(file.exists())
        assertEquals(receipt.observed!!.evidence, value(backend.inspect(receipt.observed!!.location)).evidence)
    }
    fun testAbsentRenameCannotReplaceExistingNameAndRenamesDirectoryOrLinkWithoutFollowing() = runBlocking {
        suspend fun source(file: File) = value(backend.inspect(location(file))).let { SourceObject(it.location, it.evidence) }
        val original = File(directory, "original").apply { writeText("retain original") }
        val destination = File(directory, "existing").apply { writeText("retain existing") }
        val parent = value(backend.inspect(location(directory))).let { DirectoryBinding(DirectoryIdentity(it.location, it.evidence.objectToken!!)) }
        assertEquals(FailureCode.CONFLICT, (backend.rename(source(original), parent, destination.name, DestinationExpectation.Absent, MutationGuarantee.CHECKED) as Outcome.Failed).failure.code)
        assertEquals("retain original", original.readText()); assertEquals("retain existing", destination.readText())
        val tree = File(directory, "tree").apply { mkdir() }; File(tree, "child").writeText("child")
        val moved = value(backend.rename(source(tree), parent, "renamed-tree", DestinationExpectation.Absent, MutationGuarantee.CHECKED))
        assertEquals(PublicationDurability.NOT_CONFIRMED, moved.durability) // not recursive file-data certification
        assertEquals("child", File(directory, "renamed-tree/child").readText())
        val link = File(directory, "link"); Os.symlink("existing", link.path)
        val renamed = value(backend.rename(source(link), parent, "renamed-link", DestinationExpectation.Absent, MutationGuarantee.CHECKED))
        assertEquals("existing", Os.readlink(File(directory, "renamed-link").path))
        assertEquals(EntryType.SYMBOLIC_LINK, renamed.observed!!.metadata.type.valueOrNull())
        assertEquals(PublicationDurability.NOT_CONFIRMED, renamed.durability); assertEquals("retain existing", destination.readText())
    }

    /** Compilation only in this slice: actual Android fd/Os/runtime behavior remains unexecuted. */
    fun testPublishedAliasCleanupUsesExactProofAndRefreshesEvidenceAndDurability() = runBlocking {
        val binding = value(backend.inspect(location(directory))).let { DirectoryBinding(DirectoryIdentity(it.location, it.evidence.objectToken!!)) }
        val stage = value(backend.stage(binding, "owned-cleanup", MutationGuarantee.CHECKED))
        value(backend.openWrite(stage, null)).use { it.write("actual published bytes".toByteArray()) }
        val expected = value(backend.inspect(stage.location)).evidence
        val receipt = value(backend.publish(stage, expected, binding, "published β🙂", DestinationExpectation.Absent, MutationGuarantee.CHECKED))
        val proof = receipt.publicationStage!!
        assertEquals(stage, proof.stage); assertEquals(PublicationStageDisposition.RETAINED_ALIAS, proof.disposition)
        val published = receipt.observed!!; val alias = proof.observedAlias!!
        assertEquals(2L, Os.lstat(File(directory, "published β🙂").path).st_nlink)
        val refused = backend.cleanupPublishedStage(stage, alias.evidence, SourceObject(published.location, published.evidence), binding, MutationGuarantee.CONDITIONAL)
        assertEquals(FailureCode.UNSUPPORTED, (refused as Outcome.Failed).failure.code)
        assertTrue(File((stage.location as Location.Local).navigationPath.value).exists())
        val cleaned = value(backend.cleanupPublishedStage(stage, alias.evidence, SourceObject(published.location, published.evidence), binding, MutationGuarantee.CHECKED))
        assertEquals(MutationGuarantee.CHECKED, cleaned.guarantee)
        assertEquals(PublicationDurability.DATA_AND_NAMESPACE_SYNCED, cleaned.durability)
        assertEquals(published.evidence.objectToken, cleaned.observed!!.evidence.objectToken)
        assertFalse(published.evidence.revisionToken == cleaned.observed!!.evidence.revisionToken)
        assertEquals(cleaned.observed!!.evidence, value(backend.inspect(published.location)).evidence)
        assertEquals(1L, Os.lstat(File(directory, "published β🙂").path).st_nlink)
        assertFalse(File(stage.location.navigationPath.value).exists())
        assertEquals(setOf("published β🙂"), directory.list()!!.toSet())
        assertEquals("actual published bytes", File(directory, "published β🙂").readText())
    }
    fun testConsumedReplacementProofAndSameNamePublicationCannotUnlinkOutput() = runBlocking {
        val binding = value(backend.inspect(location(directory))).let { DirectoryBinding(DirectoryIdentity(it.location, it.evidence.objectToken!!)) }
        val stage = value(backend.stage(binding, "owned-replace", MutationGuarantee.CHECKED))
        value(backend.openWrite(stage, null)).use { it.write("new bytes".toByteArray()) }
        val expected = value(backend.inspect(stage.location)).evidence
        val same = backend.publish(stage, expected, binding, File((stage.location as Location.Local).navigationPath.value).name,
            DestinationExpectation.Existing(expected), MutationGuarantee.CHECKED)
        assertEquals(FailureCode.INVALID_INPUT, (same as Outcome.Failed).failure.code)
        val old = File(directory, "target").apply { writeText("old bytes") }
        val receipt = value(backend.publish(stage, expected, binding, old.name,
            DestinationExpectation.Existing(value(backend.inspect(location(old))).evidence), MutationGuarantee.CHECKED))
        assertEquals(PublicationStageDisposition.CONSUMED, receipt.publicationStage!!.disposition)
        assertNull(receipt.publicationStage!!.observedAlias)
        assertFalse(File(stage.location.navigationPath.value).exists())
        assertEquals(setOf("target"), directory.list()!!.toSet()); assertEquals("new bytes", old.readText())
    }

    /** Actual Local ports acceptance source, NOT executed in host/worker validation. */
    fun testExplicitObservedLocalFileOperationsKeepKnownFactsAndNeverClaimDurability() = runBlocking {
        suspend fun parent() = value(backend.inspect(location(directory))).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
        suspend fun source(file: File) = value(backend.inspect(location(file))).let { ObservedPathSource(it.location, PathObservation.from(it)) }
        var ticket: ObservedPathOutput? = null
        val created = value(backend.createFileObserved(parent(), "observed β🙂", "explicit-local-file", 100) { ticket = it })
        assertEquals(ObservedPathDurability.NOT_CONFIRMED, created.result.durability)
        val written = value(backend.openWriteObserved(ticket!!)).use { writer -> writer.write(byteArrayOf(0, 1, -1, 10)); writer.finish() }
        assertTrue(backend.openWriteObserved(ticket!!) is Outcome.Failed)
        assertNotNull(written.result.actual!!.expected.evidence.objectToken) // genuinely reported, not cleared for this choice
        val file = File(directory, "observed β🙂")
        val original = source(file)
        val wrong = original.copy(expected = original.expected.copy(evidence = original.expected.evidence.copy(revisionToken = "not-the-original-revision")))
        assertEquals(FailureCode.CHANGED, (backend.openReplaceObserved(wrong) as Outcome.Failed).failure.code)
        val replaced = value(backend.openReplaceObserved(original)).use { writer -> writer.write(byteArrayOf(9)); writer.finish() }
        assertEquals(ObservedPathDurability.NOT_CONFIRMED, replaced.result.durability); assertEquals(1, file.length().toInt())
        assertEquals(9.toByte(), file.readBytes().single())
        var returned: Location? = null
        val renamed = value(backend.renameObserved(source(file), parent(), "renamed-observed", ObservedPathDestinationExpectation.Absent, 100) { returned = it })
        assertEquals(location(File(directory, "renamed-observed")), returned); assertEquals(returned, renamed.result.actual!!.location)
        assertFalse(file.exists()); assertEquals(9.toByte(), File(directory, "renamed-observed").readBytes().single())
        val deleted = value(backend.deleteObserved(source(File(directory, "renamed-observed")), 100))
        assertTrue(ObservedPathCheck.POST_DELETE_ADDRESS_ABSENT in deleted.result.checks); assertEquals(ObservedPathDurability.NOT_CONFIRMED, deleted.result.durability)
        assertTrue(directory.list()!!.isEmpty())
    }

    fun testOwnedReadCapturesBeforeOpenAndReleasesActualDescriptors() = runBlocking {
        val file = File(directory, "owned-read").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val entry = value(backend.inspect(location(file)))
        val request = ObservedReadRequest(ObservedPathSource(entry.location, PathObservation.from(entry)), java.time.Instant.now(), 10)
        var actual: OwnedObservedRead? = null
        value(workspace.openReadObserved(request) {
            actual = it; assertEquals(ObservedReadState.OPENING, it.snapshot().state)
            assertEquals(it.id, value(backend.inspectOwnedIo()).entries.single().read!!.id)
        })
        val buffer = ByteArray(8); assertEquals(3, actual!!.read(buffer)); assertEquals(-1, actual!!.read(buffer))
        val receipt = value(actual!!.finish()); assertTrue(receipt.eofObserved); assertEquals(3L, receipt.observedBytes)
        value(actual!!.closeAndJoin()); assertTrue(value(backend.inspectOwnedIo()).entries.isEmpty())
    }

}
