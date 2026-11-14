package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.connections.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import javax.crypto.SecretKey

/** Real original Native journal/session/producer; injected delivery wrapper always
 * delegates production to that exact actual issuer, never scripts a positive cap. */
abstract class GateDraftRecoveryFixture {
 protected fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 protected inner class Fixture {
  val root=Files.createTempDirectory("gate-draft-recover-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  internal val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  internal val resident=owner.residentJobs
  internal lateinit var borrow:ApplicationInfrastructure.Borrow
  internal lateinit var lease:ApplicationResidentJobs.Lease
  internal lateinit var store:GateDraftStore
  internal val foreign=ArrayList<GateDraftStore>()
  val caps=ArrayList<PreparedManagedInput>()
  suspend fun open(){
   borrow=owner.borrow{};lease=resident.borrow(borrow,JobPolicy(),ApplicationJobCustody(),{emptyList()}){}
   store=GateDraftStore.open(borrow.privateDirectories.getValue("drafts")){}
  }
  fun retainHeld(){held+=this}
  suspend fun closeHealthy(){
   for(cap in caps){
    val review=lease.files.reviewManagedInputDiscard(cap).ok()
    lease.files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   }
   resident.release(lease);owner.release(borrow.generation)
   resident.quiesceWorkAndJoin().ok();resident.reconcileEffects().ok();resident.closeAndJoin().ok()
   foreign.forEach{it.close()};store.close();owner.closeAndJoin().ok();root.toFile().deleteRecursively()
  }
 }
 protected companion object{val held=ArrayList<Any>()}
}
class GateDraftRecoveryTest:GateDraftRecoveryFixture() {
 @Test fun lostActualSealedDeliveryRecoversOriginalAndRetainerFailureKeepsSameInputForExplicitRecovery()=runBlocking<Unit>{
  val f=Fixture();f.open()
  var verified=false
  try{
   val originalCE=CancellationException("Controlled lost original Core delivery")
   var productions=0;var recoveryCalls=0
   val actualFiles=f.lease.files
   val delivery=object:FileWorkspace by actualFiles {
    override suspend fun prepareManagedInput(bytes:ByteArray,retain:(ManagedInputPreparation)->Unit):Outcome<PreparedManagedInput>{
     productions++;val result=actualFiles.prepareManagedInput(bytes,retain);assertTrue(result is Outcome.Success)
     f.caps+=(result as Outcome.Success).value // original cap BEFORE lost outer delivery
     throw originalCE
    }
    override suspend fun recoverPreparedManagedInput(original:ManagedInputPreparation,retain:(PreparedManagedInput)->Unit):Outcome<Unit>{
     recoveryCalls++;return actualFiles.recoverPreparedManagedInput(original,retain)
    }
   }
   val bytes="original 界\n🐊".toByteArray();var owned:OwnedEditorInput?=null
   try{f.store.stageThrough(delivery,bytes){owned=it};fail("Lost delivery") }catch(actual:CancellationException){assertSame(originalCE,actual)}
   assertEquals(1,productions);assertEquals(EditorInputPhase.ATTENTION,owned!!.snapshot().phase);assertNull(owned!!.snapshot().input)
   val originalRow=actualFiles.managedInputs().ok().single();assertEquals(ManagedPreparationPhase.SEALED,originalRow.phase)
   val copied=object:OwnedEditorInput{override fun snapshot()=owned!!.snapshot()}
   assertEquals(FailureCode.INVALID_INPUT,(f.store.recoverThrough(delivery,copied){fail("Facts cannot recover")} as Outcome.Failed).failure.code);assertEquals(0,recoveryCalls)
   var captured:PrivateEditorInput?=null;val retainerCE=CancellationException("Controlled lost recovered delivery")
   try{f.store.recoverThrough(delivery,owned!!){captured=it;throw retainerCE};fail("Retainer cancellation") }catch(actual:CancellationException){assertSame(retainerCE,actual)}
   assertNotNull(captured);assertSame(captured,owned!!.snapshot().input);assertEquals(EditorInputPhase.ATTENTION,owned!!.snapshot().phase);assertNull(f.store.managedInput(captured!!))
   f.store.recoverThrough(delivery,owned!!){assertSame(captured,it)}.ok()
   assertEquals(2,recoveryCalls);assertEquals(1,productions);assertEquals(EditorInputPhase.SEALED,owned!!.snapshot().phase)
   val cap=checkNotNull(f.store.managedInput(captured!!));assertSame(f.caps.single(),cap);assertEquals(originalRow.ref,cap.seal.ref);assertEquals(bytes.size.toLong(),cap.seal.sizeBytes)
   f.store.validateThrough(actualFiles,captured!!);assertNull(f.store.managedInput(captured!!.copy()))
   assertEquals(1,actualFiles.managedInputs().ok().size);verified=true
  }finally{if(verified)f.closeHealthy()else f.retainHeld()}
 }
 @Test fun actualRegisteredDraftViewAndResidentLeaseForwardAndOldGenerationCannotRecover()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-draft-recover-view-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root});val borrow=owner.borrow{}
  val resident=owner.residentJobs;val custody=ApplicationJobCustody();val lease=resident.borrow(borrow,JobPolicy(),custody,{emptyList()}){}
  val view=owner.residentDrafts.borrow(borrow,lease){}
  try{
   var original:OwnedEditorInput?=null;val input=view.stageOwned("actual registered view".toByteArray()){original=it}
   val cap=checkNotNull(view.managedInput(input))
   view.recoverOwnedInput(original!!){assertSame(input,it)}.ok()
   view.close();resident.release(lease);owner.release(borrow.generation)
   try{view.recoverOwnedInput(original!!){fail("Old generation")};fail("Old view must refuse") }catch(_:IllegalStateException){}
   val next=owner.borrow{};val nextLease=resident.borrow(next,JobPolicy(),custody,{emptyList()}){};val current=owner.residentDrafts.borrow(next,nextLease){}
   try{
    current.recoverOwnedInput(original!!){assertSame(input,it)}.ok();assertNull(view.managedInput(input));assertSame(cap,current.managedInput(input))
    val review=nextLease.files.reviewManagedInputDiscard(cap).ok()
    nextLease.files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   }
   finally{current.close();resident.release(nextLease);owner.release(next.generation)}
   resident.quiesceWorkAndJoin().ok();resident.reconcileEffects().ok();resident.closeAndJoin().ok();owner.closeAndJoin().ok()
  }finally{if(owner.closeAndJoin() is Outcome.Success)root.toFile().deleteRecursively()else held+=owner}
 }
}
/** Contradictory original bytes deliberately keep both genuine caps and their
 * Root/store. A separate class supplies JVM isolation, never disposal evidence. */
