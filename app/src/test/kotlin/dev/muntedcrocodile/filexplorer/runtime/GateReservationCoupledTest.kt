package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.ArchiveLimits
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import dev.muntedcrocodile.filexplorer.search.SearchService
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.workspace.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Actual Native Gate/original Application/Engine/context retirement. Only external
 * source/target and unused auxiliary UI facilities are controlled host fixtures. */
class GateReservationCoupledTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 private fun digest(bytes:ByteArray)=Digest(ChecksumAlgorithm.SHA256,MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)})
 @Test fun originalNamedEditorAndGateRecoverOnlySamePendingReceiptBeforeRootMayStop()=runBlocking<Unit>{
  val f=GateInputFixture();f.open();val external=Files.createTempDirectory("gate-reservation-external-");val disk=DiskBackend()
  val target=Files.writeString(external.resolve("target"),"old text")
  val controlledTarget=NativeDraftTargetBackend(disk,target).apply{reportAccess=false}
  val externalFiles=BackendFileWorkspace(BackendRegistry(listOf(controlledTarget)),f.lease)
  val files=NativeDraftObservedFiles(disk,externalFiles).apply{reportAccess=false} // controlled external metadata only; original managed issuer remains f.lease

  var lostReserve=true;var lostSettlement=true;var reserves=0;var prepares=0;var settlements=0
  val originalReserve=CancellationException("test-after-real-Gate-reserve")
  val originalSettlement=CancellationException("test-after-real-Gate-ACK")
  val view=object:DraftStore by f.view {
   override fun reserveOwnedInput(expectedBytes:Long,expectedDigest:Digest,retain:(OwnedEditorInput)->Unit):Outcome<OwnedEditorInput>{
    reserves++;val result=f.view.reserveOwnedInput(expectedBytes,expectedDigest,retain)
    if(lostReserve){lostReserve=false;throw originalReserve};return result
   }
   override suspend fun prepareReservedOwnedInput(original:OwnedEditorInput,bytes:ByteArray):PrivateEditorInput{prepares++;return f.view.prepareReservedOwnedInput(original,bytes)}
   override suspend fun settleUnstartedOwnedInput(original:OwnedEditorInput,retain:(OwnedEditorInputUnstartedSettlement)->Unit):Outcome<Unit>{
    settlements++;val result=f.view.settleUnstartedOwnedInput(original,retain)
    if(lostSettlement){lostSettlement=false;throw originalSettlement};return result
   }
  }
  val editor=EditorService.withOwnedInputReservations(files,view)
  var saved:WorkspaceRecord?=null
  val workspace=WorkspaceController.open(files,object:WorkspaceStore{override fun load()=saved;override fun commit(record:WorkspaceRecord){saved=record};override fun close(){}}).ok()
  val archiveRoot=Files.createDirectory(external.resolve("unused-archive-fixture"))
  val archives=RuntimeArchives(files,archiveRoot,ArchiveLimits(),policy=JobPolicy())
  val services=RuntimeServices(files,workspace,editor,SearchService(files),archives,f.borrow.connections,JobPolicy(),{Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No submitted fixture job"))})
  var closes=0
  val runtime=ApplicationRuntime(services){closes++;editor.close();workspace.shutdown();archives.shutdown();f.close()}
  val owner=ApplicationRuntimeOwner(RuntimeAssembler{runtime});owner.open().ok()
  try{
   val source=files.observation(disk.location(target));val id=runtime.withServices{editor.openObservedDraft(ObservedReadRequest(ObservedPathSource(source.location,PathObservation.from(source)),Instant.EPOCH,1024)).ok()}
   runtime.withServices{editor.edit(id,TextRange(0,3),"new 界").ok()};val before=runtime.withServices{editor.snapshot(id).ok()}
   val selected=files.observation(disk.location(target));val parent=files.inspect(disk.location(external)).ok()
   val consent=ObservedPathConsent(listOf(ObservedPathSource(selected.location,PathObservation.from(selected))),ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=4096))
   try{runtime.withServices{editor.prepareObservedSave(id,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,consent)};fail("Original reservation delivery lost")}
   catch(actual:CancellationException){assertTrue(actual===originalReserve||actual.cause===originalReserve)}
   val opening=runtime.withServices{editor.inputPreparationAttention(id).single()}
   assertEquals(1,reserves);assertEquals(0,prepares);assertEquals(EditorInputPhase.ATTENTION,opening.phase)
   assertEquals(FailureCode.CONFLICT,(owner.shutdown() as Outcome.Failed).failure.code);assertEquals(RuntimePhase.OPEN,owner.state.value.phase);assertEquals(0,closes)
   try{runtime.withServices{editor.settleUnstartedInputPreparation(opening.id)};fail("Original Gate ACK delivery lost")}
   catch(actual:CancellationException){assertTrue(actual===originalSettlement||actual.cause===originalSettlement)}
   assertEquals(1,settlements);assertEquals(FailureCode.CONFLICT,(owner.shutdown() as Outcome.Failed).failure.code);assertEquals(0,closes)
   runtime.withServices{editor.settleUnstartedInputPreparation(opening.id).ok()}
   assertEquals(1,settlements);assertEquals(0,prepares);assertTrue(editor.inputPreparationAttention(id).isEmpty())
   assertTrue(f.lease.files.managedInputs().ok().isEmpty());assertTrue(f.view.inputPreparations().isEmpty())
   assertEquals(before,editor.snapshot(id).ok());assertNull(editor.snapshot(id).ok().save);assertEquals("old text",Files.readString(target));assertEquals(1,files.opens)
   owner.shutdown().ok();assertEquals(1,closes);assertEquals(RuntimePhase.CLOSED,owner.state.value.phase)
  }finally{owner.shutdown();f.close();external.toFile().deleteRecursively()}
 }
 @Test fun oldInflightEncodingAndNewReservationsShareSameByteLimitWithoutQuotaPoison()=runBlocking<Unit>{
  val f=GateInputFixture();f.open();val entered=CountDownLatch(1);val release=CountDownLatch(1);var old:OwnedEditorInput?=null
  try{
   val legacy=async(Dispatchers.IO){f.view.stageOwned(byteArrayOf(7)){old=it;entered.countDown();check(release.await(5,TimeUnit.SECONDS))}}
   assertTrue(entered.await(2,TimeUnit.SECONDS))
   val reservation=f.view.reserveOwnedInput(32L*1024*1024,Digest(ChecksumAlgorithm.SHA256,"a".repeat(64))){}.ok()
   var called=false;val over=f.view.reserveOwnedInput(32L*1024*1024,Digest(ChecksumAlgorithm.SHA256,"b".repeat(64))){called=true}
   assertTrue(over is Outcome.Failed);assertFalse(called);assertEquals("OPEN",f.owner.residentDrafts.snapshot()!!.phase)
   assertTrue(f.view.settleUnstartedOwnedInput(checkNotNull(old)){fail("Legacy owner cannot gain new proof")} is Outcome.Failed)
   release.countDown();val input=legacy.await();val cap=checkNotNull(f.view.managedInput(input))
   var receipt:OwnedEditorInputUnstartedSettlement?=null;f.view.settleUnstartedOwnedInput(reservation){receipt=it}.ok();f.view.verifyUnstartedOwnedInputSettlement(reservation,receipt!!).ok()
   val review=f.lease.reviewManagedInputDiscard(cap).ok();f.lease.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
   assertEquals(0,f.owner.residentDrafts.snapshot()!!.activeOperations)
  }finally{release.countDown();f.close()}
 }
}
