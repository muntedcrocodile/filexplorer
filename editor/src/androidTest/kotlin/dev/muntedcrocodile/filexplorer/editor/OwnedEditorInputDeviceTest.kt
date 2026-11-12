package dev.muntedcrocodile.filexplorer.editor

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths

/** Compiled ONLY. Actual Android private NIO/force/permissions/SHA + Local evidence path;
 * this does not execute or assert a concrete owned observed-read/provider/protocol backend. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class OwnedEditorInputDeviceTest : InstrumentationTestCase() {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Private fixture failed ${failure.code}") }
    fun testOwnedPrivateInputFrozenBytesPositiveLocalEvidenceAndReopenedCustody() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir,"owned-input-${System.nanoTime()}").apply { check(mkdirs()) }
        var store: FileDraftStore? = null
        try {
            val state = File(root,"drafts").toPath(); val original = "private UTF8 café\r\n".toByteArray()
            val caller = original.copyOf(); var opening: DraftStoreOpening? = null
            store = FileDraftStore.open(state) {
                opening=it
                assertFalse(Files.exists(state))
                assertEquals(EditorOpeningState.OPENING,it.snapshot().state)
                assertEquals(EditorStoreExclusion.NOT_ACQUIRED,it.snapshot().exclusion)
            }
            assertEquals(EditorOpeningState.OPEN,opening!!.snapshot().state)
            assertTrue(opening!!.snapshot().ownerChannelRetained)
            var owner: OwnedEditorInput? = null
            val input = store.stageOwned(caller) { owner = it; caller.fill(0) }
            assertTrue(caller.all { it == 0.toByte() }); assertEquals(EditorInputPhase.SEALED,owner!!.snapshot().phase)
            val workspace = BackendFileWorkspace(BackendRegistry(listOf(LocalStorageBackend())))
            val actual = workspace.inspect(input.location).ok()
            assertEquals(input.location,actual.location); assertEquals(Metadata.Reported(EntryType.REGULAR_FILE),actual.metadata.type)
            assertNotNull(actual.evidence.objectToken); assertNotNull(actual.evidence.revisionToken)
            assertEquals(input.bytes,actual.evidence.sizeBytes.valueOrNull())
            assertTrue(original.contentEquals(Files.readAllBytes(Paths.get((input.location as Location.Local).navigationPath.value))))
            store.validate(input); store.close()
            assertEquals(EditorOpeningState.CLOSED,opening!!.snapshot().state)
            assertFalse(opening!!.snapshot().ownerChannelRetained)
            store = FileDraftStore.open(state) { opening=it }
            val reopened = store.inputPreparations().single(); assertTrue(reopened.recovered); assertEquals(input,reopened.input)
            store.validate(input)
        } finally { store?.close(); root.deleteRecursively() }
    }
}
