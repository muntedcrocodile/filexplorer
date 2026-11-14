package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.SecretKey

/** Actual private journal, native controller/session and engine. No network or Android. */
class ApplicationResidentJobsTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private class Fixture {
  val path=Files.createTempDirectory("app-resident-jobs-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  val custody=ApplicationJobCustody()
 }
 @Test fun originalEngineAndActualManagedInputSurvivePolicyGenerationRelease()=runBlocking<Unit>{
  val f=Fixture();val first=f.owner.borrow{};val resident=f.owner.residentJobs
  var lease:ApplicationResidentJobs.Lease?=null;var current=first
  try{
   val fake=ApplicationInfrastructure.Borrow(first.generation,first.root,first.connections,first.remotes,first.privateDirectories)
   try{resident.borrow(fake,JobPolicy(),f.custody,{error("No caller-field factory")}){error("No copied-borrow lease")};fail("Same generation and fields are not an issued Borrow") }catch(_:IllegalStateException){}
   assertNull(resident.openingSnapshot());assertFalse(Files.exists(f.path.resolve("runtime/jobs/jobs.bin")))
   val policy=JobPolicy();lease=resident.borrow(first,policy,f.custody,{emptyList()}){}
   val original=resident.primaryLease();val registry=resident.registry();val local=f.owner.localPort(first.generation)
   assertTrue(local.supportsPrivateOwnedStrictRead());assertSame(policy,lease.policy)
   val input=lease.prepareManagedInput("original bytes 🐊".toByteArray()){}.ok()
   assertEquals("original bytes 🐊".toByteArray().size.toLong(),input.seal.sizeBytes)
   try{f.owner.release(first.generation);fail("Live actual generation lease") }catch(_:IllegalStateException){}
   resident.release(lease);lease=null;f.owner.release(first.generation)
   assertTrue(resident.permitsGenerationBorrow());assertNotNull(f.custody.inspect().ok().owner)
   current=f.owner.borrow{}
   val checked=JobPolicy(mutationGuarantee=MutationGuarantee.CHECKED)
   lease=resident.borrow(current,checked,f.custody,{error("No backend reconstruction")}){}
   assertSame(checked,lease.policy);assertSame(original,resident.primaryLease());assertSame(registry,resident.registry())
   assertSame(local,f.owner.localPort(current.generation))
   assertEquals(listOf(input.seal.ref),lease.managedInputs().ok().map{it.ref})
   val second=lease.prepareManagedInput("next generation".toByteArray()){}.ok();assertNotEquals(input.seal.ref,second.seal.ref)
   for(originalCap in listOf(input,second)){
    val review=lease.reviewManagedInputDiscard(originalCap).ok()
    lease.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   } // Explicit actual Native/durable fixture retirement AFTER lifetime assertions.
   resident.release(lease);lease=null;f.owner.release(current.generation)
   f.owner.closeAndJoin().ok();assertEquals(ApplicationCustodyPhase.EMPTY,f.custody.inspect().ok().phase)
  }finally{
   lease?.let{resident.release(it)}
   if(f.owner.snapshot().generations!=0)f.owner.release(current.generation)
   if(f.owner.closeAndJoin() is Outcome.Success)f.path.toFile().deleteRecursively()else held+=f
  }
 }
 @Test fun actualCallMustSettleBeforeLeaseReleaseAndSelfJoinRefuses()=runBlocking<Unit>{
  val f=Fixture();val borrow=f.owner.borrow{};val resident=f.owner.residentJobs
  val lease=resident.borrow(borrow,JobPolicy(),f.custody,{emptyList()}){}
  val entered=CompletableDeferred<Unit>();val resume=java.util.concurrent.CountDownLatch(1)
  var released=false
  try{
   val preparation=async(Dispatchers.IO){lease.prepareManagedInput(byteArrayOf(1,2,3)){
    runBlocking{try{resident.release(lease);fail("Self join") }catch(_:IllegalStateException){}}
    entered.complete(Unit);check(resume.await(5,java.util.concurrent.TimeUnit.SECONDS))
   }}
   withTimeout(5000){entered.await()}
   val releasing=async(Dispatchers.IO){resident.release(lease);released=true}
   yield();assertFalse(releasing.isCompleted)
   assertTrue(f.owner.closeAndJoin() is Outcome.Failed)
   resume.countDown();val cap=preparation.await().ok();releasing.await()
   assertTrue(lease.jobs() is Outcome.Failed)
   val cleanup=resident.borrow(borrow,JobPolicy(),f.custody,{error("No replacement backend")}){}
   val review=cleanup.reviewManagedInputDiscard(cap).ok()
   cleanup.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   resident.release(cleanup)
   f.owner.release(borrow.generation);f.owner.closeAndJoin().ok()
  }finally{
   resume.countDown();if(!released)resident.release(lease)
   if(f.owner.snapshot().generations!=0)f.owner.release(borrow.generation)
   if(f.owner.closeAndJoin() is Outcome.Success)f.path.toFile().deleteRecursively()else held+=f
  }
 }

