package dev.muntedcrocodile.filexplorer.workspace

import org.junit.Assert.*
import org.junit.Test

class WorkspacePersistenceCodecTest {
 @Test fun identicalExistingBytesAndBoundedOwnCopies(){
  val record=WorkspaceRecord()
  assertArrayEquals(WorkspaceCodec.encode(record),WorkspacePersistenceCodec.encode(record))
  val bytes=WorkspacePersistenceCodec.encode(record);assertEquals(record,WorkspacePersistenceCodec.decode(bytes))
  bytes[0]=(bytes[0].toInt() xor 1).toByte()
  try{WorkspacePersistenceCodec.decode(bytes);fail("Checksum") }catch(_:IllegalArgumentException){}
  try{WorkspacePersistenceCodec.decode(ByteArray(35));fail("Bound") }catch(_:IllegalArgumentException){}
 }
 @Test fun iteratorRatherThanUntrustedSizeBoundsBeforeOriginalCodecMaps(){
  var next=0
  val invalid=object:AbstractList<SavedTab>(){
   override val size:Int get()=0
   override fun get(index:Int):SavedTab=error("No indexed size-based allocation")
   override fun iterator():Iterator<SavedTab> = object:Iterator<SavedTab>{
    override fun hasNext()=true
    override fun next():SavedTab{next++;return SavedTab(dev.muntedcrocodile.filexplorer.core.TabId("same"),
     dev.muntedcrocodile.filexplorer.core.Location.Local(dev.muntedcrocodile.filexplorer.core.AbsolutePath("/")),emptyList(),emptyList(),dev.muntedcrocodile.filexplorer.core.ViewOverrides())}
   }
  }
  try{WorkspacePersistenceCodec.encode(WorkspaceRecord(tabs=invalid));fail("Actual bounded iterator") }catch(_:IllegalArgumentException){}
  assertEquals(256,next)
 }
}
