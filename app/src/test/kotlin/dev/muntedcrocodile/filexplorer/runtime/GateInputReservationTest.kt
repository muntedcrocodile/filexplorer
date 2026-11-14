package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.SecretKey
import kotlin.coroutines.EmptyCoroutineContext

/** Actual original Application/Lease/Gate/Native catalog, no Android/SSH/Editor
 * mode selection. Unknown fixture uses a separate class/JVM, never global clear. */
internal class GateInputFixture {
 val root=Files.createTempDirectory("gate-input-reservation-")
 val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
 val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
 lateinit var borrow:ApplicationInfrastructure.Borrow
 lateinit var lease:ApplicationResidentJobs.Lease
 lateinit var view:DraftStore
 private var closed=false
 suspend fun open(){
  borrow=owner.borrow{};owner.residentDrafts.preparePrimary(borrow)
  lease=owner.residentJobs.borrow(borrow,JobPolicy(),ApplicationJobCustody(),{emptyList()}){}
  view=owner.residentDrafts.borrow(borrow,lease){}
 }
 suspend fun close(){if(closed)return;view.close();owner.residentJobs.release(lease);owner.release(borrow.generation);owner.closeAndJoin().ok();closed=true;root.toFile().deleteRecursively()}
 companion object{fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}}
}
private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
private fun digest(bytes:ByteArray)=Digest(ChecksumAlgorithm.SHA256,MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)})

