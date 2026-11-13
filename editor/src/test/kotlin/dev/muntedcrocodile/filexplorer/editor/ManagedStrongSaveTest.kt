package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.util.IdentityHashMap
import java.util.UUID

/** Real native catalog and target bytes; draft records are a controlled in-memory
 * store retaining original input references, not proof of App draft persistence. */
class ManagedStrongSaveTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
    private inner class Fixture(val loseReply:Boolean=false,val refuseBeforeAdmission:Boolean=false,val loseStageReply:Boolean=false,var loseRecoveryReply:Boolean=false) {
        val root=Files.createTempDirectory("managed-strong-editor-")
        val privateRoot=Files.createDirectory(root.resolve("private"))
        val user=Files.createDirectory(root.resolve("user"))
        val target=Files.writeString(user.resolve("file"),"original")
        val gate=PrivateIoGate.open{}
        val member=gate.enrollRoot(privateRoot){}
        val context=gate.initializeEvidence{}
        val journal=OwnedFileJobJournal.open(member){}
        val disk=DiskBackend()
        var native:StorageBackend?=null;var genericPrivate=0;var submits=0;var validations=0;var releases=0;var forget=false
        val backend=object:StorageBackend by disk {
            override fun supportsPrivateOwnedStrictRead()=native?.supportsPrivateOwnedStrictRead()==true
            override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit)=
                checkNotNull(native).openReadPrivateOwnedStrict(request,admission,retain)
            override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{
                if(disk.path(location).startsWith(privateRoot)){genericPrivate++;error("No generic private inspection")}
                return disk.inspect(location)
            }
            override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader>{
                if(disk.path(location).startsWith(privateRoot)){genericPrivate++;error("No generic private read")}
                return disk.openRead(location,expected,offset)
            }
        }
        val registry=BackendRegistry(listOf(backend))
        lateinit var engine:DurableJobEngine;lateinit var files:FileWorkspace;lateinit var editor:EditorService
        var draft:DraftId by kotlin.properties.Delegates.notNull()
        val records=HashMap<DraftId,DraftRecord>()
        val inputs=IdentityHashMap<PrivateEditorInput,PreparedManagedInput>()
        val authorities=HashMap<String,EditorInputAuthority>()
        var beforeStage:(suspend ()->Unit)?=null
        private inner class StageOwner(val count:Long,val digest:Digest):OwnedEditorInput {
            val id=UUID.randomUUID().toString()
            var original:ManagedInputPreparation?=null
            var input:PrivateEditorInput?=null
            override fun snapshot():EditorInputSnapshot {
                val state=original?.snapshot()
                return EditorInputSnapshot(id,if(input!=null&&state?.phase==ManagedPreparationPhase.SEALED)EditorInputPhase.SEALED else EditorInputPhase.PREPARING,
                    count,input,false,state?.failure)
            }
        }
        private val staging=IdentityHashMap<OwnedEditorInput,StageOwner>()
        val store=object:DraftStore {
            override suspend fun ids()=records.keys.toList()
            override suspend fun load(id:DraftId)=records[id]
            override suspend fun commit(record:DraftRecord){records[record.id]=record}
            override suspend fun stage(bytes:ByteArray):PrivateEditorInput=error("Strong saves require original owned staging")
            override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit):PrivateEditorInput {
                beforeStage?.invoke()
                val owner=StageOwner(bytes.size.toLong(),sha(bytes));staging[owner]=owner
                val cap=files.prepareManagedInput(bytes){actual->owner.original=actual;retain(owner)}.ok()
                val input=PrivateEditorInput(owner.id,cap.seal.source.location,owner.digest,owner.count,cap.seal.ref)
                    .also{owner.input=it;inputs[it]=cap}
                if(loseStageReply)throw CancellationException("lost original staged result")
                return input
            }
            override suspend fun recoverOwnedInput(original:OwnedEditorInput,retain:(PrivateEditorInput)->Unit):Outcome<Unit> {
                val owner=staging[original]?:return Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign actual stage owner"))
                val result=files.recoverPreparedManagedInput(checkNotNull(owner.original)){cap->
                    check(cap.seal.sha256==owner.digest.hex&&cap.seal.sizeBytes==owner.count)
                    val input=checkNotNull(owner.input);check(inputs[input]===cap);retain(input)
                }
                if(loseRecoveryReply){loseRecoveryReply=false;throw CancellationException("lost original recovery delivery")}
                return result
            }
            override fun supportsInputLedger()=true
            override suspend fun recordInputAuthority(authority:EditorInputAuthority){
                val actual=inputs.keys.single{it===authority.input}
                DraftPersistenceCodec.validateAuthorityTransition(authorities[actual.id],authority,actual)
                authorities[actual.id]=authority
            }
            override suspend fun inputAuthority(inputId:String)=authorities[inputId]
            override fun privateInputFacts()=authorities.values.map{it.facts(false)}
            override fun managedInput(input:PrivateEditorInput)=if(forget)null else inputs[input]
            override suspend fun validate(input:PrivateEditorInput){
                validations++
                check(engine.jobs().ok().none{it.state==JobState.COMPLETED}) {"No fresh validation after actual managed job settlement"}
                val cap=checkNotNull(inputs[input]);assertSame(cap.seal,files.inspectManagedInput(cap).ok())
            }
            override suspend fun release(input:PrivateEditorInput){releases++;error("No implicit managed disposition")}
            override fun close(){records.clear()}
        }
        suspend fun open(){
            engine=DurableJobEngine.openManaged(registry,journal,journal.managedInputs(context,onSessionReady={actual->
                val routes=LocalPrivateReadRouter.create(gate,context);routes.register(actual)
                native=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
            }),JobPolicy(MutationGuarantee.CHECKED))
            val base=BackendFileWorkspace(registry,engine)
            files=object:FileWorkspace by base {
                override suspend fun submitManagedInput(request:OperationRequest,admission:ManagedInputAdmission):Outcome<JobId>{
                    submits++
                    if(refuseBeforeAdmission)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Controlled pre-admission refusal"))
                    val result=base.submitManagedInput(request,admission)
                    if(loseReply&&result is Outcome.Success)throw CancellationException("Lost original strong managed submit acknowledgement")
                    return result
                }
            }
            editor=EditorService(files,store)
            draft=(editor.open(disk.location(target)).ok() as OpenedDocument.Editable).id
            editor.edit(draft,TextRange(0,8),"changed 界").ok()
        }
        suspend fun completed()=withTimeout(10_000){while(engine.jobs().ok().single().state !in setOf(JobState.COMPLETED,JobState.NEEDS_ATTENTION))delay(2)}
        suspend fun close(){
            editor.close()
            for(cap in inputs.values.toList()){
                val review=withTimeout(5000){
                    while(true){val value=engine.reviewManagedInputDiscard(cap);if(value is Outcome.Success)return@withTimeout value.value;delay(2)}
                    error("unreachable")
                }
                engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
            }
            engine.shutdown();gate.closeAndJoin().ok()
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
        }
    }
    @Test fun settledManagedStrongSaveUsesOriginalClaimAndFinalReceiptsWithoutClosedFdValidationOrImplicitRelease()=runBlocking {
        val f=Fixture();f.open()
        try{
            f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK).ok();f.completed()
            val done=f.editor.reconcileSave(f.draft).ok()
            assertEquals(SaveState.COMPLETED,done.save!!.state)
            assertEquals("changed 界",Files.readString(f.target))
            assertEquals(1,f.validations);assertEquals(0,f.releases);assertEquals(0,f.genericPrivate);assertEquals(1,f.submits)
            val facts=f.editor.privateInputLedger().single()
            assertEquals(PrivateInputPhase.COMPLETED,facts.phase);assertEquals(done.save.jobId,facts.actualJob)
            val authority=f.authorities.values.single();assertTrue(authority.isStrong)
            val restored=DraftPersistenceCodec.decodeInputAuthority(DraftPersistenceCodec.encodeInputAuthority(authority))
            assertTrue(authority.sameContext(restored));assertEquals(InputAuthorityCapture.REOPENED,restored.capture)
            val review=withTimeout(5000){
                while(true){val value=f.editor.reviewPrivateInputDisposition(facts.inputId).ok();if(value.refusal==null)return@withTimeout value;f.editor.closePrivateInputReview(value).ok();delay(2)}
                error("unreachable")
            }
            val receipt=f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
            assertEquals(facts.inputId,receipt.inputId);assertEquals(PrivateInputPhase.DISPOSED,f.editor.privateInputLedger().single().phase)
            assertNull(f.editor.snapshot(f.draft).ok().save);assertTrue(f.editor.inputPreparationAttention().isEmpty())
            assertEquals("changed 界",Files.readString(f.target))
            f.inputs.clear()
        }finally{f.close()}
    }
    @Test fun lostReplyResolvesOnlySameLiveCatalogClaimAndNeverAnEqualRequestOrCopiedRef()=runBlocking {
        val f=Fixture(true);f.open()
        try{
            try{f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK);fail()}catch(_:CancellationException){}
            assertNull(f.editor.snapshot(f.draft).ok().save!!.jobId)
            f.completed()
            val done=f.editor.reconcileSave(f.draft).ok()
            assertEquals(SaveState.COMPLETED,done.save!!.state)
            assertEquals(f.engine.jobs().ok().single().id,done.save.jobId)
            assertEquals(1,f.submits);assertEquals(0,f.genericPrivate);assertEquals(1,f.validations)
        }finally{f.close()}
    }
    @Test fun missingOriginalCapabilityKeepsStrongRecoveryFactsAndRefusesLookupAdoption()=runBlocking {
        val f=Fixture(true);f.open()
        try{
            try{f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK);fail()}catch(_:CancellationException){}
            f.completed();f.forget=true
            val retained=f.editor.reconcileSave(f.draft).ok()
            assertEquals(SaveState.NEEDS_ATTENTION,retained.save!!.state);assertNull(retained.save.jobId)
            assertEquals(1,f.submits);assertEquals(0,f.genericPrivate)
        }finally{f.close()}
    }
    @Test fun refusedStrongAdmissionCanDiscardOnlyThroughOriginalEngineNeverAdmittedReview()=runBlocking {
        val f=Fixture(refuseBeforeAdmission=true);f.open()
        try{
            val attention=f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK).ok()
            assertEquals(SaveState.NEEDS_ATTENTION,attention.save!!.state)
            val input=attention.save.input
            assertEquals(PrivateInputPhase.UNKNOWN,f.authorities[input.id]!!.phase)
            assertTrue(f.engine.jobs().ok().isEmpty());assertEquals("original",Files.readString(f.target))
            val review=f.editor.reviewPrivateInputDisposition(input.id).ok()
            assertNull(review.refusal);assertFalse(review.neverInvokedByThisService)
            assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.eligibility)
            assertSame(review,f.editor.reviewPrivateInputDisposition(input.id).ok()) // actual unused reference, no reallocation.
            assertTrue(f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,false)) is Outcome.Failed)
            assertEquals(PrivateInputPhase.UNKNOWN,f.authorities[input.id]!!.phase)
            f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
            assertEquals(PrivateInputPhase.DISPOSED,f.authorities[input.id]!!.phase)
            assertNull(f.editor.snapshot(f.draft).ok().save);assertEquals("original",Files.readString(f.target))
            assertEquals(0,f.genericPrivate);assertEquals(1,f.submits)
            f.inputs.clear()
        }finally{f.close()}
    }
    @Test fun cancelledNativeStageRecoversOriginalContextForExplicitDiscardWithoutResubmitOrDraftRewrite()=runBlocking {
        val f=Fixture(loseStageReply=true);f.open()
        try{
            val original=f.editor.snapshot(f.draft).ok()
            try{f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK);fail("Lost staging delivery")}
            catch(_:CancellationException){}
            assertEquals(0,f.submits);assertTrue(f.engine.jobs().ok().isEmpty())
            val owner=f.editor.inputPreparationAttention(f.draft).single()
            val newer=f.editor.edit(f.draft,TextRange(0,original.text.length),"newer unsaved text").ok()
            val recovered=f.editor.recoverInputPreparation(owner.id).ok()
            assertEquals(original.revision,recovered.draftRevision)
            assertEquals(sha(original.text.toByteArray()),recovered.expectedDigest)
            assertEquals(PrivateInputPhase.PREPARED,recovered.phase)
            assertEquals(newer,f.editor.snapshot(f.draft).ok())
            assertEquals(recovered,f.editor.recoverInputPreparation(owner.id).ok())
            assertEquals(FailureCode.NOT_FOUND,(f.editor.recoverInputPreparation("foreign owner") as Outcome.Failed).failure.code)
            val review=f.editor.reviewPrivateInputDisposition(recovered.inputId).ok()
            assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.eligibility);assertNull(review.refusal)
            f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
            assertEquals(PrivateInputPhase.DISPOSED,f.editor.privateInputLedger().single().phase)
            assertEquals(newer,f.editor.snapshot(f.draft).ok());assertEquals("original",Files.readString(f.target))
            assertEquals(0,f.submits);assertEquals(0,f.genericPrivate);assertTrue(f.engine.jobs().ok().isEmpty())
            assertTrue(f.editor.inputPreparationAttention(f.draft).isEmpty());f.inputs.clear()
        }finally{f.close()}
    }
    @Test fun retirementRefusesPreOwnerGapWithoutDisablingOriginalRecoveryThenFencesFutureStagingOnly()=runBlocking {
        val f=Fixture(loseStageReply=true);f.open()
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        f.beforeStage={entered.complete(Unit);release.await()}
        val saving=async{f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK)}
        try{
            withTimeout(5000){entered.await()}
            assertTrue(f.inputs.isEmpty());assertTrue(f.engine.managedInputs().ok().isEmpty())
            assertEquals(1,f.editor.inputPreparationAttention(f.draft).size) // Actual producer placeholder, BEFORE owner callback.
            assertEquals(FailureCode.CONFLICT,(f.editor.beginRetirement() as Outcome.Failed).failure.code)
            try{f.editor.close();fail("Unqualified producer closed")}catch(error:EditorFailure){assertEquals(FailureCode.CONFLICT,error.failure.code)}
            release.complete(Unit)
            try{saving.await();fail()}catch(_:CancellationException){}
            assertEquals("changed 界",f.editor.snapshot(f.draft).ok().text) // Decline left the original service usable.
            val owner=f.editor.inputPreparationAttention(f.draft).single()
            val recovered=f.editor.recoverInputPreparation(owner.id).ok()
            assertTrue(f.editor.beginRetirement() is Outcome.Success)
            assertTrue(Files.exists(java.nio.file.Path.of((f.inputs.keys.single().location as Location.Local).navigationPath.value)))
            f.beforeStage=null
            assertEquals(FailureCode.CONFLICT,(f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK) as Outcome.Failed).failure.code)
            assertEquals(1,f.inputs.size);assertEquals(1,f.engine.managedInputs().ok().size);assertEquals(0,f.submits)
            val review=f.editor.reviewPrivateInputDisposition(recovered.inputId).ok()
            f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok();f.inputs.clear()
        }finally{release.complete(Unit);saving.cancelAndJoin();f.close()}
    }
    @Test fun lostRecoveryCallbackDeliveryRetainsSameOriginalNativeInputUntilExplicitQualification()=runBlocking {
        val f=Fixture(loseStageReply=true,loseRecoveryReply=true);f.open()
        try{
            try{f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK);fail()}catch(_:CancellationException){}
            val owner=f.editor.inputPreparationAttention(f.draft).single()
            val actual=f.inputs.keys.single()
            try{f.editor.recoverInputPreparation(owner.id);fail()}catch(_:CancellationException){}
            assertTrue(f.authorities.isEmpty());assertEquals(1,f.inputs.size);assertSame(actual,f.inputs.keys.single())
            assertEquals(1,f.engine.managedInputs().ok().size);assertEquals(0,f.submits)
            val recovered=f.editor.recoverInputPreparation(owner.id).ok()
            assertEquals(actual.id,recovered.inputId);assertSame(actual,f.inputs.keys.single())
            val review=f.editor.reviewPrivateInputDisposition(recovered.inputId).ok()
            f.editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
            assertEquals(0,f.genericPrivate);assertEquals(0,f.submits);assertEquals("original",Files.readString(f.target))
            f.inputs.clear()
        }finally{f.close()}
    }

}
