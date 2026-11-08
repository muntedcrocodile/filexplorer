package dev.muntedcrocodile.filexplorer.editor

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.io.File

/** Compiled only in this slice. Parent owns any future Android execution. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class EditorDeviceTest : InstrumentationTestCase() {
    private fun <T> value(result: Outcome<T>): T = when (result) { is Outcome.Success -> result.value; is Outcome.Failed -> error(result.failure.message) }
    fun testPrivateDraftReopenAndByteExactLocalSaveThroughWorkspace() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir, "editor-${System.nanoTime()}").apply { mkdirs() }
        val registry = BackendRegistry(listOf(LocalStorageBackend()))
        val engine = DurableJobEngine.open(registry, SQLiteJobJournal(File(root, "jobs.sqlite")), JobPolicy(MutationGuarantee.CHECKED))
        val workspace = BackendFileWorkspace(registry, engine)
        var editor = EditorService(workspace, FileDraftStore(File(root, "drafts").toPath()))
        try {
            val format = TextFormat("UTF-16LE", ByteOrderMark.UTF16_LE)
            val target = File(root, "document").apply { writeBytes(TextCodec.encode("a\r\nβ\nlast\r", format)) }
            val opened = value(editor.open(Location.Local(AbsolutePath(target.absolutePath)))) as OpenedDocument.Editable
            value(editor.edit(opened.id, TextRange(0, 1), "A"))
            assertTrue(editor.save(opened.id) is Outcome.Failed)
            editor.close()
            editor = EditorService(workspace, FileDraftStore(File(root, "drafts").toPath()))
            assertEquals("A\r\nβ\nlast\r", value(editor.snapshot(opened.id)).text)
            value(editor.save(opened.id, SavePolicy.EXPLICIT_NON_ATOMIC_RISK))
            val saved = withTimeout(15_000) {
                var snapshot: EditorSnapshot
                do { delay(10); snapshot = value(editor.reconcileSave(opened.id)) } while (snapshot.save?.state == SaveState.TRACKING_JOB)
                snapshot
            }
            assertEquals(SaveState.COMPLETED, saved.save!!.state)
            assertTrue(target.readBytes().contentEquals(TextCodec.encode("A\r\nβ\nlast\r", format)))
            assertFalse(saved.dirty)
            editor.close()
            editor = EditorService(workspace, FileDraftStore(File(root, "drafts").toPath()))
            assertEquals(SaveState.COMPLETED, value(editor.snapshot(opened.id)).save!!.state)
        } finally { editor.close(); engine.shutdown(); root.deleteRecursively() }
    }
}
