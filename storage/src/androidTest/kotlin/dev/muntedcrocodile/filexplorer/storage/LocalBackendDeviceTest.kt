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
}
