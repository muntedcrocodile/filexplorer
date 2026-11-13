package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKey

/** Actual Application native journal/controller/session/router/pool/store/codec chain.
 * Only source construction uses ordinary test-owned host files/ZIP bytes. No network. */
class ApplicationNativeArchivesTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 private class Fixture {
  val path=Files.createTempDirectory("application-native-archives-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  val custody=ApplicationJobCustody()
  val source=NativeArchiveSourceBackend()
  val limits=ArchiveLimits(compressedBytes=65536,memberBytes=8192,expandedBytes=65536,cacheBytes=512*1024)
 }
 private fun zip():ByteArray=ByteArrayOutputStream().also{bytes->ZipOutputStream(bytes).use{zip->
  zip.putNextEntry(ZipEntry("proof-🐊.txt"));zip.write("real owned bytes".toByteArray());zip.closeEntry()
 }}.toByteArray()
 @Test fun samePoolAndNativeAdmissionPrimarySurviveGenerationReopenWithRealArchiveAndCreator()=runBlocking<Unit>{
  val f=Fixture();var borrow=f.owner.borrow{};var jobs:ApplicationResidentJobs.Lease?=null;var actor:RuntimeArchives?=null
  try{
   jobs=f.owner.residentJobs.borrow(borrow,JobPolicy(),f.custody,{listOf(f.source)}){}
   val originalPool=f.owner.residentJobs.archiveContents(borrow)
   val originalTree=f.owner.residentJobs.archiveTreeNamespace(borrow)
   val originalTrees=f.owner.residentJobs.archiveTrees(borrow)
   assertNull(originalTrees.inspect().entry)
   actor=f.owner.residentArchives.open(borrow,jobs,f.limits,JobPolicy()){}
   val admission=f.owner.residentArchives.snapshot()!!
   val input=f.source.source(zip())
   val session=actor.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
   val member=actor.members(session).single();assertEquals("proof-🐊.txt",member.location.memberPath)
   val output=actor.materialize(session,member)
   assertEquals(2,originalPool.inspect().ok().entries.size)
   val destination=Location.Local(AbsolutePath("/not-authorized"))
   assertTrue(actor.submitCopy(output,destination,DirectoryBinding(DirectoryIdentity(destination,"facts-only"))) is Outcome.Failed)
   assertTrue(actor.retained().isEmpty()) // unsupported bridge must not mint UNKNOWN submission
   actor.releaseUnsubmitted(output).ok();actor.closeSession(session)
   val content=f.source.source("create bytes".toByteArray())
   val created=actor.createOwned(listOf(CreationReadSource.Strict("exact-🐊.txt",StrictReadRequest(content,100))),ArchiveFormat.ZIP,"owner",ArchiveConsent.EXPLICIT_STAGING)
   assertEquals(1,actor.inspectNativeOutputs().ok().entries.size)
   assertTrue(Files.exists(f.path.resolve("runtime/archives/owned-slot-0/owner")))
   assertTrue(Files.exists(f.path.resolve("runtime/archives/owned-slot-0/.filexplorer:owner")))
   actor.releaseUnsubmitted(created).ok()
   actor.shutdown();f.owner.residentArchives.retire(actor);actor=null
   f.owner.residentJobs.release(jobs);jobs=null;f.owner.release(borrow.generation)
   assertEquals("OPEN",f.owner.residentArchives.snapshot()!!.phase)
   borrow=f.owner.borrow{}
   jobs=f.owner.residentJobs.borrow(borrow,JobPolicy(),f.custody,{error("No replacement backend")}){}
   actor=f.owner.residentArchives.open(borrow,jobs,f.limits.copy(cacheBytes=1024*1024),JobPolicy()){}
   assertSame(originalPool,f.owner.residentJobs.archiveContents(borrow))
   assertSame(originalTree,f.owner.residentJobs.archiveTreeNamespace(borrow))
   assertSame(originalTrees,f.owner.residentJobs.archiveTrees(borrow))
   assertEquals(admission.id,f.owner.residentArchives.snapshot()!!.id)
   assertTrue(actor.ownedResources().isEmpty());assertFalse(actor.reconciliationRequired)
   actor.shutdown();f.owner.residentArchives.retire(actor);actor=null
   f.owner.residentJobs.release(jobs);jobs=null;f.owner.release(borrow.generation)
   f.owner.closeAndJoin().ok()
  }finally{
   actor?.let{try{it.shutdown();f.owner.residentArchives.retire(it)}catch(_:Throwable){}}
   jobs?.let{f.owner.residentJobs.release(it)}
   if(f.owner.snapshot().generations!=0)try{f.owner.release(borrow.generation)}catch(_:Throwable){}
   if(f.owner.closeAndJoin() is Outcome.Success){f.source.cleanup();f.path.toFile().deleteRecursively()}else held+=f
  }
 }
 @Test fun actualBorrowedViewDoesNotHoldActorMutexAndTypedSessionCloseWaitsForUserRelease()=runBlocking<Unit>{
  val f=Fixture();val borrow=f.owner.borrow{};val jobs=f.owner.residentJobs.borrow(borrow,JobPolicy(),f.custody,{listOf(f.source)}){}
  val actor=f.owner.residentArchives.open(borrow,jobs,f.limits,JobPolicy()){}
  try{
   val input=f.source.source(zip())
   val session=actor.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
   withTimeout(5000){actor.withView(session){
    assertEquals(1,actor.ownedResources().size)
    try{actor.closeSession(session);fail("Original view is still registered") }catch(_:IllegalStateException){}
    try{actor.shutdown();fail("Self closure must refuse BEFORE aborting actual session") }catch(_:IllegalStateException){}
    assertEquals(1,actor.inspectNativeSessions().ok().entries.size)
   }}
   assertEquals(1,actor.members(session).size) // refusal did not abort/relabel existing session
   actor.closeSession(session);actor.shutdown();f.owner.residentArchives.retire(actor)
   f.owner.residentJobs.release(jobs);f.owner.release(borrow.generation);f.owner.closeAndJoin().ok()
  }finally{
   if(!actor.locallyReleased())try{actor.shutdown();f.owner.residentArchives.retire(actor)}catch(_:Throwable){}
   if(f.owner.snapshot().generations!=0){try{f.owner.residentJobs.release(jobs)}catch(_:Throwable){};try{f.owner.release(borrow.generation)}catch(_:Throwable){}}
   if(f.owner.closeAndJoin() is Outcome.Success){f.source.cleanup();f.path.toFile().deleteRecursively()}else held+=f
  }
 }
 @Test fun discardedOuterDeliveryKeepsOriginalSessionDiscoverableAndTypedRetirable()=runBlocking<Unit>{
  val f=Fixture();val borrow=f.owner.borrow{};val jobs=f.owner.residentJobs.borrow(borrow,JobPolicy(),f.custody,{listOf(f.source)}){}
  val actor=f.owner.residentArchives.open(borrow,jobs,f.limits,JobPolicy()){}
  val completed=CompletableDeferred<Unit>();val delivery=CompletableDeferred<Unit>();var delivered=false
  try{
   val input=f.source.source(zip());val original=CancellationException("Discard Application archive ID")
   val caller=launch{
    withContext(Dispatchers.IO){
     actor.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
     completed.complete(Unit);withContext(NonCancellable){delivery.await()}
    };delivered=true
   }
   withTimeout(5000){completed.await()};caller.cancel(original);delivery.complete(Unit);withTimeout(5000){caller.join()}
   assertFalse(delivered)
   val actual=actor.ownedResources().single();assertEquals(OwnedArchiveKind.SESSION,actual.kind)
   assertEquals(ArchiveNativePhase.OPEN,actor.inspectNativeSessions().ok().entries.single().phase)
   assertEquals(1,f.owner.residentArchives.inspectActors().size)
   actor.closeSession(actual.id);actor.shutdown();f.owner.residentArchives.retire(actor)
   f.owner.residentJobs.release(jobs);f.owner.release(borrow.generation);f.owner.closeAndJoin().ok()
  }finally{
   delivery.complete(Unit)
   if(!actor.locallyReleased())try{actor.shutdown();f.owner.residentArchives.retire(actor)}catch(_:Throwable){}
   if(f.owner.snapshot().generations!=0){try{f.owner.residentJobs.release(jobs)}catch(_:Throwable){};try{f.owner.release(borrow.generation)}catch(_:Throwable){}}
   if(f.owner.closeAndJoin() is Outcome.Success){f.source.cleanup();f.path.toFile().deleteRecursively()}else held+=f
  }
 }
 companion object{private val held=ArrayList<Any>()}
}
