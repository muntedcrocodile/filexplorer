package dev.muntedcrocodile.filexplorer.runtime

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.operations.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files
import java.time.Instant

/** Android/SQLite/Local composition SOURCES and compilation only; no device execution claimed. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class ApplicationJobCustodyDeviceTest : InstrumentationTestCase() {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    fun testExplicitObservedCopyUsesActualSQLiteOwnerAndRetainsExactResultsAcrossReopen() = runBlocking {
        val base = instrumentation.targetContext
        val root = Files.createTempDirectory(base.noBackupFilesDir.toPath(), "custody-instrumentation-").toFile()
        val context = object : ContextWrapper(base) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = root
        }
        val owner = ApplicationRuntimeOwner(RuntimeAssembly.android(context))
        try {
            val user = File(root, "user").apply { mkdir() }
            val source = File(user, "input β").apply { writeBytes(byteArrayOf(0, -1, 10, 13, 42)) }
            val output = File(user, "output").apply { mkdir() }
            fun location(file: File) = Location.Local(AbsolutePath(file.absolutePath))
            val runtime = owner.open().ok()
            val id = runtime.withServices {
                val original = files.inspect(location(source)).ok(); val parent = files.inspect(location(output)).ok()
                val review = operations!!.prepare(OperationOffer.Copy(listOf(original), parent,
                    options = TransferOptions(CopyVerification.SHA256_READ_BACK, false, false)), OperationAssurance.ObservedPath(Instant.now())).ok()
                assertEquals(MutationGuarantee.CONDITIONAL, review.newJobPolicy.mutationGuarantee)
                assertEquals(original.evidence, review.request.observedPathConsent()!!.sources.single().expected.evidence)
                operations!!.submit(review).ok()
            }
            val job = withTimeout(15_000) {
                var snapshot: JobSnapshot
                do { delay(10); snapshot = runtime.withServices { files.jobs().ok().single { it.id == id } } }
                while (snapshot.state in setOf(JobState.QUEUED, JobState.RUNNING))
                snapshot
            }
            assertEquals(JobState.COMPLETED, job.state)
            assertEquals(ObservedPathDurability.NOT_CONFIRMED, job.items.single().observedPathResult!!.durability)
            assertEquals(setOf(source.name), output.listFiles()!!.map { it.name }.toSet())
            assertTrue(source.readBytes().contentEquals(File(output, source.name).readBytes()))
            owner.shutdown().ok(); assertEquals(ApplicationCustodyPhase.EMPTY, owner.inspectJobCustody().ok().phase)
            val reopened = owner.open().ok()
            assertEquals(job.request, reopened.withServices { files.jobs().ok().single { it.id == id }.request })
            assertEquals(JobState.COMPLETED, reopened.withServices { files.jobs().ok().single { it.id == id }.state })
        } finally { owner.shutdown(); root.deleteRecursively() }
    }
}