 @Test fun currentLeaseRoutesActualDiscardAndRetiredLeaseCannotReuseReview()=runBlocking<Unit>{
  val f=Fixture();var borrow=f.owner.borrow{};val resident=f.owner.residentJobs
  var lease:ApplicationResidentJobs.Lease?=resident.borrow(borrow,JobPolicy(),f.custody,{emptyList()}){}
  try{
   val cap=lease!!.files.prepareManagedInput("explicit discard".toByteArray()){}.ok()
   val review=lease.files.reviewManagedInputDiscard(cap).ok()
   assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.facts.eligibility)
   val old=lease
   resident.release(lease);lease=null;f.owner.release(borrow.generation)
   assertTrue(old.files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)) is Outcome.Failed)
   borrow=f.owner.borrow{};lease=resident.borrow(borrow,JobPolicy(),f.custody,{error("No replacement")}){}
   val receipt=lease.files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   assertEquals(cap.seal.ref,receipt.ref);assertEquals(cap.seal.sha256,receipt.sha256)
   assertEquals(ManagedDiscardPhase.DISPOSED,review.snapshot().phase)
   assertEquals(receipt,lease.files.inspectManagedInputDiscard(cap.seal.ref).ok())
   assertTrue(lease.files.inspectManagedInput(cap) is Outcome.Failed)
   resident.release(lease);lease=null;f.owner.release(borrow.generation);f.owner.closeAndJoin().ok()
  }finally{
   lease?.let{resident.release(it)}
   if(f.owner.snapshot().generations!=0)f.owner.release(borrow.generation)
   if(f.owner.closeAndJoin() is Outcome.Success)f.path.toFile().deleteRecursively()else held+=f
  }
 }
 @Test fun originalUnusedReviewCloseRoutesOnlyThroughCurrentActualLeaseWithoutInputDisposition()=runBlocking<Unit>{
  val f=Fixture();var borrow=f.owner.borrow{};val resident=f.owner.residentJobs
  var lease:ApplicationResidentJobs.Lease?=resident.borrow(borrow,JobPolicy(),f.custody,{emptyList()}){}
  try{
   val cap=lease!!.files.prepareManagedInput("keep actual private input".toByteArray()){}.ok()
   val review=lease.files.reviewManagedInputDiscard(cap).ok();val old=lease
   resident.release(lease);lease=null;f.owner.release(borrow.generation)
   assertTrue(old.files.closeManagedInputDiscardReview(review) is Outcome.Failed)
   borrow=f.owner.borrow{};lease=resident.borrow(borrow,JobPolicy(),f.custody,{error("No replacement controller")}){}
   assertTrue(lease.files.closeManagedInputDiscardReview(review).ok())
   assertFalse(lease.files.closeManagedInputDiscardReview(review).ok())
   assertTrue(lease.files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)) is Outcome.Failed)
   assertEquals(cap.seal,lease.files.inspectManagedInput(cap).ok())
   assertEquals(ManagedPreparationPhase.SEALED,lease.files.managedInputs().ok().single().phase)
   assertTrue(lease.files.jobs().ok().isEmpty())
   val disposal=lease.files.reviewManagedInputDiscard(cap).ok()
   lease.files.discardManagedInput(disposal,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   resident.release(lease);lease=null;f.owner.release(borrow.generation);f.owner.closeAndJoin().ok()
  }finally{
   lease?.let{resident.release(it)}
   if(f.owner.snapshot().generations!=0)f.owner.release(borrow.generation)
   if(f.owner.closeAndJoin() is Outcome.Success)f.path.toFile().deleteRecursively()else held+=f
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