class GateInputReservationTest {
 @Test fun capturedBeforeCoreDispatchAndActualNeverPreparedReceiptReusesSlots()=runBlocking<Unit>{
  val f=GateInputFixture();f.open()
  try{
   repeat(70){
    var captured:OwnedEditorInput?=null
    val owner=f.view.reserveOwnedInput(3,digest(byteArrayOf(1,2,3))){actual->
     captured=actual;assertEquals(EditorInputPhase.PREPARING,actual.snapshot().phase)
     assertTrue(hasGateInputRetirementDependencyOnCurrentThread())
     assertTrue(runBlocking(NonCancellable){runtimeRetirementDependency()}) // own guard even without Editor helper
     assertTrue(runBlocking{f.lease.files.managedInputs().ok()}.isEmpty()) // reservation task not started yet
     try{f.view.close();fail("Actual opening cannot vanish with its view")}catch(_:IllegalStateException){}
    }.ok()
    assertSame(owner,captured)
    var receipt:OwnedEditorInputUnstartedSettlement?=null
    f.view.settleUnstartedOwnedInput(owner){pending->receipt=pending;assertTrue(runBlocking(NonCancellable){f.view.verifyUnstartedOwnedInputSettlement(owner,pending)} is Outcome.Failed)}.ok()
    f.view.verifyUnstartedOwnedInputSettlement(owner,checkNotNull(receipt)).ok()
    assertTrue(f.view.settleUnstartedOwnedInput(owner){fail("No reissue")} is Outcome.Failed)
    assertTrue(f.view.verifyUnstartedOwnedInputSettlement(owner,object:OwnedEditorInputUnstartedSettlement{}) is Outcome.Failed)
    assertTrue(f.view.inputPreparations().isEmpty());assertTrue(f.lease.files.managedInputs().ok().isEmpty())
    assertEquals(0,f.owner.residentDrafts.snapshot()!!.activeOperations)
   }
  }finally{f.close()}
 }
 @Test fun retainerOriginalCancellationStillOwnsReservationWithoutStartingProduction()=runBlocking<Unit>{
  val f=GateInputFixture();f.open()
  try{
   var captured:OwnedEditorInput?=null;val original=CancellationException("test-original-retainer")
   try{f.view.reserveOwnedInput(4,digest(byteArrayOf(1,2,3,4))){captured=it;throw original};fail("Expected original retainer failure")}
   catch(actual:CancellationException){assertSame(original,actual)}
   assertEquals(EditorInputPhase.ATTENTION,captured!!.snapshot().phase)
   var receipt:OwnedEditorInputUnstartedSettlement?=null
   f.view.settleUnstartedOwnedInput(captured!!){receipt=it}.ok();f.view.verifyUnstartedOwnedInputSettlement(captured!!,receipt!!).ok()
   assertTrue(f.lease.files.managedInputs().ok().isEmpty());assertTrue(f.view.inputPreparations().isEmpty())
  }finally{f.close()}
 }
 @Test fun actualNativePrepareFreezesOriginalBytesAndCannotBecomeNeverStarted()=runBlocking<Unit>{
  val f=GateInputFixture();f.open()
  try{
   val bytes="original 界 native bytes".toByteArray();val expected=digest(bytes)
   val owner=f.view.reserveOwnedInput(bytes.size.toLong(),expected){}.ok()
   val preparing=async(start=CoroutineStart.UNDISPATCHED){f.view.prepareReservedOwnedInput(owner,bytes)}
   bytes.fill(0)
   val input=preparing.await();val cap=checkNotNull(f.view.managedInput(input));assertEquals(expected,input.digest);assertEquals(expected.hex,cap.seal.sha256)
   assertSame(input,owner.snapshot().input);f.view.validate(input)
   assertTrue(f.view.settleUnstartedOwnedInput(owner){fail("Production cannot become no-effect")} is Outcome.Failed)
   val review=f.lease.reviewManagedInputDiscard(cap).ok();assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.facts.eligibility)
   f.lease.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
  }finally{f.close()}
 }
 @Test fun copiedPublicOwnerAndSameFactsWrongIssuerRefuseBeforeCoreOrBytes()=runBlocking<Unit>{
  val f=GateInputFixture();f.open()
  try{
   val d=digest(byteArrayOf(1));val owner=f.view.reserveOwnedInput(1,d){}.ok()
   val fake=GateInputOpening.issue(Any(),owner.snapshot().id,1,d,f.lease)
   assertTrue(f.view.settleUnstartedOwnedInput(fake){fail("Foreign issuer")} is Outcome.Failed)
   try{f.view.prepareReservedOwnedInput(fake,byteArrayOf(1));fail("Foreign opening")}catch(_:IllegalStateException){}
   var receipt:OwnedEditorInputUnstartedSettlement?=null;f.view.settleUnstartedOwnedInput(owner){receipt=it}.ok()
   assertTrue(f.view.verifyUnstartedOwnedInputSettlement(fake,receipt!!) is Outcome.Failed)
   f.view.verifyUnstartedOwnedInputSettlement(owner,receipt!!).ok()
  }finally{f.close()}
 }
}

class GateInputUnknownPublicationTest {
 @Test fun failedPendingReceiptReceiverNeverAcknowledgesOrReissuesAndKeepsOriginalView()=runBlocking<Unit>{
  val f=GateInputFixture();f.open();val owner=f.view.reserveOwnedInput(0,digest(byteArrayOf())){}.ok()
  var pending:OwnedEditorInputUnstartedSettlement?=null
  val original=CancellationException("test-receipt-before-ack")
  try{f.view.settleUnstartedOwnedInput(owner){pending=it;throw original};fail("Original receiver fault")}
  catch(actual:CancellationException){assertSame(original,actual)}
  assertTrue(f.view.verifyUnstartedOwnedInputSettlement(owner,pending!!) is Outcome.Failed)
  assertTrue(f.view.settleUnstartedOwnedInput(owner){fail("Cannot reissue unknown")} is Outcome.Failed)
  try{f.view.close();fail("Unknown original opening cannot release view")}catch(_:IllegalStateException){}
  assertEquals(1,f.view.inputPreparations().size);assertTrue(f.owner.residentDrafts.snapshot()!!.activeOperations>0)
  held+=f // Actual original Native/control/root owner intentionally HELD. JVM exit is NOT retirement.
 }
 companion object{private val held=ArrayList<Any>()}
}
