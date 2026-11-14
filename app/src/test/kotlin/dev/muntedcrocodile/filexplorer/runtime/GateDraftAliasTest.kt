package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.connections.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import javax.crypto.SecretKey

abstract class GateDraftAliasFixture {
 protected fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 protected fun changed(record:DraftRecord,text:String):DraftRecord {
  val hex=java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString(""){"%02x".format(it)}
  return record.copy(text=text,contentDigest=Digest(ChecksumAlgorithm.SHA256,hex),revision=record.revision+1)
 }
 protected inner class Fixture {
  val root=Files.createTempDirectory("gate-draft-alias-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  internal val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  internal val resident=owner.residentJobs
  internal lateinit var borrow:ApplicationInfrastructure.Borrow
  internal lateinit var lease:ApplicationResidentJobs.Lease
  internal lateinit var store:GateDraftStore
  lateinit var opening:GateDraftOpening
  internal val foreign=ArrayList<GateDraftStore>()
  val caps=ArrayList<PreparedManagedInput>()
  var failClose=false
  suspend fun open(){
   borrow=owner.borrow{};lease=resident.borrow(borrow,JobPolicy(),ApplicationJobCustody(),{emptyList()}){}
   opening=GateDraftOpening{actual->val result=actual.close();if(failClose){failClose=false;Outcome.Failed(Failure(FailureCode.IO,"Owned fixture after-close failure"))}else result}
   store=GateDraftStore.openOwned(borrow.privateDirectories.getValue("drafts"),opening){}
  }
  suspend fun record():DraftRecord {
   val input=store.stageThrough(lease.files,"native original".toByteArray()){}
   caps+=checkNotNull(store.managedInput(input)) // BEFORE any commit/poison makes its getter unavailable
   val source=SourceObject(Location.Local(AbsolutePath("/controlled-fixture-target")),ObjectEvidence("target","revision"))
   return DraftRecord(DraftId(UUID.randomUUID().toString()),ObservedObject(source.location,source.expected),"native original",TextFormat("UTF-8",ByteOrderMark.NONE),0,input.digest,input.digest,emptyList(),emptyList(),SaveAttempt(input,source,0,SavePolicy.REQUIRE_ATOMIC,SaveState.SUBMITTING))
  }
  fun retainHeld(){held+=this} // same actual Root/store/foreign/caps, never equal-facts recovery
  suspend fun closeHealthy(){
   for(cap in caps){
    val review=lease.files.reviewManagedInputDiscard(cap).ok()
    lease.files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   }
   resident.release(lease);owner.release(borrow.generation);resident.quiesceWorkAndJoin().ok();resident.reconcileEffects().ok();resident.closeAndJoin().ok()
   foreign.forEach{it.close()}
   store.close();owner.closeAndJoin().ok();root.toFile().deleteRecursively()
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
class GateDraftAliasTest:GateDraftAliasFixture() {
 @Test fun actualCommittedLoadMayReturnOriginalButCopiedCommitAndForeignStoreCannotMint()=runBlocking<Unit>{
  val f=Fixture();f.open()
  var verified=false
  try{
   val record=f.record();val original=record.save!!.input;val cap=checkNotNull(f.store.managedInput(original))
   f.store.commit(record);assertSame(original,f.store.load(record.id)!!.save!!.input)
   assertSame(cap,f.store.managedInput(f.store.load(record.id)!!.save!!.input));assertNull(f.store.managedInput(original.copy()))
   val otherMember=f.borrow.privateDirectories.getValue("drafts").child("foreign",true){}
   val other=GateDraftStore.open(otherMember){};f.foreign+=other
   other.commit(record)
   assertNull(other.managedInput(original));assertNull(other.managedInput(other.load(record.id)!!.save!!.input))
   val copied=record.copy(save=record.save!!.copy(input=original.copy()))
   assertArrayEquals(DraftPersistenceCodec.encode(record),DraftPersistenceCodec.encode(copied))
   f.store.commit(copied)
   assertNotSame(original,f.store.load(record.id)!!.save!!.input)
   assertNull(f.store.managedInput(f.store.load(record.id)!!.save!!.input))
   f.store.commit(record);assertSame(original,f.store.load(record.id)!!.save!!.input)
   verified=true
  }finally{if(verified)f.closeHealthy()else f.retainHeld()}
 }
}
class GateDraftChangedBytesHeldTest:GateDraftAliasFixture() {
 @Test fun changedActualBytesPoisonStoreWithoutReusingKnownCommitBinding()=runBlocking<Unit>{
  val f=Fixture();f.open()
  try{
   val record=f.record();val original=record.save!!.input;f.store.commit(record)
   Files.write(f.root.resolve("runtime/drafts/draft-${record.id.value}.bin"),DraftPersistenceCodec.encode(changed(record,"unexpected change")))
   try{f.store.load(record.id);fail("Changed bytes cannot alias") }catch(_:IllegalStateException){}
   assertEquals("HELD",f.opening.snapshot().phase);assertNull(f.store.managedInput(original))
  }finally{f.retainHeld()}
 }
}
class GateDraftPublicationHeldTest:GateDraftAliasFixture() {
 @Test fun postMutationAcknowledgementLossCannotPublishOrReusePreviousBinding()=runBlocking<Unit>{
  val f=Fixture();f.open()
  try{
   val record=f.record();val original=record.save!!.input;f.store.commit(record)
   f.failClose=true
   val changed=changed(record,"new committed bytes")
   try{f.store.commit(changed);fail("Auxiliary close uncertainty") }catch(_:java.io.IOException){}
   assertArrayEquals(DraftPersistenceCodec.encode(changed),Files.readAllBytes(f.root.resolve("runtime/drafts/draft-${record.id.value}.bin")))
   assertEquals("HELD",f.opening.snapshot().phase);assertNull(f.store.managedInput(original))
   try{f.store.load(record.id);fail("No older binding reuse") }catch(_:IllegalStateException){}
   repeat(2){assertTrue(f.opening.close() is Outcome.Failed)}
  }finally{f.retainHeld()}
 }
}
