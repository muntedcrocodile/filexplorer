package dev.muntedcrocodile.filexplorer.archives

import org.apache.commons.compress.archivers.tar.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal fun strictUtf8(bytes:ByteArray):String=try { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString() }catch(_:Exception){reject(ArchiveCode.UNSAFE)}
internal class GuardedTar(private val source:InputStream,private val budget:Budget):TarArchiveInputStream(source,"UTF-8") {
 private var headers=0;private var metaBytes=0L;private var currentMeta:TarArchiveEntry?=null
 private var metadata=ByteArrayOutputStream()
 fun verifyEnd() {
  val buffer=ByteArray(65536)
  while(true){budget.check();val n=source.read(buffer);if(n<0)break;if(n==0)reject(ArchiveCode.CORRUPT_OR_PASSWORD);if((0 until n).any{buffer[it]!=0.toByte()})reject(ArchiveCode.UNSUPPORTED)}
 }
 override fun readRecord():ByteArray? {
  budget.check();val record=super.readRecord() ?: reject(ArchiveCode.CORRUPT_OR_PASSWORD)
  if(record.any { it!=0.toByte() }) {
   if(++headers>budget.limits.entries*2)reject(ArchiveCode.LIMIT)
   val header=TarArchiveEntry(record)
   if(!header.isCheckSumOK)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
   if(header.isSparse)reject(ArchiveCode.UNSUPPORTED)
   if(header.size<0||header.size>budget.limits.memberBytes)reject(ArchiveCode.LIMIT)
   if(header.isPaxHeader||header.isGlobalPaxHeader||header.isGNULongNameEntry||header.isGNULongLinkEntry) {
    metaBytes+=header.size
    if(header.size>65536||metaBytes>1048576)reject(ArchiveCode.LIMIT)
   }
   for(range in listOf(0 until 100,345 until 500)) {
    val bytes=record.sliceArray(range).takeWhile{it!=0.toByte()}.toByteArray();strictUtf8(bytes)
   }
  }
  return record
 }
 override fun read(b:ByteArray,o:Int,l:Int):Int {
  val entry=currentEntry
  val meta=entry!=null&&(entry.isPaxHeader||entry.isGlobalPaxHeader||entry.isGNULongNameEntry||entry.isGNULongLinkEntry)
  if(meta&&currentMeta!==entry){metadata=ByteArrayOutputStream();currentMeta=entry}
  val n=super.read(b,o,l)
  if(meta&&n>0){if(metadata.size()+n>65536)reject(ArchiveCode.LIMIT);metadata.write(b,o,n);if(metadata.size().toLong()==entry.size)strictUtf8(metadata.toByteArray())}
  return n
 }
}
