package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.SecretKey

/** Actual privateFS/OFD/Native stores. No source byte IO or generic graph admission. */
class NativeControlOrderingTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 private val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
 @Test fun sameConcreteControlPrimariesAreLiveBeforeFirstResidentFactoryAndSurvivePolicyReopen()=runBlocking<Unit>{
  val path=Files.createTempDirectory("native-control-order-");val source=NativeArchiveSourceBackend()
  val infra=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  var supplied=0;var checkpoints=0;val workspaceIds=ArrayList<String>();val draftIds=ArrayList<String>();val archiveIds=ArrayList<String>()
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({path.resolve("runtime")},{supplied++;listOf(source)},{error("No legacy journal")},keys,
   infrastructure=infra,privateJournal=OwnedFileJobJournal::open,privateWorkspace=GateWorkspaceStore::open,residentManagedJobs=true,
   checkpoint={stage->if(stage=="native-control-primaries"){
    assertEquals("OPEN",infra.residentDrafts.snapshot()!!.phase);assertEquals("OPEN",infra.residentWorkspace.snapshot()!!.phase);assertEquals("OPEN",infra.residentArchives.snapshot()!!.phase)
    workspaceIds+=infra.residentWorkspace.snapshot()!!.id;draftIds+=infra.residentDrafts.snapshot()!!.id;archiveIds+=infra.residentArchives.snapshot()!!.id
    if(checkpoints++==0){assertEquals(0,supplied);assertNull(infra.residentJobs.openingSnapshot())}
    assertEquals(0,source.readAcquisitions)
   }}))
  try{
   owner.open().ok();val originalJournal=owner.inspectJobJournalOpening()!!.id
   owner.shutdown().ok();owner.open(RuntimeConfiguration(jobs=JobPolicy(dev.muntedcrocodile.filexplorer.storage.MutationGuarantee.CHECKED))).ok()
   assertEquals(1,supplied);assertEquals(2,checkpoints)
   assertEquals(1,workspaceIds.distinct().size);assertEquals(1,draftIds.distinct().size);assertEquals(1,archiveIds.distinct().size)
   assertEquals(originalJournal,owner.inspectJobJournalOpening()!!.id)
   owner.shutdown().ok();infra.closeAndJoin().ok()
  }finally{owner.shutdown();if(infra.closeAndJoin() is Outcome.Success){source.cleanup();path.toFile().deleteRecursively()}else held.addAll(listOf(infra,source,owner))}
 }
 @Test fun actualWorkspaceOwnerClosedAtCheckpointIsRefusedBeforeResidentFactoryDespiteEarlierOpenFacts()=runBlocking<Unit>{
  val path=Files.createTempDirectory("native-control-live-fstat-");val source=NativeArchiveSourceBackend()
  val infra=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  var returned:GateWorkspaceStore?=null;var supplied=0;var checkpoint=false
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({path.resolve("runtime")},{supplied++;listOf(source)},{error("No legacy journal")},keys,
   infrastructure=infra,privateJournal=OwnedFileJobJournal::open,privateWorkspace={member,retain->GateWorkspaceStore.open(member,retain).also{returned=it}},residentManagedJobs=true,
   checkpoint={stage->if(stage=="native-control-primaries"){
    checkpoint=true;assertEquals("OPEN",infra.residentWorkspace.snapshot()!!.phase)
    checkNotNull(returned).close() // Actual successful native once-close, not fake phase/boolean.
   }}))
  try{
   assertTrue(owner.open() is Outcome.Failed);assertTrue(checkpoint);assertEquals(0,supplied)
   assertNull(owner.inspectJobJournalOpening());assertEquals(0,source.readAcquisitions)
   owner.shutdown();infra.closeAndJoin().ok()
  }finally{owner.shutdown();if(infra.closeAndJoin() is Outcome.Success){source.cleanup();path.toFile().deleteRecursively()}else held.addAll(listOf(infra,source,owner))}
 }
 companion object{private val held=mutableListOf<Any>()}
}
