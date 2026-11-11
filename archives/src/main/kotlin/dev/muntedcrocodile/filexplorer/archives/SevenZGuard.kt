package dev.muntedcrocodile.filexplorer.archives

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import org.apache.commons.compress.archivers.sevenz.SevenZFile

/** Fixed signature/span preflight plus retained legacy plain-header diagnostic.
 * Production encoded headers require the mandatory source-fork budget before construction;
 * legacy reflection below is not the production constructor or payload security boundary. */
internal object SevenZGuard {
 fun header(channel:SeekableByteChannel,allowEncoded:Boolean=false) {
  val start=ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
  channel.position(0);while(start.hasRemaining())if(channel.read(start)<0)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
  val raw=start.array()
  if(!raw.copyOfRange(0,6).contentEquals(byteArrayOf(0x37,0x7a,0xbc.toByte(),0xaf.toByte(),0x27,0x1c)))reject(ArchiveCode.CORRUPT_OR_PASSWORD)
  val offset=start.getLong(12);val size=start.getLong(20)
  if(offset<0||size !in 1..1048576||offset>channel.size()-32||size>channel.size()-32-offset)reject(ArchiveCode.LIMIT)
  channel.position(32+offset);val tag=ByteBuffer.allocate(1);if(channel.read(tag)!=1)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
  if(tag.array()[0]!=1.toByte()&&(!allowEncoded||tag.array()[0]!=23.toByte()))reject(ArchiveCode.UNSUPPORTED)
  channel.position(0)
 }
 private fun field(value:Any,name:String):Any = value.javaClass.getDeclaredField(name).apply{isAccessible=true}.get(value) ?: reject(ArchiveCode.UNSUPPORTED)
 fun graph(file:SevenZFile,passwordChars:Int,limits:ArchiveLimits,compressedBytes:Long=limits.compressedBytes):Long {
  try {
   val archive=field(file,"archive")
   val folders=field(archive,"folders") as Array<*>
   val files=field(archive,"files") as Array<*>
   if(folders.size>limits.entries||files.size>limits.entries)reject(ArchiveCode.LIMIT)
   val packedSizes=field(archive,"packSizes") as LongArray
   val packedPosition=field(archive,"packPos") as Long
   if(packedSizes.size!=folders.size||folders.any{it==null}||packedSizes.any{it<0||it>compressedBytes})reject(ArchiveCode.UNSUPPORTED)
   var packedTotal=0L
   for(size in packedSizes)packedTotal=Math.addExact(packedTotal,size)
   if(packedPosition<0||packedTotal>compressedBytes-32||packedPosition>compressedBytes-32-packedTotal)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
   var total=0L;var unpackWork=0L
   for((folderIndex,folder) in folders.filterNotNull().withIndex()) {
    val coders=field(folder,"coders") as Array<*>
    if(coders.size !in 1..8)reject(ArchiveCode.LIMIT)
    var decoderMemory=0L
    for(coder in coders.filterNotNull()) {
     if(field(coder,"numInStreams")!=1L||field(coder,"numOutStreams")!=1L)reject(ArchiveCode.UNSUPPORTED)
     val method=(field(coder,"decompressionMethodId") as ByteArray).joinToString(""){"%02x".format(it)}
     if(method !in setOf("00","030101","21","06f10701"))reject(ArchiveCode.UNSUPPORTED)
     val properties=runCatching { field(coder,"properties") as ByteArray }.getOrDefault(byteArrayOf())
     val memory=when(method) {
      "030101" -> {
       if(properties.size!=5)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
       val dict=ByteBuffer.wrap(properties,1,4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
       if(dict>limits.decoderMemoryKiB.toLong()*1024)reject(ArchiveCode.LIMIT)
       org.tukaani.xz.LZMAInputStream.getMemoryUsage(dict.toInt(),properties[0]).toLong()
      }
      "21" -> {
       if(properties.size!=1)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
       val p=properties[0].toInt() and 255
       if(p>39)reject(ArchiveCode.LIMIT)
       val dict=(2L or (p.toLong() and 1)) shl (p/2+11)
       if(dict>limits.decoderMemoryKiB.toLong()*1024)reject(ArchiveCode.LIMIT)
       org.tukaani.xz.LZMA2InputStream.getMemoryUsage(dict.toInt()).toLong()
      }
      else -> 64L
     }
     decoderMemory=Math.addExact(decoderMemory,memory)
     if(decoderMemory>limits.decoderMemoryKiB)reject(ArchiveCode.LIMIT)
     if(method=="06f10701") {
      val p=field(coder,"properties") as ByteArray
      if(p.size !in 2..34)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
      val a=p[0].toInt() and 255;val b=p[1].toInt() and 255
      val power=a and 63;val salt=((a ushr 7) and 1)+(b ushr 4);val iv=((a ushr 6) and 1)+(b and 15)
      if(salt>16||iv>16||p.size!=2+salt+iv)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
      if(power>19 && power!=63)reject(ArchiveCode.LIMIT)
      val rounds=if(power==63) 1L else 1L shl power
      total=Math.addExact(total,Math.multiplyExact(rounds,(salt+passwordChars*2+8).toLong()))
      if(total>limits.kdfByteRounds)reject(ArchiveCode.LIMIT)
     }
    }
    //1in/1out linear chain, all indexes bounded; reject cycles and disconnected coders.
    val pairs=field(folder,"bindPairs") as Array<*>
    val packed=field(folder,"packedStreams") as LongArray
    if(packed.size!=1||pairs.size!=coders.size-1)reject(ArchiveCode.UNSUPPORTED)
    var index=packed[0];val seen=mutableSetOf<Long>()
    while(index>=0) {
     if(index>=coders.size||!seen.add(index))reject(ArchiveCode.CORRUPT_OR_PASSWORD)
     val next=pairs.filterNotNull().filter { field(it,"outIndex")==index }
     if(next.size>1)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
     index=next.firstOrNull()?.let { field(it,"inIndex") as Long } ?: -1
    }
    if(seen.size!=coders.size)reject(ArchiveCode.UNSUPPORTED)
    val sizes=field(folder,"unpackSizes") as LongArray
    for(size in sizes){if(size<0||size>limits.expandedBytes||size>maxOf(1L,packedSizes[folderIndex])*limits.ratio)reject(ArchiveCode.LIMIT);unpackWork=Math.addExact(unpackWork,size);if(unpackWork>limits.workBytes)reject(ArchiveCode.LIMIT)}
   }
   return total
  }catch(e:ArchiveException){throw e}catch(_:Exception){reject(ArchiveCode.UNSUPPORTED)}
 }
}
