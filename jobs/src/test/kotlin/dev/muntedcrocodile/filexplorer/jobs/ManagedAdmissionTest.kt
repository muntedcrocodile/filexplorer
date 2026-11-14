package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

/** Real native Local private reads + actual disk target/job journal. The remote projection
 * is a host fixture, not authenticated SMB/SFTP/DAV or Android execution evidence. */
class ManagedAdmissionTest {
    private companion object { val held=ArrayList<Any>() } // Isolated held case; exit is NOT retirement.
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.toString()) }
    private inner class Fixture {
        val root = Files.createTempDirectory("managed-job-admission-")
        val privateRoot = Files.createDirectory(root.resolve("private"))
        val user = Files.createDirectory(root.resolve("user"))
        val target = Files.writeString(user.resolve("target"), "original target")
        val gate = PrivateIoGate.open {}
        val member = gate.enrollRoot(privateRoot) {}
        val context = gate.initializeEvidence {}
        val journal = OwnedFileJobJournal.open(member) {}
        val protocol = InterpretedDiskBackend(user, RemoteProtocol.SMB3).apply { maxReadChunk = 32768 }
        val remote = OwnedInterpretedDiskBackend(protocol)
        var actualLocal: StorageBackend? = null
        var genericCalls = 0
        val local = object : StorageBackend by LocalStorageBackend() {
            override fun supportsPrivateOwnedStrictRead() = actualLocal?.supportsPrivateOwnedStrictRead() == true
            override suspend fun openReadPrivateOwnedStrict(request: StrictReadRequest, admission: PrivateReadAdmission, retain: (OwnedStrictRead) -> Unit) =
                checkNotNull(actualLocal).openReadPrivateOwnedStrict(request, admission, retain)
            override suspend fun inspect(location: Location): Outcome<DirectoryEntry> { genericCalls++; return checkNotNull(actualLocal).inspect(location) }
            override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> { genericCalls++; return checkNotNull(actualLocal).openRead(location, expected, offset) }
        }
        val registry = BackendRegistry(listOf(local, remote))
        lateinit var engine: DurableJobEngine
        suspend fun open() {
            var retained: ManagedContentCatalogSession? = null
            val factory = journal.managedInputs(context, { retained = it }, { ready ->
                assertSame(retained, ready)
                val routes = LocalPrivateReadRouter.create(gate, context); routes.register(ready)
                actualLocal = LocalStorageBackend.configuredPrivateOnly(gate, context, routes)
            })
            engine = DurableJobEngine.openManaged(registry, OwnedJobJournal(journal), factory)
        }
        fun request(input: PreparedManagedInput): OperationRequest.ReplaceContent {
            val row = protocol.entry(protocol.location(target))
            val source = ObservedPathSource(row.location, PathObservation.from(row), protocol.kind)
            val parent = protocol.entry(protocol.location(user)).let { ObservedPathDirectory(it.location, PathObservation.from(it)) }
            return OperationRequest.ReplaceContent(SourceObject(source.location, source.expected.evidence), input.seal.source.location, false,
                ObservedPathConsent(listOf(source), parent, Instant.EPOCH, ObservedPathLimits(maxBytes = 1_000_000), protocol.kind))
        }
        suspend fun done(id: JobId): JobSnapshot = withTimeout(30_000) {
            while (true) {
                val queried = engine.jobs()
                if (queried is Outcome.Failed) throw AssertionError("Actual worker failed: ${queried.failure}", engine.actualWorkerFailure())
                val job = (queried as Outcome.Success).value.single { it.id == id }
                if (job.state !in setOf(JobState.QUEUED, JobState.RUNNING)) return@withTimeout job
                delay(2)
            }
            error("unreachable")
        }
        suspend fun close() {
            engine.shutdown(); gate.closeAndJoin().ok()
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
        suspend fun disposeOriginal(actual:PreparedManagedInput) {
            withTimeout(5000){while(JournalCodec.decodeImage(journal.load()!!).managedInputs.single{it.ref==actual.seal.ref}.phase !in setOf(ManagedInputPhase.SEALED,ManagedInputPhase.SETTLED))delay(2)}
            engine.discardManagedInput(engine.reviewManagedInputDiscard(actual).ok(),ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
        }
    }
    @Test fun actualAtomicClaimTwoPrivateReadsAndFinalBytesSettleBeforeFutureInputSeal() = runBlocking {
        val f = Fixture(); f.open()
        f.protocol.maxReadChunk = 7 // Original short-frame regression: >4096 real durable journal replacements.
        try {
            val bytes = ByteArray(70_001) { (it % 251).toByte() }
            val prepared = f.engine.prepareManagedInput(bytes) {}.ok()
            val request = f.request(prepared)
            f.remote.beforeEffect = {
                val image = JournalCodec.decodeImage(f.journal.load()!!)
                val input = image.managedInputs.single(); val job = image.jobs.single()
                assertEquals(ManagedInputPhase.CLAIMED, input.phase); assertEquals(job.id, input.jobId)
                assertEquals(request, job.request); assertEquals(prepared.seal.source, input.source)
                assertEquals(listOf(ManagedReadPhase.CLOSE_CONFIRMED, ManagedReadPhase.OPEN), input.reads.map { it.phase })
                assertEquals("original target", Files.readString(f.target))
            }
            val id = f.engine.submitManagedInput(request, prepared).ok()
            val row = f.done(id)
            assertEquals(row.items.flatMap { it.failures }.toString(), JobState.COMPLETED, row.state)
            withTimeout(5000) {
                while (JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single().phase != ManagedInputPhase.SETTLED) delay(2)
            }
            assertArrayEquals(bytes, Files.readAllBytes(f.target)); assertEquals(1, f.remote.truncates)
            val input = JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single()
            assertEquals(id, input.jobId); assertTrue(input.futureReadsFrozen); assertTrue(input.jobScopeJoined)
            assertEquals(2, input.reads.size); assertEquals(2, input.reads.map { it.readId }.distinct().size)
            input.reads.forEach { assertEquals(ManagedReadPhase.CLOSE_CONFIRMED, it.phase); assertEquals(bytes.size.toLong(), it.observedBytes); assertTrue(it.eofObserved) }
            assertEquals(0, f.genericCalls)
            assertEquals(prepared.seal.sha256, row.items.single().observedPathResult!!.verification!!.digest.hex)
            assertTrue(f.engine.submitManagedInput(request, prepared) is Outcome.Failed)
            assertEquals(1, f.engine.jobs().ok().size)
            f.disposeOriginal(prepared)
        } finally { f.close() }
    }
    @Test fun copiedRequestAndFakeMarkerCannotEnterPrivateInputOrCreateQueueItems() = runBlocking {
        val f = Fixture(); f.open()
        try {
            val prepared = f.engine.prepareManagedInput("private input".toByteArray()) {}.ok()
            val request = f.request(prepared)
            assertEquals(FailureCode.DENIED, (f.engine.submit(request) as Outcome.Failed).failure.code)
            assertEquals(FailureCode.INVALID_INPUT, (f.engine.submitManagedInput(request, object : ManagedInputAdmission {}) as Outcome.Failed).failure.code)
            assertTrue(f.engine.jobs().ok().isEmpty()); assertEquals(0, f.remote.opens); assertEquals(0, f.genericCalls)
            assertEquals("original target", Files.readString(f.target))
            assertEquals(ManagedInputPhase.SEALED, JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single().phase)
            f.disposeOriginal(prepared)
        } finally { f.close() }
    }
    @Test fun eachAdmissionCapturesChosenPolicyWithoutChangingResidentEngineDefaultOrEarlierJobs() = runBlocking {
        val f = Fixture(); f.open()
        try {
            val first = f.engine.prepareManagedInput("one".toByteArray()) {}.ok()
            val chosen = f.engine.submitManagedInputWithPolicy(f.request(first), first, JobPolicy(MutationGuarantee.CHECKED)).ok()
            assertEquals(JobState.COMPLETED, f.done(chosen).state)
            f.disposeOriginal(first)
            val second = f.engine.prepareManagedInput("two".toByteArray()) {}.ok()
            val ordinary = f.engine.submitManagedInput(f.request(second), second).ok()
            assertEquals(JobState.COMPLETED, f.done(ordinary).state)
            val jobs = JournalCodec.decodeImage(f.journal.load()!!).jobs.associateBy { it.id }
            assertEquals(MutationGuarantee.CHECKED, jobs.getValue(chosen).guarantee)
            assertEquals(MutationGuarantee.CONDITIONAL, jobs.getValue(ordinary).guarantee)
            assertEquals("two", Files.readString(f.target)); assertEquals(0, f.genericCalls)
            f.disposeOriginal(second)
        } finally { f.close() }
    }
    @Test fun explicitNeverAdmittedDiscardFreezesBeforeUnlinkAndRetainsDurableReceipt() = runBlocking {
        val f=Fixture();f.open()
        try {
            val prepared=f.engine.prepareManagedInput("private recovery only".toByteArray()){}.ok()
            val input=java.nio.file.Path.of((prepared.seal.source.location as Location.Local).navigationPath.value)
            val before=f.journal.load()!!
            assertTrue(f.engine.inspectManagedInputDiscard(prepared.seal.ref) is Outcome.Failed)
            val review=f.engine.reviewManagedInputDiscard(prepared).ok()
            assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.facts.eligibility)
            assertArrayEquals(before,f.journal.load());assertTrue(Files.exists(input))
            assertTrue(f.engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,false)) is Outcome.Failed)
            assertArrayEquals(before,f.journal.load());assertTrue(Files.exists(input))
            val receipt=f.engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
            assertEquals(prepared.seal.ref,receipt.ref);assertFalse(Files.exists(input))
            assertEquals(receipt,f.engine.inspectManagedInputDiscard(receipt.ref).ok())
            val row=JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single()
            assertEquals(ManagedInputPhase.DISPOSED,row.phase);assertTrue(row.futureReadsFrozen)
            assertEquals(Instant.EPOCH,row.discardAcceptedAt);assertEquals(receipt.completedAt,row.discardCompletedAt)
            assertEquals(ManagedDiscardPhase.DISPOSED,review.snapshot().phase);assertEquals(receipt,review.snapshot().receipt)
            assertTrue(f.engine.submitManagedInput(f.request(prepared),prepared) is Outcome.Failed)
            assertTrue(f.engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)) is Outcome.Failed)
            assertEquals("original target",Files.readString(f.target));assertTrue(f.engine.jobs().ok().isEmpty())
        } finally { f.close() }
    }
    @Test fun verifiedCompletedDiscardRequiresActualFrozenReadersAndJoinedJobScope() = runBlocking {
        val f=Fixture();f.open()
        try {
            val bytes="verified target bytes".toByteArray()
            val prepared=f.engine.prepareManagedInput(bytes){}.ok()
            val id=f.engine.submitManagedInput(f.request(prepared),prepared).ok()
            assertEquals(JobState.COMPLETED,f.done(id).state)
            withTimeout(5000){while(JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single().phase!=ManagedInputPhase.SETTLED)delay(2)}
            val review=f.engine.reviewManagedInputDiscard(prepared).ok()
            assertEquals(ManagedDiscardEligibility.VERIFIED_COMPLETED_JOB,review.facts.eligibility)
            assertEquals(id,review.facts.actualJob);assertEquals(ManagedDiscardDestinationDurability.NOT_CONFIRMED,review.facts.destinationDurability)
            f.engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
            assertArrayEquals(bytes,Files.readAllBytes(f.target));assertEquals(1,f.remote.truncates)
            val original=JournalCodec.decodeImage(f.journal.load()!!)
            assertEquals(ManagedInputPhase.DISPOSED,original.managedInputs.single().phase)
            assertTrue(original.managedInputs.single().jobScopeJoined)
            assertTrue(original.managedInputs.single().reads.all { it.phase==ManagedReadPhase.CLOSE_CONFIRMED })
        } finally { f.close() }
    }
    @Test fun seventyExplicitDiscardsReclaimOnlyJoinedLiveSlotsAndPreserveOriginalHistory() = runBlocking {
        val f=Fixture();f.open()
        try {
            val receipts=ArrayList<ManagedInputDiscardReceipt>()
            repeat(70){n->
                val prepared=f.engine.prepareManagedInput("owned-$n".toByteArray()){}.ok()
                val review=f.engine.reviewManagedInputDiscard(prepared).ok()
                receipts+=f.engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH.plusSeconds(n.toLong()),true)).ok()
            }
            val image=JournalCodec.decodeImage(f.journal.load()!!)
            assertEquals(1,image.managedInputs.size);assertEquals(69,image.disposedInputs.size)
            assertEquals(receipts.dropLast(1),image.disposedInputs.map { it.receipt })
            assertTrue(image.disposedInputs.all { it.original.phase==ManagedInputPhase.DISPOSED && it.original.futureReadsFrozen })
            assertTrue(f.engine.jobs().ok().isEmpty());assertEquals("original target",Files.readString(f.target))
            try{JournalCodec.encodeImage(image,9);fail("No disposition history downgrade")}catch(_:IllegalArgumentException){}
        } finally { f.close() }
    }

    internal suspend fun unverifiedAttentionProof() {
        val f=Fixture();f.open()
        try {
            val prepared=f.engine.prepareManagedInput("keep recovery".toByteArray()){}.ok()
            val path=java.nio.file.Path.of((prepared.seal.source.location as Location.Local).navigationPath.value)
            val review=f.engine.reviewManagedInputDiscard(prepared).ok()
            val fake=object:ManagedInputDiscardReview {
                override val facts=review.facts
                override fun snapshot()=review.snapshot()
            }
            assertTrue(f.engine.discardManagedInput(fake,ManagedInputDiscardChoice(Instant.EPOCH,true)) is Outcome.Failed)
            f.remote.beforeEffect={throw java.io.IOException("Controlled failure before target effect")}
            val id=f.engine.submitManagedInput(f.request(prepared),prepared).ok()
            assertEquals(JobState.NEEDS_ATTENTION,f.done(id).state)
            withTimeout(5000){while(JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single().phase!=ManagedInputPhase.SETTLED)delay(2)}
            assertTrue(f.engine.reviewManagedInputDiscard(prepared) is Outcome.Failed)
            assertTrue(f.engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)) is Outcome.Failed)
            assertTrue(Files.exists(path));assertEquals("original target",Files.readString(f.target))
            try{f.engine.shutdown();fail("Unverified original input must retain its issuer journal")}catch(_:java.io.IOException){}
            assertNotNull(f.journal.load())
        } finally { held+=f } // No close/reset/delete: actual unresolved source and journal remain held.
    }
    @Test fun copiedHistoricalImageReopensOnlyAsFactsWithoutReconstructingOriginalAdmissionOrAnyBackendEffect() = runBlocking {
        val f=Fixture();f.open()
        try {
            val prepared=f.engine.prepareManagedInput("first".toByteArray()){}.ok()
            val review=f.engine.reviewManagedInputDiscard(prepared).ok()
            val receipt=f.engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
            // Next preparation moves actual joined disposition into durable history.
            val second=f.engine.prepareManagedInput("retained second".toByteArray()){}.ok()
            val historicalImage=f.journal.load()!!
            f.disposeOriginal(second) // Genuine actual Native/durable ACK before healthy fixture closure.
            f.engine.shutdown();f.gate.closeAndJoin().ok()
            val gate=PrivateIoGate.open{}
            try {
                val journal=OwnedFileJobJournal.open(gate.enrollRoot(f.privateRoot){}){}
                // HOST historical-image fixture, NOT process-death recovery or
                // permission to roll production history back/adopt any source.
                journal.save(historicalImage)
                val reopened=DurableJobEngine.open(BackendRegistry(emptyList()),journal)
                try {
                    val image=JournalCodec.decodeImage(journal.load()!!)
                    assertEquals(receipt,image.disposedInputs.single().receipt)
                    assertEquals(receipt,reopened.inspectManagedInputDiscard(receipt.ref).ok())
                    assertEquals(ManagedInputPhase.UNKNOWN,image.managedInputs.single().phase)
                    assertTrue(reopened.reviewManagedInputDiscard(prepared) is Outcome.Failed)
                    assertTrue(reopened.submitManagedInput(f.request(prepared),prepared) is Outcome.Failed)
                    assertTrue(reopened.jobs().ok().isEmpty());assertEquals(0,f.remote.opens)
                } finally { reopened.shutdown() }
                gate.closeAndJoin().ok()
            } finally { gate.closeAndJoin() }
        } finally { f.close() }
    }

    @Test fun cancelledUnusedReviewsReleaseOnlyReviewCapacityAndNeverInputBytes()=runBlocking{
        val f=Fixture();f.open()
        try{
            val prepared=f.engine.prepareManagedInput("keep recovery bytes".toByteArray()){}.ok()
            repeat(100){
                val review=f.engine.reviewManagedInputDiscard(prepared).ok()
                assertTrue(f.engine.closeManagedInputDiscardReview(review).ok())
                assertFalse(f.engine.closeManagedInputDiscardReview(review).ok())
                assertTrue(f.engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)) is Outcome.Failed)
                assertEquals(prepared.seal.sha256,f.engine.inspectManagedInput(prepared).ok().sha256)
            }
            assertTrue(f.engine.jobs().ok().isEmpty())
            assertEquals(ManagedPreparationPhase.SEALED,f.engine.managedInputs().ok().single().phase)
            assertEquals(0,f.genericCalls)
            f.disposeOriginal(prepared)
        }finally{f.close()}
    }

}

class ManagedAdmissionAttentionTest {
    @Test fun unverifiedAttentionAndForgedReviewCannotAuthorizePrivateDiscard()=runBlocking {
        ManagedAdmissionTest().unverifiedAttentionProof()
    }
}
