package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.FileJobJournal
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import javax.crypto.SecretKey

/** Actual runtime/draft stores and locks. Cleanup-hook failure occurs BEFORE actual close;
 * editor-module tests separately inject actual cursor/channel close faults. No native-error claim. */
class RuntimeEditorOpeningTest {
    private fun <T> Outcome<T>.ok(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failed -> error("Unexpected ${failure.code}")
    }
    private class Fixture {
        val parent = Files.createTempDirectory("runtime-editor-opening-")
        val root = parent.resolve("runtime")
        val keys = object : CredentialKeys {
            override fun create(id: String): SecretKey = error("No credentials or crypto requested")
            override fun existing(id: String): SecretKey = error("No credentials or crypto requested")
        }
        fun assembly(beforeClose: suspend (String) -> Unit = {},
            factory: suspend (Path, (DraftStoreOpening) -> Unit) -> FileDraftStore = { path, retain -> FileDraftStore.open(path, retain) }) =
            RuntimeAssembly({ root }, { listOf(DiskBackend()) }, { FileJobJournal(it.resolve("host-journal")) },
                keys = keys, beforeClose = beforeClose, draftFactory = factory)
        fun removeTestFiles() { Files.walk(parent).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }

    @Test fun originalOpeningSnapshotSurvivesNormalShutdownAndReopenUsesNewActualHolder() = runBlocking<Unit> {
        val f = Fixture(); val closes = mutableListOf<String>(); var captures = 0
        val owner = ApplicationRuntimeOwner(f.assembly(beforeClose = { closes += it }, factory = { path, retain ->
            FileDraftStore.open(path) { opening ->
                val before = opening.snapshot()
                assertEquals(EditorStoreExclusion.NOT_ACQUIRED, before.exclusion)
                assertFalse(before.ownerChannelRetained); captures++; retain(opening)
            }
        }))
        try {
            assertNull(owner.inspectEditorOpening()); assertNull(owner.inspectRootOpening()); assertFalse(Files.exists(f.root))
            owner.open().ok(); val first = owner.inspectEditorOpening()!!
            val originalRoot = owner.inspectRootOpening()!!; assertEquals(RuntimeRootOpeningState.OPEN, originalRoot.state)
            assertEquals(EditorOpeningState.OPEN, first.state); assertTrue(first.ready)
            assertTrue(first.ownerChannelRetained); assertEquals(1, captures)
            owner.shutdown().ok(); val closed = owner.inspectEditorOpening()!!
            assertEquals(originalRoot.id, owner.inspectRootOpening()!!.id)
            assertEquals(RuntimeRootOpeningState.CLOSED, owner.inspectRootOpening()!!.state)
            assertEquals(first.id, closed.id); assertEquals(EditorOpeningState.CLOSED, closed.state)
            assertEquals(EditorStoreExclusion.RELEASED, closed.exclusion); assertFalse(closed.ownerChannelRetained)
            assertTrue("Completed editor owns the transferred closer", "editor" in closes)
            assertFalse("Opening closer removed after completed-store capture", "drafts-opening" in closes)
            owner.open().ok(); assertNotEquals(first.id, owner.inspectEditorOpening()!!.id)
            assertNotEquals(originalRoot.id, owner.inspectRootOpening()!!.id)
            assertEquals(2, captures)
        } finally { owner.shutdown(); f.removeTestFiles() }
    }

    @Test fun cancelledFactoryAfterActualStoreAcquisitionJoinsOpeningAndPreservesInspectableClosure() = runBlocking<Unit> {
        val f = Fixture(); val entered = CompletableDeferred<Unit>()
        val owner = ApplicationRuntimeOwner(f.assembly(factory = { path, retain ->
            FileDraftStore.open(path, retain); entered.complete(Unit); awaitCancellation()
        }))
        try {
            val opening = launch { owner.open() }; entered.await()
            val actual = owner.inspectEditorOpening()!!; assertEquals(EditorOpeningState.OPEN, actual.state)
            opening.cancelAndJoin(); assertEquals(RuntimePhase.CLOSED, owner.state.value.phase)
            assertEquals(actual.id, owner.inspectEditorOpening()!!.id)
            assertEquals(EditorOpeningState.CLOSED, owner.inspectEditorOpening()!!.state)
            val replacement = ApplicationRuntimeOwner(f.assembly())
            try { replacement.open().ok() } finally { replacement.shutdown().ok() }
        } finally { owner.shutdown(); f.removeTestFiles() }
    }

    @Test fun failedOpeningCleanupKeepsOriginalFactsAndGlobalRootWithoutNoOpOwnerRecovery() = runBlocking<Unit> {
        val f = Fixture(); var failCleanup = true; var retained: RetainedRuntimeFailure? = null
        val closeNames = mutableListOf<String>()
        val actual = f.assembly(beforeClose = { name ->
            closeNames += name
            if (name == "drafts-opening" && failCleanup) error("Injected before actual opening close")
        }, factory = { path, retain -> FileDraftStore.open(path, retain); error("Lost completed draft factory result") })
        val owner = ApplicationRuntimeOwner(object : RuntimeAssembler by actual {
            override suspend fun assemble(configuration: RuntimeConfiguration): ApplicationRuntime = try {
                actual.assemble(configuration)
            } catch (error: Throwable) { retained = (error as? RetainedRuntimeFailure) ?: retainedOwnership(error); throw error }
        })
        try {
            assertTrue(owner.open() is Outcome.Failed); assertNotNull(retained)
            val original = owner.inspectEditorOpening()!!
            assertEquals(EditorOpeningState.OPEN, original.state); assertTrue(original.ownerChannelRetained)
            assertEquals(EditorStoreExclusion.HELD, original.exclusion)
            assertTrue("drafts-opening" in closeNames); assertFalse("root" in closeNames)
            assertTrue(owner.shutdown() is Outcome.Failed); assertTrue(owner.open() is Outcome.Failed)
            assertEquals(original, owner.inspectEditorOpening())
            assertEquals(1, closeNames.count { it == "drafts-opening" })
            // Explicit test-only settlement of a hook that failed BEFORE any close attempt.
            // This is not an application retry/disposition API or a raw-close uncertainty repair.
            failCleanup = false; (retained!!.ownership as ResourceStack).close()
            assertEquals(EditorOpeningState.CLOSED, owner.inspectEditorOpening()!!.state)
            assertEquals(RuntimePhase.FAILED, owner.state.value.phase)
        } finally {
            failCleanup = false
            retained?.let { (it.ownership as ResourceStack).close() }
            f.removeTestFiles()
        }
    }
}
