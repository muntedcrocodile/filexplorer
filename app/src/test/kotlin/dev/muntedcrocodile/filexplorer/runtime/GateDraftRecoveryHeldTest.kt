package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.util.UUID

/** Real Native journal/producer/control channels. The close-report fault is an
 * actual opened-channel after-close TEST wrapper, not a production recovery hook. */
class GateDraftRecoveryHeldTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 @Test fun originalRetirementAndActualMetadataCloseUnknownCannotBeClearedByStagingRecovery()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-draft-recover-held-")
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){};val context=gate.initializeEvidence{}
  val jobs=member.child("jobs",true){};val drafts=member.child("drafts",true){}
  val journal=OwnedFileJobJournal.open(jobs){}
  var inject=false
  val opening=GateDraftOpening{actual->val result=actual.close();if(inject){inject=false;Outcome.Failed(Failure(FailureCode.IO,"Actual fixture post-close report fault"))}else result}
  val store=GateDraftStore.openOwned(drafts,opening){}
  lateinit var engine:DurableJobEngine
  val factory=journal.managedInputsWithRetirement(context,onInputRetired={assertTrue(store.captureInputRetirement(engine,it))})
  val registry=BackendRegistry(emptyList())
  engine=DurableJobEngine.openManaged(registry,OwnedJobJournal(journal),factory,onOwnerOpened={engine=it;store.bindRetirementIssuer(it)})
  val originalFiles=BackendFileWorkspace(registry,engine);var recoverCalls=0
  val files=object:FileWorkspace by originalFiles {
   override suspend fun recoverPreparedManagedInput(original:ManagedInputPreparation,retain:(PreparedManagedInput)->Unit):Outcome<Unit>{recoverCalls++;return originalFiles.recoverPreparedManagedInput(original,retain)}
  }
  var retainedCap:PreparedManagedInput?=null
  try{
   var disposed:OwnedEditorInput?=null
   val input=store.stageThrough(files,"original disposition".toByteArray()){disposed=it}
   val cap=checkNotNull(store.managedInput(input));val review=files.reviewManagedInputDiscard(cap).ok()
   files.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
   assertEquals(FailureCode.CONFLICT,(store.recoverThrough(files,disposed!!){fail("Actual retired input cannot return")} as Outcome.Failed).failure.code)
   assertEquals(0,recoverCalls)
   var original:OwnedEditorInput?=null
   val kept=store.stageThrough(files,"actual held metadata".toByteArray()){original=it}
   retainedCap=checkNotNull(store.managedInput(kept)) // capture BEFORE deliberate metadata poisoning
   val record=DraftRecord(DraftId(UUID.randomUUID().toString()),ObservedObject(Location.Local(AbsolutePath("/controlled-target")),ObjectEvidence(null,null)),"actual held metadata",TextFormat("UTF-8",ByteOrderMark.NONE),0,kept.digest,kept.digest,emptyList(),emptyList())
   inject=true
   try{store.commit(record);fail("Actual auxiliary report failure") }catch(_:java.io.IOException){}
   assertEquals("HELD",opening.snapshot().phase)
   repeat(2){assertTrue(store.recoverThrough(files,original!!){fail("Metadata uncertainty cannot be cleared")} is Outcome.Failed)}
   assertEquals(0,recoverCalls);assertNull(store.managedInput(kept));assertSame(kept,original!!.snapshot().input)
  }finally{
   held.add(listOf(engine,store,opening,gate,retainedCap)) // retain original issuer/cap/bytes strongly
   val failure=runCatching{engine.shutdown()}.exceptionOrNull()
   assertTrue(failure is JobOwnerCloseDeferred&&engine.recognizesCloseDeferral(failure))
   // Intentional held class: no primary/native reset, byte deletion or exit-as-retirement.
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
