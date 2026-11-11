package dev.muntedcrocodile.filexplorer.runtime

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.FileXplorerApplication
import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.OpenedDocument
import dev.muntedcrocodile.filexplorer.editor.TextRange
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import dev.muntedcrocodile.filexplorer.search.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files

/** Instrumentation SOURCES/compilation only. No Android/SQLite/provider/fsync execution claimed. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class ApplicationCompositionDeviceTest : InstrumentationTestCase() {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error("Composition failed: ${failure.code}") }
    private fun location(file: File) = Location.Local(AbsolutePath(file.absolutePath))
    private suspend fun done(runtime: ApplicationRuntime, id: JobId) = withTimeout(15_000) {
        var snapshot: JobSnapshot
        do { delay(10); snapshot = runtime.withServices { files.jobs().ok().single { it.id == id } } }
        while (snapshot.state in setOf(JobState.QUEUED, JobState.RUNNING, JobState.CANCELLING))
        snapshot
    }
    private fun isolatedContext(): Pair<Context, File> {
        val base = instrumentation.targetContext
        val root = Files.createTempDirectory(base.noBackupFilesDir.toPath(), "composition-device-").toFile()
        return object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = root
        } to root
    }
    fun testApplicationConstructionAndPlatformPortsDoNotOpenRuntimeOrAcquireGrants() = runBlocking {
        val app = instrumentation.targetContext.applicationContext as FileXplorerApplication
        assertEquals(RuntimePhase.CLOSED, app.runtime.state.value.phase)
        val grants = app.access.persistedGrants()
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, app.access.allFilesSettingsIntent().action)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, app.access.treePickerIntent().action)
        assertFalse(app.access.allFilesPermissionDeclared()) // permission/Activity request flow is a follow-on
        app.access.allFilesSignal() // actual OS signal, not a claim of exhaustive visibility
        assertEquals(grants, app.access.persistedGrants())
        assertEquals(RuntimePhase.CLOSED, app.runtime.state.value.phase)
    }
    fun testRealSQLiteLocalSafCompositionDraftSearchArchiveCopyAndReconstruction() = runBlocking {
        val (context, root) = isolatedContext()
        val owner = ApplicationRuntimeOwner(RuntimeAssembly.android(context))
        try {
            val user = File(root, "fixtures").apply { mkdir() }
            val input = File(user, "input.txt").apply { writeText("real UTF8 β\r\nsecond\n") }
            val destination = File(user, "destination").apply { mkdir() }
            var runtime = owner.open(RuntimeConfiguration(jobs = JobPolicy(MutationGuarantee.CHECKED))).ok()
            val tab = runtime.withServices { workspace.openTab(location(user)).ok() }
            val draft = runtime.withServices { (editor.open(location(input)).ok() as OpenedDocument.Editable).id }
            runtime.withServices { editor.edit(draft, TextRange(0, 4), "EDIT").ok() }
            val matches = mutableListOf<Location>()
            runtime.withServices {
                val summary = search.search(SearchRequest(location(user), NameQuery.Literal("input.txt"))) {
                    if (it is SearchEvent.Match) matches += it.value.entry.location
                }.ok()
                assertTrue(summary.complete); assertEquals(listOf(location(input)), matches)
                assertTrue(terminal is TerminalAvailability.Unavailable)
                assertTrue(remoteBackends is CapabilitySupport.Unavailable)
            }
            val source = runtime.withServices { files.inspect(location(input)).ok().let { SourceObject(it.location, it.evidence) } }
            val binding = runtime.withServices { files.inspect(location(destination)).ok().let { DirectoryBinding(DirectoryIdentity(it.location, it.evidence.objectToken!!)) } }
            val handle = runtime.withServices { archives.create(listOf(CreationSource("input.txt", source)), ArchiveFormat.ZIP, "prepared.zip", ArchiveConsent.EXPLICIT_STAGING) }
            val job = runtime.withServices { archives.submitCopy(handle, location(destination), binding).ok() }
            assertEquals(JobState.COMPLETED, done(runtime, job).state)
            val retained = runtime.withServices { archives.retained().single() }
            assertEquals(binding, retained.request.expectedDestinationDirectory)
            val privateInput = (retained.request.sources.single().location as Location.Local).navigationPath.value
            assertTrue(File(privateInput).readBytes().contentEquals(File(destination, "prepared.zip").readBytes()))
            assertEquals(MutationGuarantee.CHECKED, runtime.withServices { submittedPolicy(job).ok().mutationGuarantee })
            runtime.withServices { archives.releaseCompleted(handle).ok() }
            owner.shutdown().ok()
            runtime = owner.open().ok() // new admissions CONDITIONAL; old actual completed job remains unchanged
            runtime.withServices {
                assertEquals(MutationGuarantee.CONDITIONAL, newJobPolicy.mutationGuarantee)
                assertTrue(submittedPolicy(job) is Outcome.Failed) // restored policy is not relabelled
                assertEquals(JobState.COMPLETED, files.jobs().ok().single().state)
                assertEquals(tab, workspace.state.value.tabs.single().state.id)
                assertEquals("EDIT UTF8 β\r\nsecond\n", editor.snapshot(draft).ok().text)
                assertTrue(archives.retained().isEmpty())
            }
            assertEquals("real UTF8 β\r\nsecond\n", input.readText())
        } finally { owner.shutdown().ok(); root.deleteRecursively() }
    }
    fun testMissingPreviouslyOwnedSQLiteFailsWithoutEmptyReset() = runBlocking {
        val (context, root) = isolatedContext()
        val owner = ApplicationRuntimeOwner(RuntimeAssembly.android(context))
        try {
            owner.open().ok(); owner.shutdown().ok()
            val database = File(root, "runtime-v1/jobs/jobs.sqlite")
            assertTrue(database.delete())
            assertTrue(owner.open() is Outcome.Failed); assertEquals(RuntimePhase.FAILED, owner.state.value.phase)
            assertFalse(database.exists()); assertTrue(owner.shutdown() is Outcome.Failed)
        } finally { root.deleteRecursively() }
    }
}
