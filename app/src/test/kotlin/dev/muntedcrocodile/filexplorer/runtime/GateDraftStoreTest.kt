package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.connections.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.SecretKey

class GateDraftStoreTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 @Test fun originalDraftFormatRoundTripsViaActualNativeChannelsAndEnumeration()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-draft-records-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  var opening:GateDraftOpening?=null
  try{
   val store=GateDraftStore.open(member){opening=it;assertEquals("OPENING",it.snapshot().phase);assertFalse(it.snapshot().ownerRetained)}
   val id=DraftId(UUID.randomUUID().toString());val bytes="one\n🐊".toByteArray()
   val digest=Digest(ChecksumAlgorithm.SHA256,MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)})
   val record=DraftRecord(id,ObservedObject(Location.Local(AbsolutePath("/source")),ObjectEvidence(null,null)),"one\n🐊",TextFormat("UTF-8",ByteOrderMark.NONE),0,digest,digest,emptyList(),emptyList())
   assertNull(store.load(id));assertTrue(store.ids().isEmpty())
   store.commit(record);assertEquals(listOf(id),store.ids());assertEquals(record,store.load(id))
   assertArrayEquals(DraftPersistenceCodec.encode(record),Files.readAllBytes(root.resolve("draft-${id.value}.bin")))
   gate.validateStoreBinding(store.binding,store)
   store.close();assertEquals("CLOSED",opening!!.snapshot().phase)
   val reopened=GateDraftStore.open(member){}
   try{assertEquals(record,reopened.load(id));assertEquals(listOf(id),reopened.ids())}finally{reopened.close()}
  }finally{opening?.close();gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 @Test fun actualManagedPreparationIsCapturedBeforeEffectsAndCopiedInputCannotResolve()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-draft-managed-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root});val borrow=owner.borrow{}
  val custody=ApplicationJobCustody();val resident=owner.residentJobs
  val lease=resident.borrow(borrow,JobPolicy(),custody,{emptyList()}){}
  val files=BackendFileWorkspace(resident.registry(),lease)
  val store=GateDraftStore.open(borrow.privateDirectories.getValue("drafts")){}
  var closed=false
  var retainedCap:PreparedManagedInput?=null
  try{
   val source="original 🐊 bytes".toByteArray();val expected=source.copyOf();var captured:OwnedEditorInput?=null
   val input=store.stageThrough(files,source){actual->
    captured=actual;assertEquals(EditorInputPhase.PREPARING,actual.snapshot().phase)
    assertTrue(runBlocking{files.managedInputs().ok()}.isEmpty());source.fill(0)
   }
   val cap=checkNotNull(store.actualManagedInput(input))
   retainedCap=cap
   assertEquals(input,captured!!.snapshot().input);assertEquals(EditorInputPhase.SEALED,captured!!.snapshot().phase)
   assertEquals(cap.seal.ref,input.managedRef)
   assertEquals(expected.size.toLong(),cap.seal.sizeBytes);assertEquals(input.digest.hex,cap.seal.sha256)
   store.validateThrough(files,input)
   assertSame(cap,store.managedInput(input))
   assertNull(store.actualManagedInput(input.copy()))
   try{store.validateThrough(files,input.copy());fail("Copied facts cannot validate") }catch(_:java.io.IOException){}
   assertEquals(listOf(cap.seal.ref),files.managedInputs().ok().map{it.ref})
   val review=files.reviewManagedInputDiscard(cap).ok()
   files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   resident.release(lease);owner.release(borrow.generation)
   resident.quiesceWorkAndJoin().ok();resident.reconcileEffects().ok();resident.closeAndJoin().ok() // Actual managed AUX must settle BEFORE store primary
   store.close();owner.closeAndJoin().ok();closed=true
  }finally{
   if(closed)root.toFile().deleteRecursively()
   else held.add(listOf(owner,store,lease,retainedCap)) // original issuer/cap graph retained on any failure
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
/** Deliberately uncertain metadata has its own forkEvery1 class. Worker exit is
 * not logical retirement and no held bytes or root are deleted by this fixture. */
class GateDraftStoreCloseHeldTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 @Test fun postEffectAuxiliaryCloseFailureRetainsActualPrimaryAndNeverRetries()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-draft-close-fault-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  var captured:GateDraftOpening?=null;val original=CancellationException("Before actual draft IO")
  try{
   try{GateDraftStore.open(member){captured=it;throw original};fail("Callback cancellation") }catch(actual:CancellationException){assertSame(original,actual)}
   assertFalse(Files.exists(root.resolve("owner.lock")));captured!!.close().ok()
   var inject=false;val attempts=java.util.IdentityHashMap<PrivateIoFileOpening,Int>()
   val opening=GateDraftOpening{actual->
    attempts[actual]=(attempts[actual]?:0)+1
    val result=actual.close()
    if(inject){inject=false;Outcome.Failed(Failure(FailureCode.IO,"Test fault after SAME actual close"))}else result
   }
   val store=GateDraftStore.openOwned(member,opening){}
   val id=DraftId(UUID.randomUUID().toString());val digest=Digest(ChecksumAlgorithm.SHA256,"a".repeat(64))
   val record=DraftRecord(id,ObservedObject(Location.Local(AbsolutePath("/source")),ObjectEvidence(null,null)),"kept",TextFormat("UTF-8",ByteOrderMark.NONE),0,digest,digest,emptyList(),emptyList())
   inject=true
   try{store.commit(record);fail("Uncertain acknowledgement after actual replacement") }catch(_:java.io.IOException){}
   assertArrayEquals(DraftPersistenceCodec.encode(record),Files.readAllBytes(root.resolve("draft-${id.value}.bin")))
   assertEquals("HELD",opening.snapshot().phase);assertEquals(1,opening.snapshot().uncertain)
   repeat(2){assertTrue(opening.close() is Outcome.Failed);gate.validateStoreBinding(store.binding,store)}
   assertEquals(1,attempts.values.max());held.add(listOf(opening,store,gate))
  }finally{
   held+=gate // no raw/global teardown or exit-as-retirement claim
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
