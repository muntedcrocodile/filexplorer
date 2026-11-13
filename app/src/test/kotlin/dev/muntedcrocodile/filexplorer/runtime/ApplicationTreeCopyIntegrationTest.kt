package dev.muntedcrocodile.filexplorer.runtime
import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKey

/** Native Application/schema13/source consumer + real isolated disk target.
 * Target document namespace is a controlled host adapter, NOT SAF/remote proof. */
class ApplicationTreeCopyIntegrationTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 @Test fun originalTreeClaimReadsAndFullTargetHashThenOriginalEventRetiresOnlyPrivateTree()=runBlocking<Unit>{exercise(false)}
 @Test fun actualPreparedTreeBorrowsNewPolicyGenerationOnSameNativeIssuerBeforeExplicitFirstCopy()=runBlocking<Unit>{exercise(true)}
 private suspend fun exercise(reopen:Boolean){
  val root=Files.createTempDirectory("app-tree-target-");val targetRoot=Files.createDirectory(root.resolve("target"))
  val target=NativeTreeTargetBackend(targetRoot);val source=NativeArchiveSourceBackend()
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  val custody=ApplicationJobCustody();var borrow=owner.borrow{};val policy=JobPolicy(if(reopen)MutationGuarantee.CONDITIONAL else MutationGuarantee.CHECKED)
  var lease=owner.residentJobs.borrow(borrow,policy,custody,{listOf(source,target)}){}
  var actor=owner.residentArchives.open(borrow,lease,ArchiveLimits(compressedBytes=200000,memberBytes=100000,expandedBytes=400000,cacheBytes=1024*1024),policy){}
  try{
   val payload=kotlin.random.Random(37).nextBytes(70001)
   val zipped=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{zip->for((name,data) in listOf("目录/🐊" to payload,"empty" to byteArrayOf())){zip.putNextEntry(ZipEntry(name));zip.write(data);zip.closeEntry()}}}.toByteArray()
   val input=source.source(zipped);val session=actor.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
   val tree=actor.extractAll(session,"chosen-家",ExtractionOptions(preservePosixMode=false,preserveModificationTime=false),ArchiveConsent.EXPLICIT_STAGING)
   val report=actor.nativeTreeReport(tree).ok();assertEquals("chosen-家",report.rootName);assertEquals(70001L,report.regularBytes)
   assertEquals(4,report.targetMetadata.size);assertEquals(1,report.sourceOrigins.size)
   if(reopen){
    val originalActor=actor;val originalLease=lease
    val originalStatus=actor.inspectTreePreparations().single().status!!
    val originalPool=owner.residentJobs.archiveContents(borrow);val originalNamespace=owner.residentJobs.archiveTreeNamespace(borrow)
    val journalIdentity=owner.residentJobs.openingSnapshot()!!.id
    actor.shutdown();owner.residentArchives.retire(actor);owner.residentJobs.release(lease);owner.release(borrow.generation)
    assertTrue(originalActor.inspectTreePreparations().isEmpty());assertFalse(owner.residentJobs.archiveTreeInputs.facts().single().attachedToFileGeneration)
    assertTrue(originalLease.jobs() is Outcome.Failed)
    borrow=owner.borrow{}
    val selected=JobPolicy(MutationGuarantee.CHECKED)
    lease=owner.residentJobs.borrow(borrow,selected,custody,{error("No replacement registry/controller/native session")}){}
    actor=owner.residentArchives.open(borrow,lease,ArchiveLimits(cacheBytes=1024*1024),selected){}
    assertSame(originalPool,owner.residentJobs.archiveContents(borrow));assertSame(originalNamespace,owner.residentJobs.archiveTreeNamespace(borrow))
    assertEquals(journalIdentity,owner.residentJobs.openingSnapshot()!!.id)
    val resumed=actor.inspectTreePreparations().single();assertTrue(resumed.attachedToFileGeneration)
    assertEquals(originalStatus.ref,resumed.status!!.ref);assertEquals(originalStatus.manifestSha256,resumed.status!!.manifestSha256)
    assertTrue(actor.ownedResources().any{it.kind==OwnedArchiveKind.TREE&&it.id==tree});assertEquals(1,source.readAcquisitions)
    assertEquals(report.rootName,actor.nativeTreeReport(tree).ok().rootName)
   }
   val destination=target.location(targetRoot);val parent=lease.files.inspect(destination).ok()
   val id=actor.submitCopy(tree,destination,DirectoryBinding(DirectoryIdentity(destination,checkNotNull(parent.evidence.objectToken)))).ok()
   val job=withTimeout(15000){while(true){val actual=lease.jobs().ok().single{it.id==id};if(actual.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout actual;delay(2)};error("unreachable")}
   assertEquals(job.toString(),JobState.COMPLETED,job.state)
   assertArrayEquals(payload,Files.readAllBytes(targetRoot.resolve("chosen-家/目录/🐊")));assertEquals(0,Files.size(targetRoot.resolve("chosen-家/empty")))
   assertTrue(actor.submitCopy(tree,destination,DirectoryBinding(DirectoryIdentity(destination,parent.evidence.objectToken!!))) is Outcome.Failed)
   // Saved target completion precedes the actual consumer/scope settlement.
   // Wait for that observable boundary; the subsequent original review still
   // verifies the private Native/journal proof before any disposition.
   withTimeout(5000){while(actor.inspectTreePreparations().single().status!!.phase!=ManagedTreePhase.SETTLED)delay(2)}
   assertEquals(ManagedTreePhase.SETTLED,actor.inspectTreePreparations().single().status!!.phase)
   assertEquals(AdmissionPhase.TRACKING,actor.reconcile(tree).ok().phase)
   val record=actor.retained().single();assertNotNull(record.tree);assertEquals(id,record.job)
   val review=actor.reviewTreeDisposition(tree).ok()
   actor.discardTree(tree,review,ManagedTreeDiscardChoice(true,Instant.now())).ok()
   assertTrue(actor.inspectTreePreparations().isEmpty());assertTrue(actor.retained().isEmpty())
   assertArrayEquals(payload,Files.readAllBytes(targetRoot.resolve("chosen-家/目录/🐊"))) // Native source disposal never destination deletion.
   if(!reopen)actor.closeSession(session);actor.shutdown();owner.residentArchives.retire(actor)
   owner.residentJobs.release(lease);owner.release(borrow.generation);owner.closeAndJoin().ok()
  }finally{
   if(!actor.locallyReleased())try{actor.shutdown();owner.residentArchives.retire(actor)}catch(_:Throwable){}
   try{owner.residentJobs.release(lease)}catch(_:Throwable){};if(owner.snapshot().generations!=0)try{owner.release(borrow.generation)}catch(_:Throwable){}
   if(owner.closeAndJoin() is Outcome.Success){source.cleanup();root.toFile().deleteRecursively()}else held.addAll(listOf(owner,source,target))
  }
 }
 companion object{private val held=mutableListOf<Any>()}
}
