package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant
import javax.crypto.SecretKey

class ObservedEditorScreenTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failed ${failure.code}: ${failure.message}")}
    private inner class Fixture {
        val root=Files.createTempDirectory("observed-editor-screen-")
        val user=Files.createDirectory(root.resolve("user"));val disk=DiskBackend()
        val port=ObservedScreenDiskBackend(disk,user)
        val keys=object:CredentialKeys {
            override fun create(id:String):SecretKey=error("No implicit crypto")
            override fun existing(id:String):SecretKey=error("No implicit crypto")
        }
        val owner=ApplicationRuntimeOwner(RuntimeAssembly({root.resolve("private")},{listOf(port)},{FileJobJournal(it.resolve("host"))},keys))
        val model=EditorScreenModel(owner)
        lateinit var runtime:ApplicationRuntime
        suspend fun start(){runtime=owner.open().ok()}
        suspend fun request(text:String,cap:Long=1048576):ObservedReadRequest {
            val path=Files.writeString(user.resolve("source"),text)
            val entry=port.inspect(disk.location(path)).ok()
            return ObservedReadRequest(ObservedPathSource(entry.location,PathObservation.from(entry)),Instant.EPOCH,cap)
        }
        suspend fun until(handle:EditorDocumentHandle,predicate:(EditorDocumentState)->Boolean)=withTimeout(5000){
            model.documents.first{it[handle]?.let(predicate)==true}.getValue(handle)
        }
        suspend fun consent(id:DraftId):ObservedPathConsent=runtime.withServices{
            val snapshot=editor.snapshot(id).ok();val parent=(files.parent(snapshot.source.location).ok() as ParentNavigation.Available).location
            val p=files.inspect(parent).ok()
            ObservedPathConsent(listOf(snapshot.observedOrigin!!.currentSource),ObservedPathDirectory(p.location,PathObservation.from(p)),Instant.EPOCH)
        }
        suspend fun close(){port.failClose=false;port.noOpClose=false;model.shutdown();owner.shutdown().ok();root.toFile().deleteRecursively()}
    }
    private suspend fun fixture(block:suspend(Fixture)->Unit){val f=Fixture();try{f.start();block(f)}finally{f.close()}}

    @Test fun explicitObservedDraftRetainsOriginalWeakOpeningAcrossRestoreAndDoesNotEnableNormalSave()=runBlocking { fixture { f ->
        val request=f.request("original café\r\n")
        val h=f.model.prepareObserved(request,ObservedEditorPurpose.EDITABLE_DRAFT).ok()
        val state=f.model.documents.value.getValue(h)
        assertEquals(EditorMode.EDITABLE,state.mode);assertEquals("original café\r\n",state.window.text)
        assertFalse(state.observed!!.openingHadObjectToken);assertTrue(state.observed.eofObserved)
        val origin=f.runtime.withServices{editor.snapshot(state.draft!!).ok().observedOrigin!!}
        assertEquals(request,origin.read.request);assertNull(origin.operative)
        f.model.dispatch(EditorAction.Save(h));f.model.awaitIdle()
        assertEquals(FailureCode.UNSUPPORTED,f.model.documents.value.getValue(h).failure!!.code)
        assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
        val reads=f.port.reads;f.model.close(h)
        val restored=f.model.restoreDraft(state.draft!!).ok()
        assertEquals(request.maxObservedBytes,f.model.documents.value.getValue(restored).observed!!.maximumBytes)
        assertEquals(reads,f.port.reads)
    } }
    @Test fun explicitViewerAvoidsEditableProbeAndKeepsSameLeaseBudgetThroughActualPaging()=runBlocking { fixture { f ->
        val request=f.request("a".repeat(200000),70000)
        val h=f.model.prepareObserved(request,ObservedEditorPurpose.TEXT_VIEWER).ok()
        f.until(h){it.pageReady};val reads=f.port.reads
        repeat(100){yield()};assertEquals(reads,f.port.reads);assertEquals(1,f.port.acquisitions)
        assertTrue(f.runtime.withServices{editor.drafts().ok()}.isEmpty())
        f.model.dispatch(EditorAction.NextPage(h))
        val partial=f.until(h){it.failure!=null}
        assertEquals(70000L,partial.viewerBytes);assertFalse(partial.eof);assertEquals(FailureCode.UNSUPPORTED,partial.failure!!.code)
        assertEquals(70000L,partial.observed!!.observedBytes);assertEquals(1,f.port.closed)
        f.model.dispatch(EditorAction.NextPage(h));f.model.awaitIdle();assertEquals(1,f.port.acquisitions)
    } }
    @Test fun callerCancellationCannotDiscardOpeningRegisteredInApplicationModel()=runBlocking { fixture { f ->
        val request=f.request("registered original bytes",100)
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        f.port.beforeAcquire={entered.complete(Unit);release.await()}
        val caller=launch{f.model.prepareObserved(request,ObservedEditorPurpose.HEX_VIEWER)}
        entered.await();val captured=f.model.documents.value.values.single()
        assertEquals(request.source.expected.evidence,captured.source.evidence)
        caller.cancelAndJoin();release.complete(Unit)
        f.until(captured.handle){it.pageReady};assertEquals(1,f.port.acquisitions)
        f.model.close(captured.handle);assertTrue(f.port.live.isEmpty());assertTrue(f.model.documents.value.isEmpty())
    } }
    @Test fun actualFailedCloseRetainsScreenEntryAndNoopCannotEraseCustody()=runBlocking { fixture { f ->
        val h=f.model.prepareObserved(f.request("held bytes",100),ObservedEditorPurpose.HEX_VIEWER).ok()
        f.until(h){it.pageReady};f.port.failClose=true
        try{f.model.close(h);fail("Failed holder was forgotten")}catch(_:Exception){}
        assertTrue(h in f.model.documents.value);assertEquals(1,f.port.live.size)
        f.port.noOpClose=true
        try{f.model.close(h);fail("No-op holder cleared custody")}catch(_:Exception){}
        assertTrue(h in f.model.documents.value);f.port.noOpClose=false;f.port.failClose=false
        f.model.close(h);assertTrue(f.model.documents.value.isEmpty());assertTrue(f.port.live.isEmpty())
    } }
    @Test fun changedOriginalFailsWithoutDraftOrImplicitViewerRetryAndAttentionRemainsInspectable()=runBlocking { fixture { f ->
        val chosen=f.request("chosen original",100);Files.writeString(f.disk.path(chosen.source.location),"changed occupant bytes")
        val outcome=f.model.prepareObserved(chosen,ObservedEditorPurpose.TEXT_VIEWER)
        assertEquals(FailureCode.CHANGED,(outcome as Outcome.Failed).failure.code)
        val attention=f.model.documents.value.values.single();assertEquals(FailureCode.CHANGED,attention.failure!!.code)
        assertEquals(0,f.port.reads);assertTrue(f.port.live.isEmpty());assertEquals(1,f.port.acquisitions)
        assertTrue(f.runtime.withServices{editor.drafts().ok()}.isEmpty())
        f.model.close(attention.handle)
    } }
    @Test fun restoredPreparedSaveProjectsOpaqueFactsWithoutPrivateLocationOrRequest()=runBlocking { fixture { f ->
        val request=f.request("actual bytes",100)
        val h=f.model.prepareObserved(request,ObservedEditorPurpose.EDITABLE_DRAFT).ok()
        val id=f.model.documents.value.getValue(h).draft!!
        val prepared=f.runtime.withServices{
            val snapshot=editor.snapshot(id).ok();val parent=(files.parent(snapshot.source.location).ok() as ParentNavigation.Available).location
            val p=files.inspect(parent).ok()
            val consent=ObservedPathConsent(listOf(snapshot.observedOrigin!!.currentSource),ObservedPathDirectory(p.location,PathObservation.from(p)),Instant.EPOCH)
            editor.prepareObservedSave(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent).ok()
        }
        f.model.close(h);val restored=f.model.restoreDraft(id).ok()
        val status=f.model.documents.value.getValue(restored).save!!
        assertEquals(f.runtime.withServices{editor.privateInputLedger().single().inputId},status.input.id)
        assertEquals(prepared.inputSource.expected.sizeBytes.valueOrNull(),status.input.bytes)
        assertFalse(status.toString().contains(f.root.toString()));assertEquals(SaveState.PREPARED,status.state)
        assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
    } }
    @Test fun explicitReopenRetainsOriginalFactsAndNeverRetriesAutomaticallyOnChangedSource()=runBlocking { fixture { f ->
        val chosen=f.request("first original bytes",100)
        val h=f.model.prepareObserved(chosen,ObservedEditorPurpose.TEXT_VIEWER).ok();f.until(h){it.eof}
        val reads=f.port.reads;Files.writeString(f.disk.path(chosen.source.location),"different occupant after original read")
        val refused=f.model.reopenObserved(h,Instant.ofEpochSecond(1),200)
        assertEquals(FailureCode.CHANGED,(refused as Outcome.Failed).failure.code)
        assertEquals(reads,f.port.reads);assertEquals(2,f.port.acquisitions)
        assertEquals(chosen.maxObservedBytes,f.model.documents.value.getValue(h).observed!!.maximumBytes)
        assertEquals(chosen.source.expected.evidence,f.model.documents.value.getValue(h).source.evidence)
        assertTrue(f.runtime.withServices{editor.drafts().ok()}.isEmpty())
    } }
    @Test fun runtimeShutdownClosesOriginalPageReaderAndNewRuntimeDoesNotReviveItsHandle()=runBlocking { fixture { f ->
        val h=f.model.prepareObserved(f.request("x".repeat(100000)),ObservedEditorPurpose.TEXT_VIEWER).ok()
        f.until(h){it.pageReady};assertEquals(1,f.port.live.size)
        f.owner.shutdown().ok();f.until(h){it.closed};val reads=f.port.reads
        assertTrue(f.port.live.isEmpty());f.runtime=f.owner.open().ok()
        f.model.dispatch(EditorAction.NextPage(h));f.model.awaitIdle()
        assertEquals(reads,f.port.reads);assertTrue(f.model.documents.value.getValue(h).closed)
        assertEquals(1,f.port.acquisitions)
    } }
    @Test fun nativePreparationIsSeparateFromActualAdmissionAndFinalByteReceiptKeepsNewerEdits()=runBlocking { fixture { f ->
        val request=f.request("old café\n",100)
        val h=f.model.prepareObserved(request,ObservedEditorPurpose.EDITABLE_DRAFT).ok()
        val initial=f.model.documents.value.getValue(h);val id=initial.draft!!
        f.model.dispatch(EditorAction.Edit(h,initial.window.lease,1,initial.window.text,"saved café\n",5));f.model.awaitIdle()
        val choice=f.consent(id)
        assertEquals(FailureCode.UNSUPPORTED,(f.model.prepareObservedSave(h,SavePolicy.REQUIRE_ATOMIC,choice) as Outcome.Failed).failure.code)
        val prepared=f.model.prepareObservedSave(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,choice).ok()
        assertEquals("old café\n",Files.readString(f.disk.path(request.source.location)))
        assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
        assertEquals(prepared,f.model.documents.value.getValue(h).preparedSave)
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        f.port.beforeWrite={entered.complete(Unit);release.await()}
        f.model.dispatch(EditorAction.SubmitObserved(h,prepared.token));f.model.awaitIdle();entered.await()
        val current=f.model.documents.value.getValue(h)
        f.model.dispatch(EditorAction.Edit(h,current.window.lease,current.window.sequence+1,current.window.text,"newer pending café\n",5,current.window.start));f.model.awaitIdle()
        release.complete(Unit)
        val final=f.until(h){it.save?.state==SaveState.COMPLETED}
        assertTrue(final.dirty);assertEquals("newer pending café\n",final.window.text)
        assertEquals("saved café\n",Files.readString(f.disk.path(request.source.location)))
        assertEquals(EditorAdmissionPhase.ADMITTED,final.admission!!.phase)
        assertEquals(final.save!!.jobId,final.admission.actualJob)
        val actual=f.runtime.withServices{files.jobs().ok().single()}
        assertEquals(final.save.jobId,actual.id);assertEquals(prepared.input.digest,actual.items.single().checkpoint!!.verification!!.digest)
        assertEquals(dev.muntedcrocodile.filexplorer.storage.MutationGuarantee.CONDITIONAL,f.owner.state.value.configuration!!.jobs.mutationGuarantee)
        assertEquals(choice,(actual.request as OperationRequest.ReplaceContent).observedPath)
        assertEquals(ObservedPathDurability.NOT_CONFIRMED,actual.items.single().observedPathResult!!.durability)
        assertTrue(f.runtime.withServices{editor.privateInputLedger().single().hasFinalByteReceipt})
        f.model.dispatch(EditorAction.SubmitObserved(h,prepared.token));f.model.awaitIdle()
        assertEquals(FailureCode.CHANGED,f.model.documents.value.getValue(h).failure!!.code)
        assertEquals(1,f.runtime.withServices{files.jobs().ok().size})
    } }
    @Test fun cancelledPreparationAwaitRetainsExactOpaqueInputAndFrozenPerSaveChoice()=runBlocking { fixture { f ->
        val request=f.request("actual original",100)
        val h=f.model.prepareObserved(request,ObservedEditorPurpose.EDITABLE_DRAFT).ok()
        val id=f.model.documents.value.getValue(h).draft!!;val choice=f.consent(id)
        val mutable=choice.sources.toMutableList()
        val gateSource=Files.writeString(f.root.resolve("gate"),"gate")
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        f.disk.beforeRead={location,_->if(location==f.disk.location(gateSource)){entered.complete(Unit);release.await()}}
        val lock=launch{f.runtime.withServices{editor.open(f.disk.location(gateSource)).ok()}}
        try{
         withTimeout(5000){entered.await()}
         val preparing=launch{f.model.prepareObservedSave(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,choice.copy(sources=mutable))}
         yield();preparing.cancelAndJoin();mutable.clear();release.complete(Unit);lock.join();f.model.awaitIdle()
        }finally{release.complete(Unit);lock.cancelAndJoin()}
        val retained=f.model.documents.value.getValue(h).preparedSave!!
        assertTrue(retained.input.bytes>0)
        assertEquals(choice,f.runtime.withServices{editor.preparedObservedSaves().single().request.observedPath})
        assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
        assertEquals(EditorAdmissionPhase.PREPARED,f.model.documents.value.getValue(h).admission!!.phase)
        f.model.close(h)
        val restored=f.model.restoreDraft(id).ok()
        assertEquals(retained,f.model.documents.value.getValue(restored).preparedSave)
        assertEquals(EditorAdmissionPhase.PREPARED,f.model.documents.value.getValue(restored).admission!!.phase)
    } }
    @Test fun actualEnginePreRecordRefusalIsCapturedWithoutInferringFromAnEmptyQueue()=runBlocking { fixture { f ->
        val request=f.request("unchanged original",100)
        val h=f.model.prepareObserved(request,ObservedEditorPurpose.EDITABLE_DRAFT).ok()
        val id=f.model.documents.value.getValue(h).draft!!
        val prepared=f.model.prepareObservedSave(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent(id)).ok()
        f.port.supportReplacement=false
        f.model.dispatch(EditorAction.SubmitObserved(h,prepared.token));f.model.awaitIdle()
        val refused=f.model.documents.value.getValue(h)
        assertEquals(EditorAdmissionPhase.REJECTED,refused.admission!!.phase)
        assertEquals(SaveState.NEEDS_ATTENTION,refused.save!!.state);assertNull(refused.save.jobId)
        assertEquals(FailureCode.UNSUPPORTED,refused.failure!!.code)
        assertEquals("unchanged original",Files.readString(f.disk.path(request.source.location)))
        assertEquals(0,f.port.written);assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
        assertEquals(0,f.owner.inspectJobCustody().ok().pendingAdmissions)
        val input=f.runtime.withServices{editor.privateInputLedger().single()}
        assertEquals(PrivateInputPhase.UNKNOWN,input.phase);assertFalse(input.hasFinalByteReceipt)
        val review=f.runtime.withServices{editor.reviewPrivateInputDisposition(input.inputId).ok()}
        assertEquals(FailureCode.UNSUPPORTED,f.runtime.withServices{(editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)) as Outcome.Failed).failure.code})
    } }
    @Test fun screenShutdownCancelsOwnedPreparationWaitingBehindIndependentActualRead()=runBlocking { fixture { f ->
        val h=f.model.prepareObserved(f.request("actual original",100),ObservedEditorPurpose.EDITABLE_DRAFT).ok()
        val id=f.model.documents.value.getValue(h).draft!!;val choice=f.consent(id)
        val gate=Files.writeString(f.root.resolve("independent"),"independent bytes")
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        f.disk.beforeRead={location,_->if(location==f.disk.location(gate)){entered.complete(Unit);release.await()}}
        val independent=launch{f.runtime.withServices{editor.open(f.disk.location(gate)).ok()}}
        try{
            withTimeout(5000){entered.await()}
            val prepare=async{f.model.prepareObservedSave(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,choice)}
            f.until(h){it.busy}
            withTimeout(5000){f.model.shutdown()}
            assertTrue(prepare.await() is Outcome.Failed);assertTrue(independent.isActive)
            assertTrue(f.model.documents.value.isEmpty());assertTrue(currentCoroutineContext().isActive)
        }finally{release.complete(Unit);independent.cancelAndJoin()}
        assertTrue(f.runtime.withServices{editor.privateInputLedger().isEmpty()})
        assertTrue(f.runtime.withServices{files.jobs().ok()}.isEmpty())
    } }
    @Test fun privateCopyUiUsesOriginalDocumentReviewAndKeepsLegacyCopy()=runBlocking { fixture { f ->
        val h=f.model.prepareObserved(f.request("original private review",100),ObservedEditorPurpose.EDITABLE_DRAFT).ok()
        val id=f.model.documents.value.getValue(h).draft!!
        val prepared=f.model.prepareObservedSave(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,f.consent(id)).ok()
        val copies=f.model.privateInputCopies(h).ok()
        assertEquals(listOf(prepared.input.id),copies.map{it.inputId})
        val review=f.model.reviewPrivateInputCopy(h,prepared.input.id).ok()
        assertEquals(FailureCode.UNSUPPORTED,review.refusal!!.code)
        repeat(40){assertSame(review,f.model.reviewPrivateInputCopy(h,prepared.input.id).ok())}
        assertEquals(FailureCode.UNSUPPORTED,(f.model.discardPrivateInputCopy(review,Instant.EPOCH,true) as Outcome.Failed).failure.code)
        assertEquals(PrivateInputPhase.PREPARED,f.runtime.withServices{editor.privateInputLedger().single().phase})
        assertEquals(SaveState.PREPARED,f.model.documents.value.getValue(h).save!!.state)
        f.model.close(h)
        assertTrue(f.model.discardPrivateInputCopy(review,Instant.EPOCH,true) is Outcome.Failed)
        assertTrue(f.runtime.withServices{files.jobs().ok().isEmpty()})
    } }

}
