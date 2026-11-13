package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** Actual JNI private channels and separate-child POSIX exclusion. No Android root,
 * whole graph seal or generic-read admission follows from these checks. */
class GateRuntimeRootTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private fun blocked(path:java.nio.file.Path):Boolean {
  val code="import fcntl,sys\nf=open(sys.argv[1], 'r+b')\ntry:\n fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB)\nexcept BlockingIOError:\n sys.exit(23)\nsys.exit(0)\n"
  val actual=ProcessBuilder("/usr/bin/python3","-c",code,path.resolve("runtime.owner").toString()).start()
  try{check(actual.waitFor(3,TimeUnit.SECONDS));return actual.exitValue()==23}
  finally{if(actual.isAlive){actual.destroyForcibly();check(actual.waitFor(3,TimeUnit.SECONDS))}}
 }
 @Test fun privateRootRoundTripUsesSameMemberAndBlocksLegacyDescriptorBeforeOpen()=runBlocking<Unit>{
  val parent=Files.createTempDirectory("gate-runtime-root-");val path=parent.resolve("runtime")
  val gate=PrivateIoGate.open{};val parentMember=gate.enrollRoot(parent){};val member=parentMember.child("runtime",true){}
  var opening:RuntimeRootOpening?=null
  try{
   val root=PrivateRuntimeRoot.openPrivate({path},member,parentMember,true){opening=it;assertFalse(Files.exists(path.resolve("runtime.owner")))}
   assertEquals(RuntimeRootOpeningState.OPEN,opening!!.snapshot().state);gate.validateStoreBinding(root.binding!!,root)
   assertEquals(5,root.privateDirectories.size);assertTrue(blocked(path))
   // Blanket negative legacy refusal while an actual private root is registered:
   // no equal-path/canonical alias test can reach another ordinary owner descriptor.
   try{PrivateRuntimeRoot(path);fail("Legacy duplicate") }catch(_:IllegalStateException){}
   assertTrue(blocked(path))
   root.close();assertFalse(blocked(path));assertEquals(RuntimeRootOpeningState.CLOSED,opening!!.snapshot().state)
   val again=PrivateRuntimeRoot.openPrivate({path},member,parentMember,false){}
   try{assertTrue(blocked(path));gate.validateStoreBinding(again.binding!!,again);root.close();assertTrue(blocked(path))}finally{again.close()}
   root.close() // old positive close cannot clear the newer root membership
  }finally{opening?.close();gate.closeAndJoin().ok();parent.toFile().deleteRecursively()}
 }
 @Test fun auxiliaryStillOpenPreventsPrimaryAttemptUntilActualOwnerCanSettle()=runBlocking<Unit>{
  val parent=Files.createTempDirectory("gate-runtime-root-held-");val path=parent.resolve("runtime")
  val gate=PrivateIoGate.open{};val parentMember=gate.enrollRoot(parent){};val member=parentMember.child("runtime",true){}
  val root=PrivateRuntimeRoot.openPrivate({path},member,parentMember,true){}
  val auxiliary=member.claimFile("owned-aux",PrivateIoFilePurpose.TEMP_NEW){}
  try{
   try{root.close();fail("Unsettled actual auxiliary") }catch(_:java.io.IOException){}
   assertTrue(blocked(path)) // no primary native close was permitted
   auxiliary.close();root.close();assertFalse(blocked(path))
  }finally{auxiliary.close();root.close();gate.closeAndJoin().ok();parent.toFile().deleteRecursively()}
 }
 @Test fun missingCommittedLayoutRefusesWithoutReinitializingAndOriginalCancellationSurvives()=runBlocking<Unit>{
  val parent=Files.createTempDirectory("gate-runtime-root-corrupt-");val path=parent.resolve("runtime")
  val gate=PrivateIoGate.open{};val parentMember=gate.enrollRoot(parent){};val member=parentMember.child("runtime",true){}
  val original=CancellationException("Capture before filesystem")
  try{
   try{PrivateRuntimeRoot.openPrivate({error("No path supplier after cancelled capture")},member,parentMember,true){throw original};fail()}
   catch(actual:CancellationException){assertSame(original,actual)}
   assertFalse(Files.exists(path.resolve("runtime.owner")))
   try{PrivateRuntimeRoot.openPrivate({path},member,parentMember,false){};fail("Existing root missing marker") }catch(_:IllegalArgumentException){}
   assertFalse(Files.exists(path.resolve("layout-v1")));assertFalse(blocked(path))
  }finally{gate.closeAndJoin().ok();parent.toFile().deleteRecursively()}
 }
}
