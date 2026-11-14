package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.util.UUID

/** Actual native managed journal/readers plus controlled host target and draft records.
 * The sidecar map below is a test fixture, not the production App persistence factory. */
class ManagedObservedSaveTest {
    private fun <T> Outcome<T>.ok(): T = when(this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.toString()) }
    private inner class Fixture {
        val root = Files.createTempDirectory("managed-editor-save-")
        val target = Files.writeString(root.resolve("target"), "old text")
        val privateRoot = Files.createDirectory(root.resolve("private"))
        val gate = PrivateIoGate.open {}
        val member = gate.enrollRoot(privateRoot) {}
        val context = gate.initializeEvidence {}
        val journal = OwnedFileJobJournal.open(member) {}
        val disk = DiskBackend()
        val targetPort = ObservedSaveDiskBackend(disk,target).apply { reportAccess=false }
        var nativeLocal: StorageBackend? = null
        var genericPrivateCalls=0
        fun isPrivate(location:Location) = location is Location.Local && location.navigationPath.value.startsWith(privateRoot.toString()+"/")
        val port = object:StorageBackend by targetPort {
            override fun supportsPrivateOwnedStrictRead() = nativeLocal?.supportsPrivateOwnedStrictRead()==true
            override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit) =
                checkNotNull(nativeLocal).openReadPrivateOwnedStrict(request,admission,retain)
            override suspend fun inspect(location:Location):Outcome<DirectoryEntry> {
                if(isPrivate(location)){genericPrivateCalls++;return Outcome.Failed(Failure(FailureCode.DENIED,"No generic private metadata"))}
                return targetPort.inspect(location)
            }
            override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader> {
                if(isPrivate(location)){genericPrivateCalls++;return Outcome.Failed(Failure(FailureCode.DENIED,"No generic private reads"))}
                return targetPort.openRead(location,expected,offset)
            }
        }
        val registry=BackendRegistry(listOf(port))
        lateinit var engine:DurableJobEngine
        lateinit var files:OwnedReadDiskWorkspace
        lateinit var editor:EditorService
        lateinit var store:DraftStore
        val actualDrafts=FileDraftStore(root.resolve("drafts"))
        val prepared=mutableMapOf<String,PreparedManagedInput>()
        val retired=java.util.IdentityHashMap<ManagedInputAdmission,ManagedInputRetirement>()
        val inputs=mutableMapOf<String,PrivateEditorInput>()
        val authorities=mutableMapOf<String,EditorInputAuthority>()
        var forgetAdmission=false
        var loseDisposedLedgerAck=false
        var loseDisposedDraftAck=false
        var loseStageReply=false
        val originalPreparations=java.util.IdentityHashMap<OwnedEditorInput,ManagedInputPreparation>()
        val originalStageInputs=java.util.IdentityHashMap<OwnedEditorInput,PrivateEditorInput>()
        val originalStageDigests=java.util.IdentityHashMap<OwnedEditorInput,Digest>()
        var draft:DraftId by kotlin.properties.Delegates.notNull()
        suspend fun open() {
            var held:ManagedContentCatalogSession?=null
            engine=DurableJobEngine.openManaged(registry,OwnedJobJournal(journal),journal.managedInputsWithRetirement(context,{held=it},{ready->
                assertSame(held,ready)
                val routes=LocalPrivateReadRouter.create(gate,context);routes.register(ready)
                nativeLocal=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
            },onInputRetired={actual->
                check(engine.recognizesManagedInputRetirement(actual,actual.admission))
                retired[actual.admission]=actual
            }))
            files=OwnedReadDiskWorkspace(disk,BackendFileWorkspace(registry,engine)).apply { reportAccess=false }
            store=object:DraftStore by actualDrafts {
                override suspend fun commit(record:DraftRecord){
                    if(loseDisposedDraftAck&&record.save==null&&authorities.values.any{it.phase==PrivateInputPhase.DISPOSED})throw java.io.IOException("Controlled disposed draft-clear acknowledgement loss")
                    actualDrafts.commit(record)
                }
                override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit):PrivateEditorInput {
                    val id=UUID.randomUUID().toString()
                    var state=EditorInputSnapshot(id,EditorInputPhase.PREPARING,bytes.size.toLong(),null,false,null)
                    val owner=object:OwnedEditorInput { override fun snapshot()=state }
                    originalStageDigests[owner]=sha(bytes)
                    retain(owner) // Actual composite before native preparation/task/CREATE.
                    val actual=files.prepareManagedInput(bytes) {originalPreparations[owner]=it}.ok()
                    val input=PrivateEditorInput(id,actual.seal.source.location,sha(bytes),bytes.size.toLong(),actual.seal.ref)
                    prepared[id]=actual;inputs[id]=input
                    originalStageInputs[owner]=input
                    state=state.copy(phase=EditorInputPhase.SEALED,input=input)
                    if(loseStageReply)throw CancellationException("Lost original observed staging result")
                    return input
                }
                override suspend fun recoverOwnedInput(original:OwnedEditorInput,retain:(PrivateEditorInput)->Unit):Outcome<Unit> {
                    val preparation=originalPreparations[original]?:return Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign stage owner"))
                    return files.recoverPreparedManagedInput(preparation){cap->
                        val input=checkNotNull(originalStageInputs[original]);check(prepared[input.id]===cap)
                        check(cap.seal.sha256==originalStageDigests[original]!!.hex&&cap.seal.sizeBytes==input.bytes)
                        retain(input)
                    }
                }
                override fun managedInput(input:PrivateEditorInput)=if(forgetAdmission)null else prepared[input.id]?.also { require(inputs[input.id]==input) }
                override suspend fun validate(input:PrivateEditorInput) {
                    require(inputs[input.id]==input)
                    val actual=files.inspectManagedInput(checkNotNull(prepared[input.id])).ok()
                    require(actual.source.location==input.location&&actual.sizeBytes==input.bytes&&actual.sha256==input.digest.hex)
                }
                override suspend fun recordInputAuthority(authority:EditorInputAuthority) {
                    if(loseDisposedLedgerAck&&authority.phase==PrivateInputPhase.DISPOSED)throw java.io.IOException("Controlled editor receipt acknowledgement loss")
                    DraftPersistenceCodec.validateAuthorityTransition(authorities[authority.input.id],authority,checkNotNull(inputs[authority.input.id]))
                    authorities[authority.input.id]=authority
                }
                override suspend fun inputAuthority(inputId:String)=authorities[inputId]
                override fun privateInputFacts()=authorities.values.map { DraftPersistenceCodec.inputAuthorityFacts(it,false) }
                override suspend fun release(input:PrivateEditorInput) { error("No implicit managed input deletion") }
            }
            editor=EditorService(files,store)
            val row=files.observation(disk.location(target))
            draft=editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(row.location,PathObservation.from(row)),Instant.EPOCH,1024)).ok()
            editor.edit(draft,TextRange(0,3),"new").ok()
        }
        suspend fun choice():ObservedPathConsent {
            val row=files.observation(disk.location(target));val parent=files.inspect(disk.location(root)).ok()
            return ObservedPathConsent(listOf(ObservedPathSource(row.location,PathObservation.from(row))),ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=4096))
        }
        suspend fun close() {
            editor.close()
            // Explicit HOST fixture cleanup after assertions, using the original
            // retained caps, actual reviews and Native/durable retirement events.
            // This is not a test of App sidecar compaction or an implicit release.
            for(actual in prepared.values.toList())if(!retired.containsKey(actual)){
                val review=withTimeout(5000){
                    while(true){val result=engine.reviewManagedInputDiscard(actual)
                        if(result is Outcome.Success)return@withTimeout result.value
                        delay(2)
                    };error("unreachable")
                }
                engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
                check(retired[actual]?.let{engine.recognizesManagedInputRetirement(it,actual)}==true)
            }
            engine.shutdown();gate.closeAndJoin().ok()
            root.toFile().deleteRecursively()
        }
    }
    @Test fun cancelledObservedPreparationRetainsOriginalChoiceAndOnlyQualifiesExplicitNeverAdmittedDiscard()=runBlocking {
        val f=Fixture();f.open()
        try{
            val original=f.editor.snapshot(f.draft).ok();val selected=f.choice()
            val mutable=selected.sources.toMutableList();val choice=selected.copy(sources=mutable)
            f.loseStageReply=true
            try{f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,choice);fail()}catch(_:CancellationException){}
            mutable.clear()
            val owner=f.editor.inputPreparationAttention(f.draft).single()
            val recovered=f.editor.recoverInputPreparation(owner.id).ok()
            val authority=f.authorities.getValue(recovered.inputId)
            assertFalse(authority.isStrong);assertEquals(selected,authority.authorization.consent)
            assertEquals(original.observedOrigin!!.read,authority.opening) // Persisted receipt facts, not the opaque live reader.
            assertTrue(f.editor.preparedObservedSaves().isEmpty());assertNull(f.editor.snapshot(f.draft).ok().save)
            assertTrue(f.engine.jobs().ok().isEmpty());assertEquals(1,f.files.opens);assertEquals("old text",Files.readString(f.target))
            val review=f.editor.reviewPrivateInputDisposition(recovered.inputId).ok()
            assertTrue(review.neverInvokedByThisService);assertNull(review.refusal)
            assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.eligibility)
            f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
            assertEquals(PrivateInputPhase.DISPOSED,f.authorities.getValue(recovered.inputId).phase)
            assertEquals(original,f.editor.snapshot(f.draft).ok());assertEquals(0,f.genericPrivateCalls)
            assertTrue(f.editor.inputPreparationAttention(f.draft).isEmpty())
        }finally{f.close()}
    }
    @Test fun originalManagedInputUsesAtomicJobAdmissionWithoutGenericPrivateInspectOrRead()=runBlocking {
        val f=Fixture();f.open()
        try {
            val prepared=f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.choice()).ok()
            assertTrue(prepared.submitOriginalInput(f.files,prepared.request) is Outcome.Failed)
            assertTrue(f.files.submit(prepared.request) is Outcome.Failed)
            assertTrue(f.files.jobs().ok().isEmpty())
            f.editor.submitObservedSave(prepared) { request -> prepared.submitOriginalInput(f.files,request) }.ok()
            val completed=withTimeout(10_000) {
                var current=f.editor.reconcileSave(f.draft).ok()
                while(current.save?.state==SaveState.TRACKING_JOB){delay(2);current=f.editor.reconcileSave(f.draft).ok()}
                current
            }
            assertEquals(SaveState.COMPLETED,completed.save!!.state)
            assertEquals("new text",Files.readString(f.target));assertEquals(0,f.genericPrivateCalls)
            assertEquals(1,f.files.jobs().ok().size)
            assertTrue(prepared.submitOriginalInput(f.files,prepared.request) is Outcome.Failed)
            assertEquals(1,f.files.jobs().ok().size)
        } finally { f.close() }
    }
    @Test fun missingOriginalManagedAdmissionCannotFallbackToPrivatePathInspection()=runBlocking {
        val f=Fixture();f.open()
        try {
            val prepared=f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.choice()).ok()
            f.forgetAdmission=true
            var entered=false
            assertTrue(f.editor.submitObservedSave(prepared){entered=true;f.files.submit(it)} is Outcome.Failed)
            assertFalse(entered);assertEquals("old text",Files.readString(f.target))
            assertEquals(0,f.genericPrivateCalls);assertTrue(f.files.jobs().ok().isEmpty())
        } finally { f.close() }
    }
    @Test fun neverAdmittedPrivateCopyRequiresOriginalReviewAndExplicitChoice()=runBlocking {
        val f=Fixture();f.open()
        try {
            val prepared=f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.choice()).ok()
            val id=prepared.attempt.input.id
            val review=f.editor.reviewPrivateInputDisposition(id).ok()
            assertNull(review.refusal);assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.eligibility)
            assertTrue(f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,false)) is Outcome.Failed)
            assertEquals(PrivateInputPhase.PREPARED,f.authorities[id]!!.phase)
            val receipt=f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
            assertEquals(id,receipt.inputId);assertEquals(PrivateInputPhase.DISPOSED,f.authorities[id]!!.phase)
            assertEquals(receipt,f.editor.reconcilePrivateInputDisposition(id).ok())
            assertNull(f.editor.snapshot(f.draft).ok().save)
            assertEquals("old text",Files.readString(f.target));assertEquals(0,f.genericPrivateCalls)
            assertTrue(f.editor.submitObservedSave(prepared){prepared.submitOriginalInput(f.files,it)} is Outcome.Failed)
            assertTrue(f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)) is Outcome.Failed)
            val next=f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.choice()).ok()
            assertNotEquals(id,next.attempt.input.id)
        } finally { f.close() }
    }
    @Test fun verifiedCompletedCopyCanBeDiscardedWithoutTouchingTargetOrNewEdits()=runBlocking {
        val f=Fixture();f.open()
        try {
            val prepared=f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.choice()).ok()
            f.editor.submitObservedSave(prepared){prepared.submitOriginalInput(f.files,it)}.ok()
            withTimeout(10_000){while(f.editor.reconcileSave(f.draft).ok().save!!.state==SaveState.TRACKING_JOB)delay(2)}
            // COMPLETED is saved before the actual job scope finishes. Join the
            // original worker before requesting a consumer-settlement review.
            f.engine.quiesceWorkAndJoin()
            f.editor.edit(f.draft,TextRange(0,3),"later").ok()
            val review=f.editor.reviewPrivateInputDisposition(prepared.attempt.input.id).ok()
            assertNull(review.refusal);assertEquals(ManagedDiscardEligibility.VERIFIED_COMPLETED_JOB,review.eligibility)
            f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
            val after=f.editor.snapshot(f.draft).ok()
            assertEquals("later text",after.text);assertTrue(after.dirty);assertNull(after.save)
            assertEquals("new text",Files.readString(f.target));assertEquals(0,f.genericPrivateCalls)
            assertEquals(PrivateInputPhase.DISPOSED,f.authorities[prepared.attempt.input.id]!!.phase)
        } finally { f.close() }
    }
    @Test fun lostEditorReceiptAcknowledgementUsesHistoricalQueryWithoutRepeatingNativeUnlink()=runBlocking {
        val f=Fixture();f.open()
        try {
            val prepared=f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.choice()).ok()
            val id=prepared.attempt.input.id;val review=f.editor.reviewPrivateInputDisposition(id).ok()
            f.loseDisposedLedgerAck=true
            assertEquals(FailureCode.IO,(f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)) as Outcome.Failed).failure.code)
            assertEquals(PrivateInputPhase.DISPOSING,f.authorities[id]!!.phase)
            assertNotNull(f.files.inspectManagedInputDiscard(prepared.attempt.input.managedRef!!).ok())
            f.loseDisposedLedgerAck=false
            f.editor=EditorService(f.files,f.store) // Same original store, metadata reconciliation only.
            val receipt=f.editor.reconcilePrivateInputDisposition(id).ok()
            assertEquals(receipt,f.editor.reconcilePrivateInputDisposition(id).ok())
            assertEquals(PrivateInputPhase.DISPOSED,f.authorities[id]!!.phase)
            assertEquals("old text",Files.readString(f.target));assertEquals(0,f.genericPrivateCalls)
        } finally { f.close() }
    }

    @Test fun acknowledgedDeletionWithLostDraftClearResumesMetadataOnly()=runBlocking {
        val f=Fixture();f.open()
        try{
            val prepared=f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.choice()).ok()
            val id=prepared.attempt.input.id;val review=f.editor.reviewPrivateInputDisposition(id).ok()
            f.loseDisposedDraftAck=true
            assertTrue(f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)) is Outcome.Failed)
            assertEquals(PrivateInputPhase.DISPOSED,f.authorities[id]!!.phase)
            assertNotNull(f.actualDrafts.load(f.draft)!!.save)
            f.loseDisposedDraftAck=false;f.editor=EditorService(f.files,f.store)
            f.editor.reconcilePrivateInputDisposition(id).ok()
            assertNull(f.editor.snapshot(f.draft).ok().save)
            assertEquals("old text",Files.readString(f.target));assertEquals(0,f.genericPrivateCalls)
        }finally{f.close()}
    }

    @Test fun closingOriginalUnusedReviewsNeverConsumesTheRecoveryCopyOrExhaustsReviewCapacity()=runBlocking{
        val f=Fixture();f.open()
        try{
            val prepared=f.editor.prepareObservedSave(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.choice()).ok()
            repeat(100){
                val review=f.editor.reviewPrivateInputDisposition(prepared.attempt.input.id).ok()
                assertNull(review.refusal)
                assertTrue(f.editor.closePrivateInputReview(review).ok())
                assertFalse(f.editor.closePrivateInputReview(review).ok())
            }
            assertEquals(PrivateInputPhase.PREPARED,f.authorities[prepared.attempt.input.id]!!.phase)
            assertNotNull(f.files.inspectManagedInput(checkNotNull(f.prepared[prepared.attempt.input.id])).ok())
            assertTrue(f.files.jobs().ok().isEmpty());assertEquals("old text",Files.readString(f.target))
        }finally{f.close()}
    }

}
