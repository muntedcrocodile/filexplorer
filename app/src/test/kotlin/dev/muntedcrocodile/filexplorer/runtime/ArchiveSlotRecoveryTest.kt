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
   assertNotNull(actual.opening);assertNotNull(actual.lock);assertNull(actual.namespace)
   assertArrayEquals(original,Files.readAllBytes(path.resolve("previous.zip")))
  }finally{
   // Explicit test-owned native ledger retirement after a known semantic refusal.
   // No application recovery, adoption or deletion capability is inferred.
   assertTrue(gate.closeAndJoin() is Outcome.Success);root.toFile().deleteRecursively()
  }
 }
}
