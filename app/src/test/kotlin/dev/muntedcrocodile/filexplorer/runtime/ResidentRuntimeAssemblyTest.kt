package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

class ResidentRuntimeAssemblyTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 @Test fun actualFileRuntimeBorrowsOriginalNativeEngineAndFrozenGenerationPolicy()=runBlocking<Unit>{
  val parent=Files.createTempDirectory("resident-runtime-assembly-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val capsule=ApplicationInfrastructure({parent.resolve("runtime")},keys,privateIoRoot={parent})
  val calls=AtomicInteger();var stage="begin"
  val assembler=RuntimeAssembly({parent.resolve("runtime")},{calls.incrementAndGet();emptyList()},
   {error("No legacy journal")},keys=keys,checkpoint={stage=it},infrastructure=capsule,privateJournal=OwnedFileJobJournal::open,
   privateWorkspace=GateWorkspaceStore::open,residentManagedJobs=true)
  val owner=ApplicationRuntimeOwner(assembler)
  try{
   val opened=owner.open()
   check(opened is Outcome.Success){"stage=$stage root=${owner.inspectRootOpening()} editor=${owner.inspectEditorOpening()} journal=${owner.inspectJobJournalOpening()}"}
   val first=opened.value
   val prepared=first.withServices{files.prepareManagedInput("original engine".toByteArray()){}.ok()}
   val draftId=owner.inspectPrivateDraftOpening()!!.id
   val workspaceId=owner.inspectWorkspaceOpening()!!.id
   val id=owner.inspectJobJournalOpening()!!.id
   val original=owner.inspectJobCustody().ok().generation
   first.shutdown();owner.shutdown().ok()
   assertEquals(OwnedFileJournalPhase.READY,owner.inspectJobJournalOpening()!!.phase)
   val selected=JobPolicy(mutationGuarantee=MutationGuarantee.CHECKED)
   val second=owner.open(RuntimeConfiguration(jobs=selected)).ok()
   assertNotSame(first,second);assertEquals(1,calls.get())
   assertEquals(draftId,owner.inspectPrivateDraftOpening()!!.id)
   assertEquals(workspaceId,owner.inspectWorkspaceOpening()!!.id)
   assertEquals(id,owner.inspectJobJournalOpening()!!.id);assertEquals(original,owner.inspectJobCustody().ok().generation)
   second.withServices{
    assertSame(selected,newJobPolicy)
    assertEquals(listOf(prepared.seal.ref),files.managedInputs().ok().map{it.ref})
    val next=files.prepareManagedInput("second generation".toByteArray()){}.ok()
    assertNotEquals(prepared.seal.ref,next.seal.ref)
    for(originalCap in listOf(prepared,next)){
     val review=files.reviewManagedInputDiscard(originalCap).ok()
     files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)).ok()
    } // Original current-generation port, after the resident-lifetime assertions.
   }
   owner.shutdown().ok();capsule.closeAndJoin().ok()
   assertEquals(OwnedFileJournalPhase.CLOSED,owner.inspectJobJournalOpening()!!.phase)
  }finally{
   owner.shutdown()
   if(capsule.closeAndJoin() is Outcome.Success)parent.toFile().deleteRecursively()else held+=capsule
  }
 }

 @Test fun actualWorkspaceViewReleasePreservesPrimaryAndRejectsUnregisteredGeneration()=runBlocking<Unit>{
  val parent=Files.createTempDirectory("resident-workspace-membership-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val capsule=ApplicationInfrastructure({parent.resolve("runtime")},keys,privateIoRoot={parent})
  val first=capsule.borrow{};var generation=first.generation
  var view:dev.muntedcrocodile.filexplorer.workspace.WorkspaceStore?=null
  try{
   val original=capsule.residentWorkspace
   view=original.borrow(first,GateWorkspaceStore::open){}
   val id=original.snapshot()!!.id
   val row=dev.muntedcrocodile.filexplorer.workspace.WorkspaceRecord()
   view.commit(row)
   val fake=ApplicationInfrastructure.Borrow(first.generation,first.root,first.connections,first.remotes,first.privateDirectories)
   try{original.borrow(fake,{_,_->error("No factory before registry membership")}){};fail("Unregistered generation") }catch(_:IllegalStateException){}
   try{capsule.release(first.generation);fail("Actual workspace view still held") }catch(_:IllegalStateException){}
   view.close();view.close()
   try{view.load();fail("Closed actual view") }catch(_:IllegalStateException){}
   view=null;capsule.release(first.generation)
   assertEquals("OPEN",original.snapshot()!!.phase)
   val next=capsule.borrow{};generation=next.generation
   view=original.borrow(next,{_,_->error("No physical store replacement")}){}
   assertEquals(row,view.load());assertEquals(id,original.snapshot()!!.id)
   view.close();view=null;capsule.release(next.generation)
   capsule.closeAndJoin().ok();assertEquals("CLOSED",original.snapshot()!!.phase)
  }finally{
   view?.close();if(capsule.snapshot().generations!=0)capsule.release(generation)
   if(capsule.closeAndJoin() is Outcome.Success)parent.toFile().deleteRecursively()else held+=capsule
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
