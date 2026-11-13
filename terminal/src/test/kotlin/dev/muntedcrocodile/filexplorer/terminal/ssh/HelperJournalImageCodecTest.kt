package dev.muntedcrocodile.filexplorer.terminal.ssh

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Actual original v1 writer bytes, not a hand-authored compatibility assertion. */
class HelperJournalImageCodecTest {
 @Test fun originalJournalWriterIsByteIdenticalAndDecoderRefusesCorruptOrTrailingImage(){
  val root=Files.createTempDirectory("helper-image-compat-")
  Files.setPosixFilePermissions(root,PosixFilePermissions.fromString("rwx------"))
  val owner=HelperJournalOpeningOwner.fixture()
  val actual=(owner.open(root) as HelperJournalOpenResult.Ready).journal
  try{
   val bytes=Files.readAllBytes(root.resolve("terminal-ssh-owner/state-v1.bin"))
   assertArrayEquals(bytes,HelperJournalImageCodec.encode(emptyMap(),0))
   val identity=HelperIdentity(java.util.UUID.randomUUID().toString(),java.util.UUID.randomUUID().toString())
   val open=HelperJournalRecord.Open(identity,"filexplorer-account-v1:fixture:1","01".repeat(16),1,HelperStartStage.ADMITTED)
   assertTrue(actual.transact(0,open) is HelperPersistResult.Committed)
   val image=Files.readAllBytes(root.resolve("terminal-ssh-owner/state-v1.bin"))
   assertArrayEquals(image,HelperJournalImageCodec.encode(mapOf(open.key to open),1))
   assertEquals(listOf(open),HelperJournalImageCodec.decode(image).records.values.toList())
   val decoded=HelperJournalImageCodec.decode(bytes);assertEquals(0L,decoded.revision);assertTrue(decoded.records.isEmpty())
   for(invalid in listOf(bytes.copyOf(bytes.size-1),bytes+0,bytes.copyOf().also{it[0]=0})){
    try{HelperJournalImageCodec.decode(invalid);fail("Invalid image") }catch(_:IllegalArgumentException){}
   }
  }finally{actual.closeFixtureLock();root.toFile().deleteRecursively()}
 }
}
