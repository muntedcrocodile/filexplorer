package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKey

/** Real Application/native source, manifest, schema13 and disposition chain.
 * Source document namespace/evidence is a controlled real-FileChannel host fixture. */
class ApplicationNativeTreeTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 @Test fun originalTreePreparationReviewAndDurableRetirementReuseSameNamespace()=runBlocking<Unit>{
  val root=Files.createTempDirectory("app-native-tree-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  val source=NativeArchiveSourceBackend();val custody=ApplicationJobCustody();val borrow=owner.borrow{}
  val lease=owner.residentJobs.borrow(borrow,JobPolicy(),custody,{listOf(source)}){}
  val actor=owner.residentArchives.open(borrow,lease,ArchiveLimits(compressedBytes=200000,memberBytes=100000,expandedBytes=400000,cacheBytes=1024*1024),JobPolicy()){}
  val payload=kotlin.random.Random(91).nextBytes(70001)
  val bytes=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{zip->
   for((name,data) in listOf("目录/🐊.bin" to payload,"empty" to byteArrayOf())){zip.putNextEntry(ZipEntry(name));zip.write(data);zip.closeEntry()}
  }}.toByteArray()
  try{
   val original=source.source(bytes)
   val session=actor.open(original.location,original.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
   val namespace=owner.residentJobs.archiveTreeNamespace(borrow)
   repeat(3){
    val id=actor.extractAll(session,"exact-目录",ExtractionOptions(preservePosixMode=false,preserveModificationTime=false),ArchiveConsent.EXPLICIT_STAGING)
    val facts=actor.inspectTreePreparations().single()
    assertEquals(id,facts.id);assertTrue(facts.sourceReturned);assertTrue(facts.nativeManifestCaptured);assertFalse(facts.uncertain)
    assertEquals(ManagedTreePhase.SEALED,facts.status!!.phase);assertEquals(70001L,facts.status!!.regularBytes)
    assertTrue(actor.ownedResources().any{it.id==id&&it.kind==OwnedArchiveKind.TREE})
    assertTrue(Files.exists(root.resolve("runtime/archives/owned-tree/exact-目录/目录/🐊.bin")))
    assertArrayEquals(payload,Files.readAllBytes(root.resolve("runtime/archives/owned-tree/exact-目录/目录/🐊.bin")))
    val review=actor.reviewTreeDisposition(id).ok();assertSame(review,actor.reviewTreeDisposition(id).ok())
    actor.closeTreeDispositionReview(id,review).ok()
    assertTrue(actor.discardTree(id,review,ManagedTreeDiscardChoice(true,Instant.now())) is Outcome.Failed)
    val actual=actor.reviewTreeDisposition(id).ok()
    assertTrue(actor.discardTree(id,actual,ManagedTreeDiscardChoice(false,Instant.now())) is Outcome.Failed)
    actor.discardTree(id,actual,ManagedTreeDiscardChoice(true,Instant.now())).ok()
    assertTrue(actor.inspectTreePreparations().isEmpty());assertFalse(Files.exists(root.resolve("runtime/archives/owned-tree/exact-目录")))
    assertSame(namespace,owner.residentJobs.archiveTreeNamespace(borrow));assertTrue(lease.jobs().ok().isEmpty())
    assertNull(owner.residentJobs.archiveTrees(borrow).inspect().entry)
   }
   actor.closeSession(session);actor.shutdown();owner.residentArchives.retire(actor)
   owner.residentJobs.release(lease);owner.release(borrow.generation);owner.closeAndJoin().ok()
  }finally{
   if(!actor.locallyReleased())try{actor.shutdown();owner.residentArchives.retire(actor)}catch(_:Throwable){}
   if(owner.snapshot().generations!=0){try{owner.residentJobs.release(lease)}catch(_:Throwable){};try{owner.release(borrow.generation)}catch(_:Throwable){}}
   if(owner.closeAndJoin() is Outcome.Success){source.cleanup();root.toFile().deleteRecursively()}else held.addAll(listOf(owner,source))
  }
 }
 companion object{private val held=mutableListOf<Any>()}
}
