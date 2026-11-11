package dev.muntedcrocodile.filexplorer.workspace

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.io.File

/** Compilation only in this slice. Not Android filesystem/locking/fsync/SQLite/runtime proof. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class WorkspaceDeviceTest : InstrumentationTestCase() {
    private fun <T> Outcome<T>.value(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Workspace operation failed: ${failure.code}") }
    fun testRealLocalListingsReopenedPrivateStateAndSQLiteJobDelegation() = runBlocking {
        val root = File(instrumentation.targetContext.cacheDir, "workspace-${System.nanoTime()}").apply { mkdirs() }
        val user = File(root, "files").apply { mkdirs() }
        File(user, "bytes").writeText("actual bytes")
        val location = Location.Local(AbsolutePath(user.absolutePath))
        val registry = BackendRegistry(listOf(LocalStorageBackend()))
        val engine = DurableJobEngine.open(registry, SQLiteJobJournal(File(root, "jobs.sqlite")))
        val files = BackendFileWorkspace(registry, engine)
        var controller: WorkspaceController? = null
        try {
            controller = WorkspaceController.open(files, FileWorkspaceStore(File(root, "state").toPath())).value()
            val id = controller.openTab(location).value()
            val row = controller.state.value.tabs.single().listing.entries.single()
            controller.select(id, ListingRow.Item(row), true).value()
            controller.putBookmark(Bookmark("files", "Files", location)).value()
            controller.editTimestampFormat(id, "%F %T").value(); controller.savePreset("local", id).value()
            val job = controller.submit(OperationRequest.Checksum(controller.revalidateSelection(id).value(), ChecksumAlgorithm.SHA256)).value()
            controller.shutdown()
            // The application controller does not close an independently owned engine.
            controller = WorkspaceController.open(files, FileWorkspaceStore(File(root, "state").toPath())).value()
            assertEquals(location, controller.state.value.tabs.single().state.navigation.current)
            assertEquals(ListingStatus.UNLOADED, controller.state.value.tabs.single().listing.status)
            assertEquals(SelectionValidity.UNVERIFIED, controller.state.value.tabs.single().selected.single().validity)
            assertEquals("%F %T", controller.state.value.presets.single().settings.timestampFormat.pattern)
            assertTrue(controller.state.value.tabs.single().state.terminal is TerminalAvailability.Unavailable)
            withTimeout(10_000) { while (controller.jobs().value().first { it.id == job }.state != JobState.COMPLETED) delay(10) }
            assertEquals(1, controller.jobs().value().size)
        } finally { controller?.shutdown(); engine.shutdown(); root.deleteRecursively() }
    }
}
