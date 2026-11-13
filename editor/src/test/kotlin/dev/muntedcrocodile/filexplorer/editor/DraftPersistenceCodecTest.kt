package dev.muntedcrocodile.filexplorer.editor

import org.junit.Assert.*
import org.junit.Test

class DraftPersistenceCodecTest {
 private fun genuine():DraftRecord {
  val bytes=javaClass.getResourceAsStream("/drafts/genuine-schema1.bin")!!.use{it.readBytes()}
  return DraftCodec.decode(bytes)
 }
 @Test fun originalMigrationAndExactCurrentBytesRemainIdentical(){
  val original=genuine();val bytes=DraftPersistenceCodec.encode(original)
  assertArrayEquals(DraftCodec.encode(original),bytes)
  assertEquals(original,DraftPersistenceCodec.decode(bytes))
  bytes[0]=(bytes[0].toInt() xor 1).toByte()
  try{DraftPersistenceCodec.decode(bytes);fail("Checksum") }catch(_:IllegalArgumentException){}
  try{DraftPersistenceCodec.decodeInputAuthority(ByteArray(35));fail("Ledger bound") }catch(_:IllegalArgumentException){}
  try{DraftPersistenceCodec.decodeInputAuthority(ByteArray(DraftPersistenceCodec.MAX_INPUT_AUTHORITY_BYTES+1));fail("Ledger cap before copy") }catch(_:IllegalArgumentException){}
 }
 @Test fun historyIteratorIsBoundedBeforeExistingSizeBasedSerializer(){
  var count=0
  val bad=object:AbstractList<EditDelta>(){
   override val size:Int get()=0
   override fun get(index:Int):EditDelta=error("No index access")
   override fun iterator():Iterator<EditDelta> = object:Iterator<EditDelta>{
    override fun hasNext()=true
    override fun next():EditDelta{count++;return EditDelta(0,"","")}
   }
  }
  try{DraftPersistenceCodec.encode(genuine().copy(undo=bad));fail("Bound actual iterator") }catch(_:IllegalArgumentException){}
  assertEquals(100_000,count)
 }
}