class GateDraftContradictoryRecoveryHeldTest:GateDraftRecoveryFixture() {
 @Test fun foreignStoreCommittedReferenceAndOriginalExpectedDigestRefuseWithoutNewProduction()=runBlocking<Unit>{
  val f=Fixture();f.open()
  var foreign:GateDraftStore?=null
  try{
   var owned:OwnedEditorInput?=null
   val input=f.store.stageThrough(f.lease.files,"same original".toByteArray()){owned=it}
   f.caps+=checkNotNull(f.store.managedInput(input))
   val foreignMember=f.borrow.privateDirectories.getValue("drafts").child("foreign",true){}
   foreign=GateDraftStore.open(foreignMember){};f.foreign+=foreign
   assertEquals(FailureCode.INVALID_INPUT,(foreign.recoverThrough(f.lease.files,owned!!){fail("Foreign actual store")} as Outcome.Failed).failure.code)
   val source=SourceObject(Location.Local(AbsolutePath("/fixture-target")),ObjectEvidence("id","version"))
   val record=DraftRecord(DraftId(UUID.randomUUID().toString()),ObservedObject(source.location,source.expected),"same original",TextFormat("UTF-8",ByteOrderMark.NONE),0,input.digest,input.digest,emptyList(),emptyList(),SaveAttempt(input,source,0,SavePolicy.REQUIRE_ATOMIC,SaveState.PREPARED))
   f.store.commit(record)
   assertEquals(FailureCode.CONFLICT,(f.store.recoverThrough(f.lease.files,owned!!){fail("Committed input guard")} as Outcome.Failed).failure.code)
   assertNotNull(f.store.managedInput(input))
   val actualFiles=f.lease.files;var recoveryCalls=0
   val corruptBeforeOriginalNative=object:FileWorkspace by actualFiles {
    override suspend fun prepareManagedInput(bytes:ByteArray,retain:(ManagedInputPreparation)->Unit):Outcome<PreparedManagedInput>{
     bytes[0]=(bytes[0].toInt() xor 1).toByte()
     return actualFiles.prepareManagedInput(bytes,retain).also{if(it is Outcome.Success)f.caps+=it.value}
    }
    override suspend fun recoverPreparedManagedInput(original:ManagedInputPreparation,retain:(PreparedManagedInput)->Unit):Outcome<Unit>{recoveryCalls++;return actualFiles.recoverPreparedManagedInput(original,retain)}
   }
   var wrong:OwnedEditorInput?=null
   try{f.store.stageThrough(corruptBeforeOriginalNative,"frozen before Engine".toByteArray()){wrong=it};fail("Native seal differs from pre-call frozen bytes") }catch(_:IllegalStateException){}
   assertEquals(FailureCode.CONFLICT,(f.store.recoverThrough(corruptBeforeOriginalNative,wrong!!){fail("Cannot adopt contradictory actual seal")} as Outcome.Failed).failure.code)
   assertEquals(0,recoveryCalls);assertEquals(2,actualFiles.managedInputs().ok().size)
  }finally{f.retainHeld()}
 }
}
