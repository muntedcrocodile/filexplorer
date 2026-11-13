package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.workspace.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.IdentityHashMap

class GateWorkspaceStoreTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private fun blocked(root:java.nio.file.Path):Boolean {
  val code="import fcntl,sys\nf=open(sys.argv[1], 'r+b')\ntry:\n fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB)\nexcept BlockingIOError:\n sys.exit(23)\nsys.exit(0)\n"
  val child=ProcessBuilder("/usr/bin/python3","-c",code,root.resolve("owner.lock").toString()).start()
  try{check(child.waitFor(3,TimeUnit.SECONDS));return child.exitValue()==23}
  finally{if(child.isAlive){child.destroyForcibly();check(child.waitFor(3,TimeUnit.SECONDS))}}
 }
 @Test fun exactExistingFormatRoundTripAndActualBindingAcrossOwners()=runBlocking<Unit>{
  val parent=Files.createTempDirectory("gate-workspace-format-");val root=parent.resolve("workspace")
  val original=WorkspaceRecord(defaults=ViewSettings(showHidden=false))
  FileWorkspaceStore(root).use{it.commit(original)} // known old constructor closed BEFORE native gate
  // This host legacy ctor uses umask022 for its lock. Prepare a genuinely private
  // input fixture explicitly; production refuses overbroad controls, never chmods.
  Files.setPosixFilePermissions(root.resolve("owner.lock"),java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
  val before=Files.readAllBytes(root.resolve("workspace.bin"));val gate=PrivateIoGate.open{}
  val member=gate.enrollRoot(parent){}.child("workspace"){}
  var opening:GateWorkspaceOpening?=null
  try{
   val store=GateWorkspaceStore.open(member){opening=it;assertEquals("OPENING",it.snapshot().phase);assertFalse(it.snapshot().ownerRetained)}
   assertEquals(original,store.load());assertArrayEquals(before,Files.readAllBytes(root.resolve("workspace.bin")))
   gate.validateStoreBinding(store.binding,store);assertTrue(blocked(root))
   val updated=original.copy(defaults=original.defaults.copy(showHidden=true));store.commit(updated)
   assertArrayEquals(WorkspacePersistenceCodec.encode(updated),Files.readAllBytes(root.resolve("workspace.bin")))
   store.close();assertEquals("CLOSED",opening!!.snapshot().phase);assertFalse(blocked(root))
   val next=GateWorkspaceStore.open(member){}
   try{assertEquals(updated,next.load());assertTrue(blocked(root));store.close();assertTrue(blocked(root))}finally{next.close()}
  }finally{opening?.close();gate.closeAndJoin().ok();parent.toFile().deleteRecursively()}
 }
 @Test fun actualPostCloseAuxiliaryFailureRetainsPrimaryAndNeverReattemptsLogicalClose()=runBlocking<Unit>{
  val parent=Files.createTempDirectory("gate-workspace-close-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(parent){}.child("workspace",true){}
  var inject=false;val attempts=IdentityHashMap<PrivateIoFileOpening,Int>()
  val opening=GateWorkspaceOpening{actual->
   attempts[actual]=(attempts[actual]?:0)+1
   val result=actual.close()
   if(inject){inject=false;Outcome.Failed(Failure(FailureCode.IO,"Test fault AFTER same actual native close"))}else result
  }
  val store=GateWorkspaceStore.openOwned(member,opening){}
  val path=parent.resolve("workspace")
  try{
   inject=true
   try{store.commit(WorkspaceRecord());fail("Actual auxiliary close failure") }catch(_:java.io.IOException){}
   assertEquals("HELD",opening.snapshot().phase);assertEquals(1,opening.snapshot().uncertainResources);assertTrue(blocked(path))
   repeat(2){assertTrue(opening.close() is Outcome.Failed);assertTrue(blocked(path))}
   assertEquals(1,attempts.values.max())
  }finally{
   // Explicit owned test native teardown only. Does NOT retire the uncertain logical store.
   held+=opening;gate.closeAndJoin().ok();parent.toFile().deleteRecursively()
  }
 }
 @Test fun pendingOrMissingCommittedStateNeverInitializesOverItAndCaptureKeepsOriginalCE()=runBlocking<Unit>{
  val parent=Files.createTempDirectory("gate-workspace-refuse-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(parent){}.child("workspace",true){}
  val root=parent.resolve("workspace");val original=CancellationException("Opening capture")
  try{
   try{GateWorkspaceStore.open(member){throw original};fail()}catch(actual:CancellationException){assertSame(original,actual)}
   assertFalse(Files.exists(root.resolve("owner.lock")))
   Files.write(root.resolve("workspace.pending"),byteArrayOf(4,5,6));Files.setPosixFilePermissions(root.resolve("workspace.pending"),java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
   try{GateWorkspaceStore.open(member){};fail("Unknown pending") }catch(_:IllegalStateException){}
   assertArrayEquals(byteArrayOf(4,5,6),Files.readAllBytes(root.resolve("workspace.pending")));assertFalse(Files.exists(root.resolve("workspace.bin")))
   Files.delete(root.resolve("workspace.pending")) // explicit test fixture only
   val store=GateWorkspaceStore.open(member){}
   try{try{store.load();fail("Previous owner without committed record") }catch(_:IllegalStateException){}}finally{store.close()}
  }finally{gate.closeAndJoin().ok();parent.toFile().deleteRecursively()}
 }
 companion object {private val held=mutableListOf<GateWorkspaceOpening>()}
}
