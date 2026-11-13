package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import javax.crypto.SecretKey

class ArchiveManagedAuthorityTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 private val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
 @Test fun originalPreparedCapabilityCapturedInsideLeaseSurvivesCallbackCancellationAndCopiedFactsNeverAdmit()=runBlocking<Unit>{
  val path=Files.createTempDirectory("archive-actual-cap-");val external=NativeArchiveSourceBackend()
  val owner=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  val borrow=owner.borrow{};val lease=owner.residentJobs.borrow(borrow,JobPolicy(),ApplicationJobCustody(),{listOf(external)}){}
  val creator=ArchiveCreator(lease.files,owner.residentJobs.archiveContents(borrow),ArchiveLimits(memberBytes=1024,expandedBytes=65536,cacheBytes=1024*1024))
  var output:PrivateArchiveOutput?=null;var cap:PreparedManagedInput?=null;var preparation:ManagedInputPreparation?=null
  try{
   val source=external.source("actual input bytes".toByteArray())
   creator.createOwned(listOf(CreationReadSource.Strict("member",StrictReadRequest(source,100))),ArchiveFormat.ZIP,"result.zip",ArchiveConsent.EXPLICIT_STAGING){output=it}
   val original=CancellationException("Actual result already captured before cancelled delivery")
   try{
    output!!.withManagedCopySource({}){borrowed->
     lease.prepareArchiveInput(borrowed.request,borrowed.admission,{preparation=it}){actual->cap=actual;throw original}
    };fail()
   }catch(actual:CancellationException){assertTrue(generateSequence<Throwable>(actual){it.cause}.any{it===original})}
   assertSame(preparation,cap)
   val actual=checkNotNull(cap);assertEquals(actual.seal.sha256,lease.inspectManagedInput(actual).ok().sha256)
   val copied=object:PreparedManagedInput{override val seal=actual.seal}
   assertTrue(lease.inspectManagedInput(copied) is Outcome.Failed)
   output!!.closeContent();output=null
   creator.quiesceNativeOutputs().ok()
   val review=lease.reviewManagedInputDiscard(actual).ok()
   lease.discardManagedInput(review,ManagedInputDiscardChoice(Instant.now(),true)).ok()
   owner.residentJobs.release(lease);owner.release(borrow.generation);owner.closeAndJoin().ok()
  }finally{
   if(owner.closeAndJoin() is Outcome.Success){external.cleanup();path.toFile().deleteRecursively()}else held.addAll(listOf(owner,external,creator,output,cap))
  }
 }
 @Test fun actualActorAndStoreMembershipRefuseSamePoolLookalikesBeforeAnySourceOrPreparationCall()=runBlocking<Unit>{
  val path=Files.createTempDirectory("archive-issuer-negative-");val owner=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  val borrow=owner.borrow{};val lease=owner.residentJobs.borrow(borrow,JobPolicy(),ApplicationJobCustody(),{emptyList()}){}
  val pool=owner.residentJobs.archiveContents(borrow);val actor=owner.residentArchives.open(borrow,lease,ArchiveLimits(),JobPolicy()){}
  val member=borrow.privateDirectories.getValue("archives").child("negative-metadata",true){}
  val foreign=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(ArchiveAdmissionModes())){}
  val lookalike=RuntimeArchives(lease.files,pool,ArchiveLimits(),foreign,JobPolicy(),lease,owner.residentJobs.archiveInputs)
  var calls=0
  val output=object:PrivateArchiveOutput(){
   override suspend fun source():SourceObject{calls++;error("Must refuse before source metadata")}
   override suspend fun prepareCopy(destination:Location,binding:DirectoryBinding):OperationRequest.Copy=error("No copy authority")
   override fun close(){}
  }
  try{
   for(candidate in listOf(actor,lookalike)){
    try{owner.residentJobs.archiveInputs.submit(candidate,"facts-only",output,lease,foreign,Location.Local(AbsolutePath("/target")),null,null);fail()}
    catch(_:IllegalStateException){}
   }
   assertEquals(0,calls);assertTrue(owner.residentJobs.archiveInputs.facts(actor).isEmpty())
   lookalike.shutdown();foreign.close();actor.shutdown();owner.residentArchives.retire(actor)
   owner.residentJobs.release(lease);owner.release(borrow.generation);owner.closeAndJoin().ok()
  }finally{if(owner.closeAndJoin() is Outcome.Success)path.toFile().deleteRecursively()else held.addAll(listOf(owner,actor,foreign,lookalike))}
 }
 companion object{private val held=mutableListOf<Any?>()}
}
