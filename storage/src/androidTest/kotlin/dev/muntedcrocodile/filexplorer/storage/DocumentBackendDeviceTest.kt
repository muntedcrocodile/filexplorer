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
        runCatching { observedControl() }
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
    private fun fixtureCall(method: String, extras: android.os.Bundle = android.os.Bundle()): android.os.Bundle {
        instrumentation.uiAutomation.adoptShellPermissionIdentity("android.permission.MANAGE_DOCUMENTS")
        return try { instrumentation.targetContext.contentResolver.call(tree, method, null, extras) ?: android.os.Bundle() }
        finally { instrumentation.uiAutomation.dropShellPermissionIdentity() }
    }
    private fun observedControl(adjusted: Boolean = false, duplicated: Boolean = false, queryFailure: Boolean = false) {
        fixtureCall("fixture_observed_control", android.os.Bundle().apply { putBoolean("adjusted", adjusted); putBoolean("duplicated", duplicated); putBoolean("queryFailure", queryFailure) })
    }
    private suspend fun observedParent(): ObservedPathDirectory = value(backend.inspect(location(ContractDocumentsProvider.ROOT))).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
    /** Actual provider/file/descriptor scenarios; SOURCES COMPILED ONLY in worker validation. */
    fun testObservedNewWriteTruncateRenameChangedUriAndDeleteHaveActualBytesAndUnknownDurability() = runBlocking {
        observedControl(); var ticket: ObservedPathOutput? = null
        val name = "observed-${System.nanoTime()}"
        val created = value(backend.createFileObserved(observedParent(), name, "explicit-file-operation", 10_000) { ticket = it })
        assertEquals(ObservedPathDurability.NOT_CONFIRMED, created.result.durability)
        assertTrue(ObservedPathCheck.PROVIDER_NEW_DOCUMENT in created.result.checks)
        assertFalse(ObservedPathCheck.LOCAL_EXCLUSIVE_CREATE in created.result.checks)
        assertNull(created.result.actual!!.expected.evidence.revisionToken)
        val written = value(backend.openWriteObserved(ticket!!)).use { writer -> writer.write("long original provider bytes".toByteArray()); writer.finish() }
        assertTrue(backend.openWriteObserved(ticket!!) is Outcome.Failed)
        val initial = written.result.actual!!
        assertEquals(FailureCode.UNSUPPORTED, (backend.delete(SourceObject(initial.location, initial.expected.evidence), MutationGuarantee.CHECKED) as Outcome.Failed).failure.code)
        val replaced = value(backend.openReplaceObserved(initial)).use { writer -> writer.write(byteArrayOf(88)); writer.finish() }
        val current = replaced.result.actual!!
        value(backend.openReadObserved(current)).use { reader -> val bytes = ByteArray(8); assertEquals(1, reader.read(bytes)); assertEquals(88.toByte(), bytes[0]); assertEquals(-1, reader.read(bytes)) }
        var returned: Location? = null
        val renamed = value(backend.renameObserved(current, observedParent(), "$name-renamed", ObservedPathDestinationExpectation.Absent, 10_000) { returned = it })
        assertEquals(returned, renamed.result.actual!!.location); assertFalse(current.location == returned)
        assertEquals(tree.toString(), (returned as Location.Document).grantUri)
        value(backend.openReadObserved(renamed.result.actual!!)).use { reader -> val buffer = ByteArray(2); assertEquals(1, reader.read(buffer)); assertEquals(88.toByte(), buffer[0]) }
        val deleted = value(backend.deleteObserved(renamed.result.actual!!, 10_000))
        assertNull(deleted.result.actual); assertTrue(ObservedPathCheck.POST_DELETE_ADDRESS_ABSENT in deleted.result.checks)
        val children = mutableListOf<DirectoryEntry>(); value(backend.list(location(ContractDocumentsProvider.ROOT)) { if (it is ListingEvent.Entries) children += it.entries })
        assertFalse(children.any { it.location == returned })
    }
    fun testObservedAdjustedOrDuplicateCreateRetainsActualUriWithoutAnyWritingOrCleanup() = runBlocking {
        for (duplicate in listOf(false, true)) {
            observedControl(adjusted = !duplicate, duplicated = duplicate)
            val before = fixtureCall("fixture_observed_status"); var retained: ObservedPathOutput? = null
            val result = backend.createFileObserved(observedParent(), "unusual-${System.nanoTime()}", "explicit-adjusted-create", 10_000) { retained = it }
            assertEquals(FailureCode.AMBIGUOUS_OUTCOME, (result as Outcome.Failed).failure.code); assertNotNull(retained)
            val actual = value(backend.inspect(retained!!.location)); assertEquals(0L, actual.metadata.sizeBytes.valueOrNull())
            val after = fixtureCall("fixture_observed_status"); assertEquals(before.getInt("writes"), after.getInt("writes")); assertEquals(before.getInt("deleted"), after.getInt("deleted"))
            assertTrue(backend.openWriteObserved(retained!!) is Outcome.Failed)
        }
        observedControl()
    }
    fun testObservedReturnedUriSurvivesPostCreateQueryFailureButCannotBeAdoptedAsFreshWriter() = runBlocking {
        observedControl(queryFailure = true); var retained: ObservedPathOutput? = null
        val result = backend.createFileObserved(observedParent(), "unqueryable-${System.nanoTime()}", "retained-address-before-query", 10_000) { retained = it }
        assertEquals(FailureCode.AMBIGUOUS_OUTCOME, (result as Outcome.Failed).failure.code)
        assertNotNull(retained); assertNull(retained!!.observed)
        assertTrue(DocumentsContract.getDocumentId(Uri.parse((retained!!.location as Location.Document).documentUri)).startsWith("new:"))
        observedControl(); assertEquals(0L, value(backend.inspect(retained!!.location)).metadata.sizeBytes.valueOrNull())
        assertTrue(backend.openWriteObserved(retained!!) is Outcome.Failed)
    }
    fun testObservedOriginalAvailableTokenAndTypeChecksNeverClearMissingOrChangedExpectations() = runBlocking {
        observedControl(); var ticket: ObservedPathOutput? = null
        value(backend.createFileObserved(observedParent(), "token-${System.nanoTime()}", "token-check-create", 10_000) { ticket = it })
        val original = value(backend.inspect(ticket!!.location)).let { ObservedPathSource(it.location, PathObservation.from(it)) }
        val before = fixtureCall("fixture_observed_status").getInt("writes")
        val changed = original.copy(expected = original.expected.copy(evidence = original.expected.evidence.copy(objectToken = "changed-original-token")))
        assertEquals(FailureCode.CHANGED, (backend.openReplaceObserved(changed) as Outcome.Failed).failure.code)
        val missing = original.copy(expected = original.expected.copy(evidence = original.expected.evidence.copy(revisionToken = "previously-available-revision")))
        assertEquals(FailureCode.UNSUPPORTED, (backend.openReplaceObserved(missing) as Outcome.Failed).failure.code)
        val root = value(backend.inspect(location(ContractDocumentsProvider.ROOT))).let { ObservedPathSource(it.location, PathObservation.from(it)) }
        assertEquals(FailureCode.UNSUPPORTED, (backend.deleteObserved(root, 10_000) as Outcome.Failed).failure.code)
        assertEquals(before, fixtureCall("fixture_observed_status").getInt("writes"))
    }
    fun testObservedGrantRevocationStillRefusesFreshWriterWithoutBypassOrAdoption() = runBlocking {
        observedControl(); var ticket: ObservedPathOutput? = null
        value(backend.createFileObserved(observedParent(), "revoke-${System.nanoTime()}", "explicit-revoked-output", 10_000) { ticket = it })
        val before = fixtureCall("fixture_observed_status").getInt("writes")
        instrumentation.targetContext.contentResolver.releasePersistableUriPermission(tree, flags)
        assertEquals(FailureCode.REVOKED_GRANT, (backend.openWriteObserved(ticket!!) as Outcome.Failed).failure.code)
        assertEquals(before, fixtureCall("fixture_observed_status").getInt("writes"))
    }

    fun testOwnedRegularProviderReadHasActualRetainedHolderAndZeroByteEof() = runBlocking {
        val entry = value(backend.create(location(ContractDocumentsProvider.ROOT), "owned-empty", CreationKind.EMPTY_FILE))
        val request = ObservedReadRequest(ObservedPathSource(entry.location, PathObservation.from(entry)), java.time.Instant.now(), 10)
        var actual: OwnedObservedRead? = null
        value(workspace.openReadObserved(request) { actual = it; assertEquals(ObservedReadState.OPENING, it.snapshot().state) })
        assertEquals(-1, actual!!.read(ByteArray(2)))
        val receipt = value(actual!!.finish()); assertEquals(0L, receipt.observedBytes); assertEquals(1L, receipt.readCalls)
        assertTrue(receipt.eofObserved); value(actual!!.closeAndJoin()); assertTrue(value(backend.inspectOwnedIo()).entries.isEmpty())
    }

    fun testOwnedFirstAndFinalQueryCursorCloseFailureRetainsSameOwnerAndNeverRetriesCursor() = runBlocking {
        for (failureAt in listOf(1, 2)) {
            observedControl()
            val entry = value(backend.inspect(location(ContractDocumentsProvider.FILE)))
            val request = ObservedReadRequest(ObservedPathSource(entry.location, PathObservation.from(entry)), java.time.Instant.now(), 100)
            val before = fixtureCall("fixture_observed_status")
            fixtureCall("fixture_observed_control", android.os.Bundle().apply { putInt("cursorCloseFailQuery", failureAt) })
            var actual: OwnedObservedRead? = null
            val opened = workspace.openReadObserved(request) { actual = it }
            if (failureAt == 1) assertTrue(opened is Outcome.Failed)
            else {
                value(opened)
                while (actual!!.read(ByteArray(32)) != -1) { }
                assertTrue(actual!!.finish() is Outcome.Failed)
            }
            assertTrue(actual!!.closeAndJoin() is Outcome.Failed)
            val fact = value(backend.inspectOwnedIo()).entries.single { it.read?.id == actual!!.id }
            assertEquals(ObservedReadState.CLOSE_FAILED, fact.phase)
            val failed = fixtureCall("fixture_observed_status")
            assertEquals(failureAt, failed.getInt("failedCursorSerial")); assertEquals(1, failed.getInt("failedCursorAttempts"))
            assertTrue(actual!!.closeAndJoin() is Outcome.Failed)
            assertEquals(1, fixtureCall("fixture_observed_status").getInt("failedCursorAttempts"))
            assertEquals(actual!!.id, value(backend.inspectOwnedIo()).entries.single { it.read?.id == actual!!.id }.read!!.id)
            if (failureAt == 2) kotlinx.coroutines.withTimeout(5000) {
                while (fixtureCall("fixture_observed_status").getInt("readClosed") < before.getInt("readClosed") + 1) kotlinx.coroutines.delay(10)
            }
            else assertEquals(before.getInt("readOpened"), failed.getInt("readOpened"))
        }
    }

}
