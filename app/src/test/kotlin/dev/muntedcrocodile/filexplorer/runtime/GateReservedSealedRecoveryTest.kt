package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

/** Actual original App/Lease/Gate/Native recovery+durable Editor sidecar. External
 * file metadata/reader is a controlled host fixture, no generic/provider proof. */
class GateReservedSealedRecoveryTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 @Test fun namedOriginalEditorRecoversSameActualSealedInputThenExplicitNativeDisposition()=runBlocking<Unit>{
  val f=GateInputFixture();f.open();val external=Files.createTempDirectory("gate-reserved-sealed-external-")
  val disk=DiskBackend();val target=Files.writeString(external.resolve("target"),"old text")
  val targetPort=NativeDraftTargetBackend(disk,target).apply{reportAccess=false}
  val files=NativeDraftObservedFiles(disk,BackendFileWorkspace(BackendRegistry(listOf(targetPort)),f.lease)).apply{reportAccess=false}
  var prepares=0;var originalInput:PrivateEditorInput?=null
  val loss=CancellationException("test-after-original-Native-SEALED")
  val view=object:DraftStore by f.view {
   override suspend fun prepareReservedOwnedInput(original:OwnedEditorInput,bytes:ByteArray):PrivateEditorInput {
    prepares++;originalInput=f.view.prepareReservedOwnedInput(original,bytes);throw loss
   }
  }
  val editor=EditorService.withOwnedInputReservations(files,view)
  try{
   val selected=files.observation(disk.location(target));val id=editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(selected.location,PathObservation.from(selected)),Instant.EPOCH,1024)).ok()
   editor.edit(id,TextRange(0,3),"new 界").ok();val before=editor.snapshot(id).ok()
   val now=files.observation(disk.location(target));val parent=files.inspect(disk.location(external)).ok()
   val consent=ObservedPathConsent(listOf(ObservedPathSource(now.location,PathObservation.from(now))),ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=4096))
   try{editor.prepareObservedSave(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent);fail("Lost actual original input delivery")}
   catch(actual:CancellationException){assertTrue(actual===loss||actual.cause===loss)}
   val owner=editor.inputPreparationAttention(id).single()
   assertTrue(editor.beginRetirement() is Outcome.Failed)
   assertTrue(editor.settleUnstartedInputPreparation(owner.id) is Outcome.Failed) // ever-invoked/actualNative cannot become no-effect
   val facts=editor.recoverInputPreparation(owner.id).ok();assertEquals(PrivateInputPhase.PREPARED,facts.phase)
   assertEquals(originalInput!!.id,facts.inputId);assertEquals(1,prepares);assertEquals(1,files.opens)
   assertSame(originalInput,editor.inputPreparationAttention().single{it.id==owner.id}.input)
   assertNotNull(f.view.managedInput(originalInput!!));assertNull(f.view.managedInput(originalInput!!.copy()))
   assertEquals(before,editor.snapshot(id).ok());assertNull(editor.snapshot(id).ok().save);assertEquals("old text",Files.readString(target))
   val review=editor.reviewPrivateInputDisposition(facts.inputId).ok();assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.eligibility)
   editor.discardPrivateInput(review,ExplicitPrivateInputDiscard(Instant.EPOCH,true)).ok()
   assertTrue(editor.inputPreparationAttention(id).isEmpty());assertEquals(PrivateInputPhase.DISPOSED,f.view.privateInputFacts().single().phase)
   editor.close();f.close()
  }finally{
   editor.close();f.close();external.toFile().deleteRecursively()
  }
 }
}
