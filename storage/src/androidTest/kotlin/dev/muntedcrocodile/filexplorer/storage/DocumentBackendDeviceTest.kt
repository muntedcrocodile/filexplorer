package dev.muntedcrocodile.filexplorer.storage

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking

/** Real ContentResolver fixture. No picker UI: shell permission identity installs a test grant. */
@Suppress("DEPRECATION")
class DocumentBackendDeviceTest : InstrumentationTestCase() {
    private val tree = DocumentsContract.buildTreeDocumentUri(ContractDocumentsProvider.AUTHORITY, ContractDocumentsProvider.ROOT)
    private val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    private lateinit var backend: DocumentStorageBackend
    private lateinit var workspace: FileWorkspace
    private fun location(id: String) = Location.Document(DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(), tree.toString())
    private fun <T> value(outcome: Outcome<T>): T = when (outcome) {
        is Outcome.Success -> outcome.value
        is Outcome.Failed -> error(outcome.failure.toString())
    }
    override fun setUp() {
        super.setUp()
        val context = instrumentation.targetContext
        instrumentation.uiAutomation.adoptShellPermissionIdentity("android.permission.MANAGE_DOCUMENTS")
        try {
            context.grantUriPermission(context.packageName, tree, flags or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        } finally { instrumentation.uiAutomation.dropShellPermissionIdentity() }
        context.contentResolver.takePersistableUriPermission(tree, flags)
        backend = DocumentStorageBackend(context.contentResolver)
        workspace = BackendFileWorkspace(BackendRegistry(listOf(backend)))
    }
    override fun tearDown() {
        runCatching { instrumentation.targetContext.contentResolver.releasePersistableUriPermission(tree, flags) }
        super.tearDown()
    }
    fun testOpaqueIdentityDuplicateNamesUnknownPosixAndGrantBoundary() = runBlocking {
        val entries = mutableListOf<DirectoryEntry>()
        value(workspace.list(location(ContractDocumentsProvider.ROOT)) { if (it is ListingEvent.Entries) entries += it.entries })
        val duplicates = entries.filter { it.rawName == "duplicate\nname" }
        assertEquals(2, duplicates.size)
        assertTrue(duplicates[0].location != duplicates[1].location)
        val file = value(workspace.inspect(location(ContractDocumentsProvider.FILE)))
        assertEquals(location(ContractDocumentsProvider.FILE), file.location)
        assertTrue(file.metadata.mode is Metadata.Unknown); assertTrue(file.metadata.owner is Metadata.Unknown)
        assertTrue(file.metadata.resolvedLocalPath is Metadata.Unknown); assertNull(file.evidence.revisionToken)
        assertTrue(value(workspace.parent(location(ContractDocumentsProvider.ROOT))) is ParentNavigation.Boundary)
        assertEquals(location(ContractDocumentsProvider.ROOT), (value(workspace.parent(file.location)) as ParentNavigation.Available).location)
        assertTrue(workspace.inspect(location(ContractDocumentsProvider.OUTSIDE)) is Outcome.Failed)
    }
    fun testPipesVirtualDocumentsOffsetsAndUnversionedDeletion() = runBlocking {
        val pipe = location(ContractDocumentsProvider.PIPE)
        value(workspace.openRead(pipe, null)).use { reader ->
            val buffer = ByteArray(4); assertEquals(4, reader.read(buffer)); assertEquals("pipe", String(buffer))
        }
        assertEquals(FailureCode.UNSUPPORTED, (workspace.openRead(pipe, null, 1) as Outcome.Failed).failure.code)
        assertTrue(workspace.openRead(location(ContractDocumentsProvider.VIRTUAL), null) is Outcome.Failed)
        val source = value(workspace.inspect(location(ContractDocumentsProvider.FILE)))
        assertEquals(FailureCode.UNSUPPORTED, (backend.delete(SourceObject(source.location, source.evidence), MutationGuarantee.CHECKED) as Outcome.Failed).failure.code)
        value(workspace.openRead(source.location, source.evidence, 3)).use { reader ->
            val buffer = ByteArray(3); assertEquals(3, reader.read(buffer)); assertEquals("def", String(buffer))
        }
    }
    fun testRevokedPersistedGrantAndOperationOwnedWrites() = runBlocking {
        val stage = value(backend.stage(location(ContractDocumentsProvider.ROOT), "provider-test"))
        value(backend.openWrite(stage, null)).use { it.write("staged".toByteArray()) }
        assertTrue(backend.openWrite(stage, null) is Outcome.Failed)
        value(workspace.openRead(stage.location, null)).use { reader ->
            val buffer = ByteArray(6); assertEquals(6, reader.read(buffer)); assertEquals("staged", String(buffer))
        }
        instrumentation.targetContext.contentResolver.releasePersistableUriPermission(tree, flags)
        assertEquals(FailureCode.REVOKED_GRANT, (workspace.inspect(stage.location) as Outcome.Failed).failure.code)
    }
}
