package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.connections.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.SecretKey

class ApplicationDraftStoreTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 @Test fun originalDraftPrimaryUsesOnlyActualCurrentLeaseAndHoldsPreparationAcrossViews()=runBlocking<Unit>{
  val root=Files.createTempDirectory("app-draft-views-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  var borrow=owner.borrow{};val resident=owner.residentJobs;val custody=ApplicationJobCustody()
  var lease:ApplicationResidentJobs.Lease?=null;var view:DraftStore?=null
  try{
   lease=resident.borrow(borrow,JobPolicy(),custody,{emptyList()}){}
   val copy=ApplicationInfrastructure.Borrow(borrow.generation,borrow.root,borrow.connections,borrow.remotes,borrow.privateDirectories)
   try{owner.residentDrafts.borrow(copy,lease){};fail("Caller-constructed Borrow") }catch(_:IllegalStateException){}
   view=owner.residentDrafts.borrow(borrow,lease){}
   val first=view;val firstLease=lease;val id=owner.residentDrafts.snapshot()!!.id
   val input=view.stageOwned("original Native".toByteArray()){}
   val cap=checkNotNull(view.managedInput(input));view.validate(input)
   assertNull(view.managedInput(input.copy()))
   try{owner.release(borrow.generation);fail("Actual draft view/job lease retained") }catch(_:IllegalStateException){}
   view.close();view=null
   assertNull(first.managedInput(input))
   try{first.stage("closed".toByteArray());fail("Retired view") }catch(_:IllegalStateException){}
   resident.release(lease);lease=null;owner.release(borrow.generation)
   borrow=owner.borrow{}
   lease=resident.borrow(borrow,JobPolicy(),custody,{error("No replacement backend")}){}
   try{owner.residentDrafts.borrow(borrow,firstLease){};fail("Old job lease on new generation") }catch(_:IllegalStateException){}
   view=owner.residentDrafts.borrow(borrow,lease){}
   assertEquals(id,owner.residentDrafts.snapshot()!!.id);assertSame(cap,view.managedInput(input));view.validate(input)
   assertTrue(view.inputPreparations().any{it.input===input})
   val review=lease.files.reviewManagedInputDiscard(cap).ok()
   lease.files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
   view.close();view=null;resident.release(lease);lease=null;owner.release(borrow.generation)
   owner.closeAndJoin().ok();assertEquals("CLOSED",owner.residentDrafts.snapshot()!!.phase)
  }finally{
   view?.close();lease?.let{resident.release(it)}
   if(owner.snapshot().generations!=0)owner.release(borrow.generation)
   if(owner.closeAndJoin() is Outcome.Success)root.toFile().deleteRecursively()else held+=owner
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
