package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ArchiveSlotRecoveryTest {
 @Test fun oldSlotBytesAreNotAdoptedByNewApplicationNamespace()=runBlocking<Unit>{
  val root=Files.createTempDirectory("actual-old-archive-slot-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val context=gate.initializeEvidence{}
  val path=Files.createDirectory(root.resolve("owned-slot-0"));Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
  val original=byteArrayOf(3,5,8);Files.write(path.resolve("previous.zip"),original)
  val actual=ApplicationResidentJobs.ArchiveSlot()
  try{
   try{actual.initialize(member,0,context);fail("Old slot payload requires original recovery owner") }catch(_:IllegalStateException){}
   assertNull(actual.opening);assertNull(actual.lock);assertNull(actual.namespace)
   assertFalse(Files.exists(path.resolve(".filexplorer:owner")))
   assertArrayEquals(original,Files.readAllBytes(path.resolve("previous.zip")))
  }finally{
   // Explicit test-owned native ledger retirement after a known semantic refusal.
   // No application recovery, adoption or deletion capability is inferred.
   assertTrue(gate.closeAndJoin() is Outcome.Success);root.toFile().deleteRecursively()
  }
 } @Test fun oldOwnerLayoutRefusesBeforeAnyNewControlOrNamespaceIsCreated()=runBlocking<Unit>{
  val root=Files.createTempDirectory("actual-old-archive-owner-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val context=gate.initializeEvidence{}
  val path=Files.createDirectory(root.resolve("owned-slot-0"));Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
  Files.write(path.resolve("owner"),byteArrayOf(1));val actual=ApplicationResidentJobs.ArchiveSlot()
  try{
   try{actual.initialize(member,0,context);fail("Old control layout needs explicit migration") }catch(_:IllegalStateException){}
   assertNull(actual.opening);assertNull(actual.namespace)
   assertArrayEquals(byteArrayOf(1),Files.readAllBytes(path.resolve("owner")))
   assertFalse(Files.exists(path.resolve(".filexplorer:owner")))
  }finally{assertTrue(gate.closeAndJoin() is Outcome.Success);root.toFile().deleteRecursively()}
 }

}
