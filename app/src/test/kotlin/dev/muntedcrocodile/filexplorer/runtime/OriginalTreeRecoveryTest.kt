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

/** Actual original RuntimeAssembly/capsule/Engine/native metadata/tree chain.
 * Target, when selected, is a real isolated host DiskBackend namespace, not SAF. */
class OriginalTreeRecoveryTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 @Test fun detachedNeverAdmittedTreeRetiresThroughOriginalIssuerAfterActualRootWorkJoin()=runBlocking<Unit>{exercise(false)}
 @Test fun completedTreeRecoveryRetiresOriginalMetadataAfterNativeAndDurableAckWithNoFileGeneration()=runBlocking<Unit>{exercise(true)}
 @Test fun cancelledOuterDispositionDeliveryRetainsCorrelatedNativeAndMetadataKnowledgeWithoutReplay()=runBlocking<Unit>{exercise(false,true)}
 private suspend fun exercise(copy:Boolean,lostDelivery:Boolean=false){
  val path=Files.createTempDirectory("original-tree-recovery-");val destinationPath=Files.createDirectory(path.resolve("target"))
  val source=NativeArchiveSourceBackend();val target=NativeTreeTargetBackend(destinationPath)
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val infra=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({path.resolve("runtime")},{listOf(source,target)},{error("No legacy journal")},keys,
   infrastructure=infra,privateJournal=OwnedFileJobJournal::open,privateWorkspace=GateWorkspaceStore::open,residentManagedJobs=true))
  try{
   val runtime=owner.open(RuntimeConfiguration(jobs=JobPolicy(MutationGuarantee.CHECKED))).ok()
   val payload=kotlin.random.Random(617).nextBytes(70001)
   val bytes=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{zip->zip.putNextEntry(ZipEntry("original-🐊"));zip.write(payload);zip.closeEntry()}}.toByteArray()
   val original=source.source(bytes)
   val tree=runtime.withServices{
    val session=archives.open(original.location,original.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
    archives.extractAll(session,"recovery-家",ExtractionOptions(preservePosixMode=false,preserveModificationTime=false),ArchiveConsent.EXPLICIT_STAGING)
   }
   assertTrue(owner.reviewRetainedArchiveTree(tree) is Outcome.Failed) // An active original generation cannot be bypassed.
   if(copy)runtime.withServices{
    val destination=target.location(destinationPath);val parent=files.inspect(destination).ok()
    val id=archives.submitCopy(tree,destination,DirectoryBinding(DirectoryIdentity(destination,checkNotNull(parent.evidence.objectToken)))).ok()
    withTimeout(15000){while(true){val job=files.jobs().ok().single{it.id==id};if(job.state !in setOf(JobState.QUEUED,JobState.RUNNING)){assertEquals(job.toString(),JobState.COMPLETED,job.state);break};delay(2)}}
    withTimeout(10000){while(archives.inspectTreePreparations().single().status!!.phase!=ManagedTreePhase.SETTLED)delay(2)}
    assertArrayEquals(payload,Files.readAllBytes(destinationPath.resolve("recovery-家/original-🐊")))
   }
   owner.shutdown().ok();assertEquals(0,infra.snapshot().generations)
   assertFalse(owner.inspectRetainedArchiveTrees().single().attachedToFileGeneration)
   assertTrue(infra.closeAndJoin() is Outcome.Failed);assertEquals("WAITING_CHILDREN",infra.snapshot().phase)
   val first=owner.reviewRetainedArchiveTree(tree).ok()
   assertTrue(infra.residentArchives.close() is Outcome.Failed) // Same actual recovery view/row retain the primary.
   owner.closeRetainedArchiveTreeReview(tree,first).ok()
   assertTrue(owner.discardRetainedArchiveTree(tree,first,ManagedTreeDiscardChoice(true,Instant.now())) is Outcome.Failed)
   val actual=owner.reviewRetainedArchiveTree(tree).ok()
   assertTrue(owner.discardRetainedArchiveTree(tree,actual,ManagedTreeDiscardChoice(false,Instant.now())) is Outcome.Failed)
   assertNull(actual.dispositionKnowledge().nativeAndDurable);assertFalse(actual.dispositionKnowledge().metadataRetired)
   if(!lostDelivery)owner.discardRetainedArchiveTree(tree,actual,ManagedTreeDiscardChoice(true,Instant.now())).ok()
   else coroutineScope{
    val complete=CompletableDeferred<Unit>();val delivery=CompletableDeferred<Unit>();var delivered=false
    val caller=launch{withContext(Dispatchers.IO){
     owner.discardRetainedArchiveTree(tree,actual,ManagedTreeDiscardChoice(true,Instant.now())).ok()
     complete.complete(Unit);withContext(NonCancellable){delivery.await()}
    };delivered=true}
    withTimeout(10000){complete.await()};caller.cancel(CancellationException("Discard original outer ACK only"));delivery.complete(Unit);caller.join()
    assertFalse(delivered)
   }
   val known=actual.dispositionKnowledge();assertEquals(70001L,known.nativeAndDurable!!.regularBytes);assertTrue(known.metadataRetired)
   assertEquals(copy,known.nativeAndDurable!!.actualJob!=null)
   assertTrue(owner.discardRetainedArchiveTree(tree,actual,ManagedTreeDiscardChoice(true,Instant.now())) is Outcome.Failed) // Never re-unlink/re-submit.
   assertTrue(owner.inspectRetainedArchiveTrees().isEmpty());assertNull(owner.inspectNativeArchiveTree()!!.entry)
   assertTrue(owner.reviewRetainedArchiveTree(tree) is Outcome.Failed)
   if(copy)assertArrayEquals(payload,Files.readAllBytes(destinationPath.resolve("recovery-家/original-🐊")))
   infra.closeAndJoin().ok();assertEquals("CLOSED",infra.snapshot().phase)
  }finally{
   owner.shutdown()
   if(infra.closeAndJoin() is Outcome.Success){source.cleanup();path.toFile().deleteRecursively()}else held.addAll(listOf(owner,infra,source,target))
  }
 }
 companion object{private val held=mutableListOf<Any>()}
}
