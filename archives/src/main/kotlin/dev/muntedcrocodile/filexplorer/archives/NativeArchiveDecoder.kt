package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.storage.PrivateSeekBounds
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CRC32

/** Verified decoded bytes only, never an output identity, durability or job claim. */
internal data class NativeDecodedMember(val sizeBytes:Long,val sha256:String)

/** The caller retains the exact sink before invoking this decoder. No sink close,
 * pathname reopen or intermediate member file is hidden here. The original codec
 * loan is captured before acquisition; all reads use the same retained budget. */
internal suspend fun decodeNativeMember(codecs:OwnedArchiveCodecs,member:ArchiveMember,
    format:ArchiveFormat,password:CharArray?,bounds:PrivateSeekBounds,operation:Budget,
    retain:(OwnedArchiveCodecs.Loan)->Unit,checkpoint:()->Unit={operation.check()},
    onSizeOverrun:()->Unit={},write:(ByteArray,Int,Int)->Unit):NativeDecodedMember {
    var bytes=0L
    val sha=MessageDigest.getInstance("SHA-256")
    fun copy(input:InputStream,crc:Long?=null){
        val buffer=ByteArray(32768);val hash=CRC32()
        while(true){
            checkpoint()
            val requested=operation.reserveRead(minOf(buffer.size.toLong(),member.size-bytes+1).toInt())
            val n=input.read(buffer,0,requested)
            if(n != -1&&n !in 1..requested)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
            if(n == -1)break
            if(n.toLong()>member.size-bytes){onSizeOverrun();reject(ArchiveCode.LIMIT)}
            operation.check(n.toLong());write(buffer,0,n)
            hash.update(buffer,0,n);sha.update(buffer,0,n);bytes+=n
        }
        if(bytes!=member.size||crc!=null&&hash.value!=crc)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
    }
    when(format){
        ArchiveFormat.ZIP->codecs.zip(bounds,operation,retain){zip,work->
            val entries=zip.entries;var selected:org.apache.commons.compress.archivers.zip.ZipArchiveEntry?=null
            repeat(member.ordinal+1){if(!entries.hasMoreElements())reject(ArchiveCode.SOURCE_FAILED);selected=entries.nextElement()}
            val entry=checkNotNull(selected)
            if(entry.name!=member.location.memberPath||entry.size!=member.size)reject(ArchiveCode.SOURCE_FAILED)
            if(entry.generalPurposeBit.usesEncryption())work.encryptedZip(entry,password,operation){stream,crc->copy(stream,crc)}
            else work.input({zip.getInputStream(entry)}){copy(it,entry.crc)}
        }
        ArchiveFormat.SEVEN_Z->codecs.seven(bounds,operation,password,retain){seven,work->
            val entry=seven.entries.elementAt(member.ordinal)
            if(entry.name!=member.location.memberPath||entry.size!=member.size)reject(ArchiveCode.SOURCE_FAILED)
            work.input({seven.getInputStream(entry)}){copy(it)}
        }
        else->codecs.tar(bounds,operation,format,retain){tar->
            var selected:org.apache.commons.compress.archivers.tar.TarArchiveEntry?=null
            repeat(member.ordinal+1){selected=tar.nextEntry?:reject(ArchiveCode.SOURCE_FAILED)}
            if(selected!!.name!=member.location.memberPath||selected!!.size!=member.size)reject(ArchiveCode.SOURCE_FAILED)
            copy(tar)
        }
    }
    return NativeDecodedMember(bytes,sha.digest().joinToString(""){"%02x".format(it)})
}
