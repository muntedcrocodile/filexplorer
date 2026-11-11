package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.operations.*
import dev.muntedcrocodile.filexplorer.connections.CredentialKeys
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.*
import java.time.Instant
import javax.crypto.SecretKey

class RuntimeJobCustodyTest {
    private fun <T> Outcome<T>.ok(): T = (this as Outcome.Success).value
    private inner class Fixture {
        val parent = Files.createTempDirectory("runtime-job-custody-"); val root = parent.resolve("runtime")
        val user = Files.createDirectory(parent.resolve("user")); val output = Files.createDirectory(user.resolve("out"))
        val path = Files.writeString(user.resolve("input"), "external source remains")
        val backend = RuntimeObservedDiskBackend(user)
        var failSave = false; var closes = 0; var queued: ByteArray? = null
        val keys = object : CredentialKeys {
            override fun create(id: String): SecretKey = error("No implicit crypto")
            override fun existing(id: String): SecretKey = error("No implicit crypto")
        }
        fun assembly(checkpoint: suspend (String) -> Unit = {}, beforeClose: suspend (String) -> Unit = {}) = RuntimeAssembly({ root }, { listOf(backend) }, { directory ->
            val disk = FileJobJournal(directory.resolve("host"))
            object : JobJournal {
                var saves = 0
                override fun load() = disk.load()
                override fun save(bytes: ByteArray) { if (failSave) throw IOException("Injected private persistence failure"); disk.save(bytes)
                    // Actual queue bytes, not a fabricated recovery record.
                    if (++saves == 2 && queued == null) queued = bytes.copyOf()
                }
                override fun close() { closes++; disk.close() }
            }
        }, keys, checkpoint = checkpoint, beforeClose = beforeClose)
        fun offer() = OperationOffer.Copy(listOf(backend.entry(backend.location(path))), backend.entry(backend.location(output)),
            options = TransferOptions(CopyVerification.SHA256_READ_BACK, false, false))
        fun explicit() = OperationAssurance.ObservedPath(Instant.EPOCH)
        suspend fun poison(owner: ApplicationRuntimeOwner) { withTimeout(5000) { while (owner.inspectJobCustody().ok().owner?.admissionOpen == true) delay(2) } }
        fun cleanup() { Files.walk(parent).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    @Test fun failedRuntimeServicesRetainIndependentEngineInspectionAndGateReplacementUntilExactAck() = runBlocking {
        val f = Fixture(); val owner = ApplicationRuntimeOwner(f.assembly())
        try {
            val runtime = owner.open().ok(); assertTrue(runtime.withServices { remotes != null })
            f.backend.beforeRetain = { f.failSave = true }
            val id = runtime.withServices { val model = operations!!; model.submit(model.prepare(f.offer(), f.explicit()).ok()).ok() }
            f.poison(owner)
            assertTrue(owner.shutdown() is Outcome.Failed); assertEquals(RuntimePhase.FAILED, owner.state.value.phase)
            assertTrue(owner.open() is Outcome.Failed)
            val actual = owner.inspectJobCustody(1000).ok()
            assertEquals(id, actual.owner!!.unconfirmed.entries.single().job)
            assertEquals(f.backend.location(f.output.resolve("input")), actual.owner.unconfirmed.entries.single().location)
            try { runtime.withServices { files.jobs() }; fail() } catch (_: RuntimeUnavailable) { }
            assertTrue(owner.shutdown() is Outcome.Failed); assertEquals(1, f.closes)
            owner.acknowledgeJobAddressFacts(actual, AddressFactDisposition.ADDRESS_FACTS_ONLY).ok()
            owner.shutdown().ok(); assertEquals(RuntimePhase.CLOSED, owner.state.value.phase)
            f.failSave = false; f.backend.beforeRetain = null
            val replacement = owner.open().ok()
            assertEquals(JobState.NEEDS_ATTENTION, replacement.withServices { files.jobs().ok().single().state })
            assertEquals(1, f.backend.createCalls); assertEquals(0, f.backend.writerOpens)
            assertEquals("external source remains", Files.readString(f.path))
        } finally { owner.shutdown(); f.cleanup() }
    }
    @Test fun cancelledRecoveryWithCapturedPoisonedUriCannotResetOwnerClosedOrLoseCustody() = runBlocking {
        val f = Fixture(); val first = ApplicationRuntimeOwner(f.assembly())
        var next: ApplicationRuntimeOwner? = null
        try {
            val entered = CompletableDeferred<Unit>(); f.backend.beforeCreate = { entered.complete(Unit); awaitCancellation() }
            val runtime = first.open().ok()
            runtime.withServices { operations!!.submit(operations!!.prepare(f.offer(), f.explicit()).ok()).ok() }
            entered.await(); first.shutdown().ok()
            assertFalse(Files.exists(f.output.resolve("input")))
            FileJobJournal(f.root.resolve("jobs/host")).use { it.save(f.queued!!) }
            f.backend.beforeCreate = null
            val captured = CompletableDeferred<Unit>()
            f.backend.beforeRetain = { f.failSave = true; captured.complete(Unit) }
            val assembly = f.assembly(checkpoint = { if (it == "jobs") awaitCancellation() })
            val owner = ApplicationRuntimeOwner(assembly); next = owner
            val opening = launch { owner.open() }; captured.await(); f.poison(owner)
            opening.cancelAndJoin()
            assertTrue(opening.isCancelled); assertEquals(RuntimePhase.FAILED, owner.state.value.phase)
            assertTrue(owner.open() is Outcome.Failed); assertTrue(owner.shutdown() is Outcome.Failed)
            val facts = owner.inspectJobCustody(1000).ok(); assertTrue(facts.owner!!.quiescent); assertTrue(facts.owner.journalCloseConfirmed)
            assertEquals(f.backend.location(f.output.resolve("input")), facts.owner.unconfirmed.entries.single().location)
            owner.acknowledgeJobAddressFacts(facts, AddressFactDisposition.ADDRESS_FACTS_ONLY).ok()
            owner.shutdown().ok(); assertEquals(RuntimePhase.CLOSED, owner.state.value.phase)
            assertEquals("external source remains", Files.readString(f.path))
        } finally { first.shutdown(); next?.shutdown(); f.cleanup() }
    }
    @Test fun cancellationPlusActualCleanupFailureKeepsFailedOwnerEvenAfterMetadataInspection() = runBlocking {
        val f = Fixture(); var failClose = true; val primary = CancellationException("Injected opening cancellation")
        val owner = ApplicationRuntimeOwner(f.assembly(checkpoint = { if (it == "jobs") throw primary }, beforeClose = { if (it == "jobs" && failClose) error("Injected cleanup failure") }))
        var captured: CancellationException? = null
        try {
            withContext(Dispatchers.IO) { try { owner.open(); fail() } catch (cancel: CancellationException) { captured = cancel } }
            assertTrue(generateSequence<Throwable>(captured!!) { it.cause }.any { it === primary })
            assertEquals(RuntimePhase.FAILED, owner.state.value.phase)
            val facts = owner.inspectJobCustody(1000).ok(); assertNotNull(facts.owner); assertFalse(facts.owner!!.journalCloseConfirmed)
            assertTrue(owner.acknowledgeJobAddressFacts(facts, AddressFactDisposition.ADDRESS_FACTS_ONLY) is Outcome.Failed)
            assertTrue(owner.shutdown() is Outcome.Failed); assertTrue(owner.open() is Outcome.Failed)
        } finally {
            failClose = false; (retainedOwnership(captured!!)!!.ownership as ResourceStack).close()
            assertEquals(RuntimePhase.FAILED, owner.state.value.phase); f.cleanup()
        }
    }
    @Test fun unknownAdmissionRequestAndReadonlyReconcileStayVisibleAfterServicesClose() = runBlocking {
        val f = Fixture(); val owner = ApplicationRuntimeOwner(f.assembly())
        try {
            f.backend.reportIds = true
            val runtime = owner.open().ok()
            val review = runtime.withServices { operations!!.prepare(f.offer(), f.explicit()).ok() }
            Files.move(f.path, f.user.resolve("original-retained")); Files.writeString(f.path, "replacement")
            assertTrue(runtime.withServices { operations!!.submit(review) } is Outcome.Failed)
            assertTrue(owner.shutdown() is Outcome.Failed)
            val original = owner.operationAdmissions().ok().single()
            assertEquals(review.request, original.request)
            assertEquals(review.originalSources, original.originalSources)
            assertEquals(dev.muntedcrocodile.filexplorer.operations.AdmissionPhase.UNKNOWN, original.phase)
            assertTrue(owner.reconcileOperationAdmission(original.attempt) is Outcome.Failed)
            assertEquals(1, owner.inspectJobCustody().ok().pendingAdmissions)
            assertTrue(owner.open() is Outcome.Failed); assertEquals(0, f.backend.createCalls)
            assertEquals("external source remains", Files.readString(f.user.resolve("original-retained")))
        } finally { owner.shutdown(); f.cleanup() }
    }

}
