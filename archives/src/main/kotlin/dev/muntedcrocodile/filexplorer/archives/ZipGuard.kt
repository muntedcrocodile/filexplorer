package dev.muntedcrocodile.filexplorer.archives

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel

/** Same bounded central-directory preflight for legacy snapshots and actual owned
 * codec aliases. This accepts a channel capability, never a user/private pathname. */
internal object ZipGuard {
    /** Validate the exact selected local header against central facts BEFORE Zip4j
     * may initialize a decryptor. Central size/CRC supplies descriptor-mode bounds.
     * Return AES version for its defined CRC semantics; no pathname is opened. */
    fun local(channel:SeekableByteChannel,entry:org.apache.commons.compress.archivers.zip.ZipArchiveEntry,checkpoint:()->Unit):Int?{
        fun read(count:Int):ByteArray{
            val buffer=ByteBuffer.allocate(count)
            while(buffer.hasRemaining()){checkpoint();val remaining=buffer.remaining();val n=channel.read(buffer);if(n !in 1..remaining)reject(ArchiveCode.CORRUPT_OR_PASSWORD)}
            return buffer.array()
        }
        val offset=entry.localHeaderOffset;val length=channel.size()
        if(offset<0||offset>length-30)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
        channel.position(offset);val fixed=ByteBuffer.wrap(read(30)).order(ByteOrder.LITTLE_ENDIAN)
        if(fixed.int!=0x04034b50)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
        val flags=fixed.getShort(6).toInt() and 65535
        val method=fixed.getShort(8).toInt() and 65535
        if(flags!=entry.rawFlag||method!=entry.method)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
        if(flags and (0x40 or 0x2000)!=0||method !in setOf(0,8,99))reject(ArchiveCode.UNSUPPORTED)
        val nameLength=fixed.getShort(26).toInt() and 65535;val extraLength=fixed.getShort(28).toInt() and 65535
        if(nameLength!=entry.rawName.size||offset+30L+nameLength+extraLength>length)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
        if(!read(nameLength).contentEquals(entry.rawName))reject(ArchiveCode.UNSAFE)
        val local=read(extraLength)
        fun aes(bytes:ByteArray):ByteArray?{
            var at=0;var found:ByteArray?=null
            while(at<bytes.size){
                checkpoint();if(at>bytes.size-4)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
                val header=ByteBuffer.wrap(bytes,at,4).order(ByteOrder.LITTLE_ENDIAN)
                val id=header.short.toInt() and 65535;val size=header.short.toInt() and 65535
                if(size>bytes.size-at-4)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
                if(id==0x9901){if(found!=null||size!=7)reject(ArchiveCode.UNSUPPORTED);found=bytes.copyOfRange(at+4,at+11)}
                at+=size+4
            };return found
        }
        val original=aes(entry.centralDirectoryExtra);val current=aes(local)
        if((original==null)!=(current==null)||original!=null&&!original.contentEquals(current))reject(ArchiveCode.CORRUPT_OR_PASSWORD)
        val version=if(method==99){
            val data=ByteBuffer.wrap(current?:reject(ArchiveCode.CORRUPT_OR_PASSWORD)).order(ByteOrder.LITTLE_ENDIAN)
            val version=data.short.toInt() and 65535
            if(version !in 1..2||data.get(2)!=65.toByte()||data.get(3)!=69.toByte()||data.get(4).toInt() !in 1..3||
                (data.getShort(5).toInt() and 65535) !in setOf(0,8)||flags and 1==0)reject(ArchiveCode.UNSUPPORTED)
            version
        }else{if(current!=null)reject(ArchiveCode.UNSUPPORTED);null}
        if(flags and 8==0){
            if((fixed.getInt(14).toLong() and 0xffffffffL)!=entry.crc||
                (fixed.getInt(18).toLong() and 0xffffffffL)!=entry.compressedSize||
                (fixed.getInt(22).toLong() and 0xffffffffL)!=entry.size)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
        }
        if(entry.compressedSize<0||entry.compressedSize>length-channel.position())reject(ArchiveCode.CORRUPT_OR_PASSWORD)
        return version
    }
    fun header(channel:SeekableByteChannel,limits:ArchiveLimits,checkpoint:()->Unit={}){
        fun fill(buffer:ByteBuffer){
            while(buffer.hasRemaining()){
                checkpoint();val requested=buffer.remaining();val n=channel.read(buffer)
                if(n !in 1..requested)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
            }
        }
        checkpoint()
        val size=channel.size();val tail=ByteBuffer.allocate(minOf(size,65557).toInt()).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(size-tail.capacity());fill(tail)
        val a=tail.array()
        val i=(a.size-22 downTo 0).firstOrNull{tail.getInt(it)==0x06054b50&&it+22+(tail.getShort(it+20).toInt() and 65535)==a.size}
            ?:reject(ArchiveCode.CORRUPT_OR_PASSWORD)
        val count=tail.getShort(i+10).toInt() and 65535
        if(tail.getInt(i+4)!=0||(tail.getShort(i+8).toInt() and 65535)!=count||count>limits.entries||count==65535||(i>=20&&tail.getInt(i-20)==0x07064b50))reject(ArchiveCode.UNSUPPORTED)
        val length=tail.getInt(i+12).toLong() and 0xffffffffL;val offset=tail.getInt(i+16).toLong() and 0xffffffffL
        if(length>4194304||offset>size||length>size-offset)reject(ArchiveCode.LIMIT)
        if(offset+length!=size-tail.capacity()+i)reject(ArchiveCode.UNSUPPORTED)
        val cd=ByteBuffer.allocate(length.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(offset);fill(cd);var at=0
        repeat(count){
            checkpoint()
            if(at>cd.capacity()-46||cd.getInt(at)!=0x02014b50)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
            val name=cd.getShort(at+28).toInt() and 65535;val extra=cd.getShort(at+30).toInt() and 65535;val comment=cd.getShort(at+32).toInt() and 65535
            if(name==0||cd.getShort(at+34).toInt()!=0||cd.getInt(at+20)==-1||cd.getInt(at+24)==-1||cd.getInt(at+42)==-1)reject(ArchiveCode.UNSUPPORTED)
            val record=46L+name+extra+comment
            if(record>cd.capacity()-at)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
            at+=record.toInt()
        }
        if(at!=cd.capacity())reject(ArchiveCode.UNSUPPORTED)
    }
}
