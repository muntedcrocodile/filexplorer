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

/** Real Application/native wrapper/lazy-task/codec custody. Source document
 * namespace is a controlled real FileChannel fixture, not an Android provider. */
private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 private fun zip(name:String,bytes:ByteArray)=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{zip->zip.putNextEntry(ZipEntry(name));zip.write(bytes);zip.closeEntry()}}.toByteArray()
 private class ArchiveOwnedCaptureFixture {
  val path=Files.createTempDirectory("app-archive-owned-capture-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  val source=NativeArchiveSourceBackend()
  val custody=ApplicationJobCustody()
  suspend fun open():Triple<ApplicationInfrastructure.Borrow,ApplicationResidentJobs.Lease,RuntimeArchives>{
   val borrow=owner.borrow{};val lease=owner.residentJobs.borrow(borrow,JobPolicy(),custody,{listOf(source)}){}
   val actor=owner.residentArchives.open(borrow,lease,ArchiveLimits(compressedBytes=1024*1024,memberBytes=200000,expandedBytes=1024*1024,cacheBytes=4*1024*1024),JobPolicy()){}
   return Triple(borrow,lease,actor)
  }
  suspend fun close(b:ApplicationInfrastructure.Borrow,l:ApplicationResidentJobs.Lease,a:RuntimeArchives){
   if(!a.locallyReleased())try{a.shutdown();owner.residentArchives.retire(a)}catch(_:Throwable){}
   try{owner.residentJobs.release(l)}catch(_:Throwable){}
   if(owner.snapshot().generations!=0)try{owner.release(b.generation)}catch(_:Throwable){}
   if(owner.closeAndJoin() is Outcome.Success){source.cleanup();path.toFile().deleteRecursively()}else held.addAll(listOf(owner,source))
  }
 }
class ArchiveOwnedCaptureIntegrationTest {
 @Test fun originalRootCapturesMemberAndNestedOpeningThenRetiresActualWrappers()=runBlocking<Unit>{
  val f=ArchiveOwnedCaptureFixture();val(b,l,a)=f.open()
  try{
   val payload="real nested payload 雪🐊".toByteArray();val inner=zip("inside-🐊",payload)
   val original=f.source.source(zip("inner.zip",inner))
   val parent=a.open(original.location,original.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
   val member=a.members(parent).single()
   val output=a.materialize(parent,member)
   assertTrue(a.ownedResources().any{it.id==output&&it.kind==OwnedArchiveKind.OUTPUT})
   a.releaseUnsubmitted(output).ok()
   val child=a.openNested(parent,member,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
   assertEquals(2,a.ownedResources().count{it.kind==OwnedArchiveKind.SESSION})
   assertEquals("inside-🐊",a.members(child).single().location.memberPath)
   val content=a.materialize(child,a.members(child).single())
   assertTrue(a.ownedResources().any{it.id==content})
   a.releaseUnsubmitted(content).ok();a.closeSession(child);a.closeSession(parent)
   assertTrue(a.ownedResources().isEmpty());assertTrue(l.jobs().ok().isEmpty())
  }finally{f.close(b,l,a)}
 }
}

/** This class deliberately retains uncertain Native ownership; class-level JVM isolation
 * prevents that real held gate from contaminating the independent healthy scenario. */
class ArchiveOwnedCaptureUnknownIntegrationTest {
 @Test fun opaqueNestedConstructorFailureStillExposesSameOriginalRootSessionAndHoldsCustody()=runBlocking<Unit>{
  val f=ArchiveOwnedCaptureFixture();val(b,l,a)=f.open()
  try{
   val encrypted=Files.readAllBytes(java.nio.file.Path.of("..","archives","src","test","resources","sevenz","hidden-aes.7z"))
   val original=f.source.source(zip("hidden.7z",encrypted))
   val parent=a.open(original.location,original.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
   val before=a.ownedResources().single().id
   try{a.openNested(parent,a.members(parent).single(),ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,"WrongFixtureOnly".toCharArray());fail("Wrong actual encrypted-header password")}
   catch(_:ArchiveException){}
   val heldChild=a.ownedResources().filter{it.kind==OwnedArchiveKind.SESSION&&it.id!=before}.single()
   try{a.closeSession(heldChild.id);fail("Opaque constructor resources remain uncertain") }catch(_:ContentCloseException){}
   assertTrue(a.ownedResources().any{it.id==heldChild.id})
   var refused=false;try{a.shutdown()}catch(_:Throwable){refused=true};assertTrue("Held original nested owner cannot be cleared",refused)
   assertFalse(a.locallyReleased());assertTrue(f.owner.closeAndJoin() is Outcome.Failed)
  }finally{f.close(b,l,a)}
  // Exact actual references remain in the test fixture. JVM exit is not typed retirement.
 }
}
private val held=mutableListOf<Any>()
