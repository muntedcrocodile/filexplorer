package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.*
import java.security.MessageDigest
import java.time.Instant

class EditorInputLedgerTest {
    private fun <T> Outcome<T>.ok():T = when(this) {
        is Outcome.Success -> value
        is Outcome.Failed -> error("Fixture failed ${failure.code}: ${failure.message}")
    }
    private inner class Fixture {
        val root=Files.createTempDirectory("editor-input-ledger-")
        val target=Files.writeString(root.resolve("source"),"old ledger café\n")
        val disk=DiskBackend()
        val port=ObservedSaveDiskBackend(disk,target).apply { reportAccess=false }
        val registry=BackendRegistry(listOf(port))
        lateinit var engine:DurableJobEngine
        lateinit var files:OwnedReadDiskWorkspace
        lateinit var store:FileDraftStore
        lateinit var editor:EditorService
        var id:DraftId by kotlin.properties.Delegates.notNull()
        suspend fun start() {
            engine=DurableJobEngine.open(registry,FileJobJournal(root.resolve("jobs")),JobPolicy())
            files=OwnedReadDiskWorkspace(disk,BackendFileWorkspace(registry,engine)).apply { reportAccess=false }
            store=FileDraftStore(root.resolve("drafts")); editor=EditorService(files,store)
            val e=files.observation(disk.location(target))
            id=editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(e.location,PathObservation.from(e)),Instant.EPOCH,1024)).ok()
        }
        suspend fun consent():ObservedPathConsent {
            val e=files.observation(disk.location(target)); val parent=files.inspect(disk.location(root)).ok()
            return ObservedPathConsent(listOf(ObservedPathSource(e.location,PathObservation.from(e))),
                ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=4096))
        }
        suspend fun prepare()=editor.prepareObservedSave(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent()).ok()
        suspend fun complete(prepared:PreparedObservedSave):EditorSnapshot {
            editor.submitObservedSave(prepared){files.submit(it)}.ok()
            return withTimeout(10000) {
                var snapshot:EditorSnapshot
                do { delay(5); snapshot=editor.reconcileSave(id).ok() }
                while(snapshot.save!!.state !in setOf(SaveState.COMPLETED,SaveState.NEEDS_ATTENTION))
                assertEquals(SaveState.COMPLETED,snapshot.save!!.state); snapshot
            }
        }
        suspend fun reopen() {
            editor.close(); store=FileDraftStore(root.resolve("drafts")); editor=EditorService(files,store)
        }
        fun inputPath(p:PreparedObservedSave)=Paths.get((p.inputSource.location as Location.Local).navigationPath.value)
    }
    private suspend fun fixture(block:suspend(Fixture)->Unit) {
        val f=Fixture()
        try { f.start(); block(f) }
        finally { f.editor.close(); f.engine.shutdown(); f.root.toFile().deleteRecursively() }
    }

    @Test fun preparedAuthorityReopensWithExactContextAndOpaqueReviewButNoDisposition()=runBlocking { fixture { f ->
        f.editor.edit(f.id,TextRange(0,3),"original prepared secret-free fixture").ok()
        val prepared=f.prepare(); val authority=f.store.inputAuthority(prepared.attempt.input.id)!!
        assertEquals(prepared.request,authority.request)
        assertEquals(f.editor.snapshot(f.id).ok().observedOrigin!!.read,authority.opening)
        assertEquals(prepared.inputSource,authority.authorization.inputSource)
        val encoded=DraftCodec.encodeInputAuthority(authority)
        assertFalse(String(encoded,Charsets.ISO_8859_1).contains("original prepared secret-free fixture"))
        f.reopen()
        val reopened=f.store.inputAuthority(prepared.attempt.input.id)!!
        assertTrue(authority.sameContext(reopened)); assertEquals(authority.request,reopened.request)
        val review=f.editor.reviewPrivateInputDisposition(prepared.attempt.input.id).ok()
        assertTrue(review.facts.recovered); assertFalse(review.neverInvokedByThisService)
        assertFalse(review.facts.toString().contains(f.root.toString()))
        assertEquals(FailureCode.UNSUPPORTED,(f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)) as Outcome.Failed).failure.code)
        try { f.store.release(prepared.attempt.input); fail("Legacy release bypassed missing consumer barrier") }
        catch(error:EditorFailure) { assertEquals(FailureCode.UNSUPPORTED,error.failure.code) }
        assertTrue(Files.exists(f.inputPath(prepared))); assertTrue(f.files.jobs().ok().isEmpty())
    } }

    @Test fun copiedPreparedRequestHasActualOtherConsumerEvenWhenOwnGatewayNeverEntered()=runBlocking { fixture { f ->
        f.editor.edit(f.id,TextRange(0,3),"copied").ok(); val prepared=f.prepare()
        // This real ordinary facade admission bypasses the producer's one-use CAS.
        val other=f.files.submit(prepared.request).ok()
        withTimeout(10000) { while(f.files.jobs().ok().single{it.id==other}.state!=JobState.COMPLETED)delay(5) }
        assertEquals("copied ledger café\n",Files.readString(f.target))
        assertEquals(SaveState.PREPARED,f.editor.snapshot(f.id).ok().save!!.state)
        val review=f.editor.reviewPrivateInputDisposition(prepared.attempt.input.id).ok()
        assertTrue("This fact covers only this service, not other consumers",review.neverInvokedByThisService)
        assertEquals(FailureCode.UNSUPPORTED,(f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)) as Outcome.Failed).failure.code)
        assertTrue(Files.exists(f.inputPath(prepared))); assertEquals(PrivateInputPhase.PREPARED,f.editor.privateInputLedger().single().phase)
    } }

    @Test fun actualCompletedReceiptsSurviveNewerSaveAndReopenedFileJournalWithoutRelease()=runBlocking { fixture { f ->
        f.editor.edit(f.id,TextRange(0,3),"first").ok(); val first=f.prepare(); val completed=f.complete(first)
        val firstJob=completed.save!!.jobId!!; val firstBytes=Files.readAllBytes(f.inputPath(first))
        f.editor.edit(f.id,TextRange(0,5),"second").ok(); val second=f.prepare(); f.complete(second)
        assertEquals("second ledger café\n",Files.readString(f.target))
        f.editor.close(); f.engine.shutdown()
        f.engine=DurableJobEngine.open(f.registry,FileJobJournal(f.root.resolve("jobs")),JobPolicy())
        f.files=OwnedReadDiskWorkspace(f.disk,BackendFileWorkspace(f.registry,f.engine)).apply{reportAccess=false}
        f.store=FileDraftStore(f.root.resolve("drafts")); f.editor=EditorService(f.files,f.store)
        val entries=f.editor.privateInputLedger(); assertEquals(2,entries.size)
        val retained=entries.single{it.inputId==first.attempt.input.id}
        assertEquals(firstJob,retained.actualJob); assertEquals(JobState.COMPLETED,retained.jobState)
        assertTrue(retained.hasFinalByteReceipt); assertEquals(PrivateInputPhase.COMPLETED,retained.phase)
        val authority=f.store.inputAuthority(retained.inputId)!!
        assertEquals(first.request,authority.request); assertEquals(first.attempt.input.digest,authority.verification!!.digest)
        assertEquals(first.request,f.files.jobs().ok().single{it.id==firstJob}.request)
        assertArrayEquals(firstBytes,Files.readAllBytes(f.inputPath(first)))
        val review=f.editor.reviewPrivateInputDisposition(retained.inputId).ok()
        assertEquals(FailureCode.UNSUPPORTED,(f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)) as Outcome.Failed).failure.code)
        assertTrue(Files.exists(f.inputPath(second))); assertEquals(second.attempt.input,f.editor.snapshot(f.id).ok().save!!.input)
    } }

    @Test fun failedNewAuthorityCommitPreservesSoleOldAttemptAndRetainsActualNewInput()=runBlocking { fixture { f ->
        val first=f.prepare(); val completed=f.complete(first); f.editor.close()
        f.store=FileDraftStore(f.root.resolve("drafts"))
        val failing=object:DraftStore by f.store {
            override suspend fun recordInputAuthority(authority:EditorInputAuthority) {
                if(authority.phase==PrivateInputPhase.PREPARED)throw java.io.IOException("Controlled authority acknowledgement failure")
                f.store.recordInputAuthority(authority)
            }
        }
        f.editor=EditorService(f.files,failing); f.editor.edit(f.id,TextRange(0,3),"next").ok()
        val result=f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent())
        assertEquals(FailureCode.IO,(result as Outcome.Failed).failure.code)
        assertEquals(completed.save,f.store.load(f.id)!!.save)
        assertEquals(1,f.files.jobs().ok().size); assertEquals(2,f.editor.inputPreparationAttention().size)
        val held=f.editor
        try{held.close();fail("Unacknowledged editor ledger retired")}catch(error:EditorFailure){assertEquals(FailureCode.CONFLICT,error.failure.code)}
        // Controlled pre-store failure: the fixture separately closes the known
        // concrete legacy primary, without claiming the old Editor has retired.
        f.store.close();f.store=FileDraftStore(f.root.resolve("drafts"));f.editor=EditorService(f.files,f.store)
        assertEquals(completed.save,f.editor.snapshot(f.id).ok().save)
        val old=f.editor.privateInputLedger().single{it.inputId==first.attempt.input.id}
        assertEquals(PrivateInputPhase.COMPLETED,old.phase); assertEquals(completed.save!!.jobId,old.actualJob)
        val sparse=f.editor.privateInputLedger().single{it.inputId!=first.attempt.input.id}
        assertFalse(sparse.hasRecordedPositiveEvidence)
        assertEquals(FailureCode.UNSUPPORTED,(f.editor.reviewPrivateInputDisposition(sparse.inputId) as Outcome.Failed).failure.code)
        assertEquals(2,f.editor.inputPreparationAttention().count{it.input!=null})
    } }

    @Test fun strictAuthorityCodecRejectsChecksummedUnknownSchemaTrailingAndTamper()=runBlocking { fixture { f ->
        val prepared=f.prepare(); val authority=f.store.inputAuthority(prepared.attempt.input.id)!!
        val original=DraftCodec.encodeInputAuthority(authority)
        fun checksum(payload:ByteArray)=MessageDigest.getInstance("SHA-256").digest(payload)+payload
        fun refused(bytes:ByteArray) { try { DraftCodec.decodeInputAuthority(bytes);fail("Corrupt authority accepted") }catch(_:IllegalArgumentException){} }
        refused(original.copyOf().also{it[it.lastIndex]=(it.last().toInt() xor 1).toByte()})
        refused(checksum(original.copyOfRange(32,original.size)+byteArrayOf(0)))
        refused(checksum(original.copyOfRange(32,original.size).also{it[3]=99}))
        assertTrue(authority.sameContext(DraftCodec.decodeInputAuthority(original)))
    } }

    @Test fun lostTrackingAcknowledgementKeepsActualKnownIdAndNeverRewritesItAsUnknown()=runBlocking { fixture { f ->
        f.editor.close(); f.store=FileDraftStore(f.root.resolve("drafts"))
        val failing=object:DraftStore by f.store {
            override suspend fun recordInputAuthority(authority:EditorInputAuthority) {
                f.store.recordInputAuthority(authority)
                if(authority.phase==PrivateInputPhase.TRACKING)throw java.io.IOException("Controlled acknowledgement loss after durable known ID")
            }
        }
        f.editor=EditorService(f.files,failing); val prepared=f.prepare()
        val result=f.editor.submitObservedSave(prepared){f.files.submit(it)}
        assertEquals(FailureCode.IO,(result as Outcome.Failed).failure.code)
        val durable=f.store.inputAuthority(prepared.attempt.input.id)!!
        assertEquals(PrivateInputPhase.TRACKING,durable.phase); assertNotNull(durable.job)
        assertEquals(SaveState.SUBMITTING,f.store.load(f.id)!!.save!!.state)
        assertEquals(durable.job,f.files.jobs().ok().single().id)
        f.reopen()
        val retained=f.editor.privateInputLedger().single()
        assertEquals(durable.job,retained.actualJob); assertEquals(PrivateInputPhase.TRACKING,retained.phase)
        val attention=f.editor.reconcileSave(f.id).ok()
        assertEquals(SaveState.NEEDS_ATTENTION,attention.save!!.state)
        assertNull("No invocation equality inference or automatic ledger-to-admission recovery",attention.save.jobId)
        assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(f.editor.prepareObservedSave(f.id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent()) as Outcome.Failed).failure.code)
        assertTrue(Files.exists(f.inputPath(prepared))); assertEquals(1,f.files.jobs().ok().size)
    } }

    @Test fun legacySparseCustodyValidationDoesNotAdoptAuthorityFromPathDigestOrEqualDraft()=runBlocking { fixture { f ->
        val prepared=f.prepare(); f.editor.close(); val input=prepared.attempt.input
        val body=ByteArrayOutputStream().also { out -> DataOutputStream(out).use {
            it.writeInt(1); it.writeUTF(input.id); it.writeLong(input.bytes); it.writeUTF(input.digest.hex)
            it.writeUTF(EditorInputPhase.SEALED.name); it.writeBoolean(true)
        } }.toByteArray()
        Files.write(f.root.resolve("drafts/input-custody-${input.id}.bin"),MessageDigest.getInstance("SHA-256").digest(body)+body)
        f.store=FileDraftStore(f.root.resolve("drafts")); f.editor=EditorService(f.files,f.store)
        f.store.validate(input); assertNull(f.store.inputAuthority(input.id))
        assertEquals(input,f.editor.snapshot(f.id).ok().save!!.input)
        assertEquals(FailureCode.UNSUPPORTED,(f.editor.reviewPrivateInputDisposition(input.id) as Outcome.Failed).failure.code)
        assertTrue(Files.exists(f.inputPath(prepared)))
    } }
}
