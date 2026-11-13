package dev.muntedcrocodile.filexplorer.runtime
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.ManagedTreeRef
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.UUID

/** Tree values are restart metadata only, never a reconstructed Native capability. */
class ArchiveAdmission4CodecTest {
 @Test fun fullTreeFactsAndOriginalRequestRoundTripWhilePriorFormatStaysUnchanged(){
  val root=Location.Local(AbsolutePath("/private/tree/目录"));val target=Location.Local(AbsolutePath("/chosen"))
  val request=OperationRequest.Copy(listOf(SourceObject(root,ObjectEvidence("inode","original-manifest"))),target,
   TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),DirectoryBinding(DirectoryIdentity(target,"actual-target")))
  val legacy=ArchiveAdmission(UUID.randomUUID().toString(),request,AdmissionPhase.SUBMITTING)
  val old=ArchiveAdmissions.encode(listOf(legacy));assertEquals(2,ByteBuffer.wrap(old,32,4).int)
  val actual=legacy.copy(tree=ArchiveManagedTreeFacts(ManagedTreeRef("original-tree-ref"),"目录","b".repeat(64),10001,4L*1024*1024*1024))
  val bytes=ArchiveAdmissions.encode(listOf(actual));assertEquals(4,ByteBuffer.wrap(bytes,32,4).int)
  assertEquals(listOf(actual),ArchiveAdmissions.decode(bytes));assertEquals(listOf(legacy),ArchiveAdmissions.decode(old))
  for(invalid in listOf(actual.tree!!.copy(rawName="../alias"),actual.tree!!.copy(nodeCount=10002),actual.tree!!.copy(regularBytes=-1))){
   try{ArchiveAdmissions.encode(listOf(actual.copy(tree=invalid)));fail("Invalid bounded tree facts") }catch(_:IllegalArgumentException){}
  }
 }
}
