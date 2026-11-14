package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.storage.PrivateSeekBounds
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.CRC32

/** Verified decoded bytes only, never an output identity, durability or job claim. */
internal data class NativeDecodedMember(val sizeBytes:Long,val sha256:String)

internal interface NativeDecodedSink {
    fun write(bytes:ByteArray,offset:Int,length:Int)
    fun verified(decoded:NativeDecodedMember,sourceCheckpoint:()->Unit)
}

private fun decodeNativeStream(member:ArchiveMember,operation:Budget,checkpoint:()->Unit,
    onSizeOverrun:()->Unit,input:InputStream,crc:Long?,write:(ByteArray,Int,Int)->Unit):NativeDecodedMember {
    var bytes=0L;val sha=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(32768);val hash=CRC32()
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
    return NativeDecodedMember(bytes,sha.digest().joinToString(""){"%02x".format(it)})
}

/** The caller retains the exact sink before invoking this decoder. No sink close,
 * pathname reopen or intermediate member file is hidden here. The original codec
 * loan is captured before acquisition; all reads use the same retained budget. */
internal suspend fun decodeNativeMember(codecs:OwnedArchiveCodecs,member:ArchiveMember,
    format:ArchiveFormat,password:CharArray?,bounds:PrivateSeekBounds,operation:Budget,
    retain:(OwnedArchiveCodecs.Loan)->Unit,checkpoint:()->Unit={operation.check()},
    onSizeOverrun:()->Unit={},write:(ByteArray,Int,Int)->Unit):NativeDecodedMember {
    fun copy(input:InputStream,crc:Long?=null)=decodeNativeStream(member,operation,checkpoint,onSizeOverrun,input,crc,write)
    return when(format){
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
}

/** One actual codec/index/loan for the whole selected tree. Child tickets are
 * reclaimed only by their exact successful close; unknowns keep the original loan. */
internal suspend fun decodeNativeTreeMembers(codecs:OwnedArchiveCodecs,nodes:List<ExtractionNode>,format:ArchiveFormat,
    password:CharArray?,bounds:PrivateSeekBounds,operation:Budget,retain:(OwnedArchiveCodecs.Loan)->Unit,
    checkpoint:()->Unit,onSizeOverrun:()->Unit,treeWork:dev.muntedcrocodile.filexplorer.storage.NativeTreeSourceWork,sink:(ExtractionNode)->NativeDecodedSink) {
    if(nodes.isEmpty())return
    val selected=nodes.associateBy{checkNotNull(it.member).ordinal}
    if(selected.size!=nodes.size)reject(ArchiveCode.INVALID)
    var found=0
    fun entry(ordinal:Int,name:String,size:Long,work:OwnedArchiveCodecs.Work?,read:(NativeDecodedSink,ArchiveMember)->NativeDecodedMember){
        checkpoint();val node=selected[ordinal]?:return
        val member=checkNotNull(node.member)
        if(member.location.memberPath!=name||member.size!=size)reject(ArchiveCode.SOURCE_FAILED)
        val target=sink(node);val decoded=read(target,member)
        target.verified(decoded){checkpoint();work?.checkpoint()};found++
    }
    when(format){
        ArchiveFormat.ZIP->codecs.zip(bounds,operation,retain,treeWork){zip,work->
            var ordinal=0;val entries=zip.entries
            while(entries.hasMoreElements()){
                val current=entries.nextElement()
                entry(ordinal++,current.name,current.size,work){target,member->
                    fun copy(input:InputStream,crc:Long?)=decodeNativeStream(member,operation,{checkpoint();work.checkpoint()},onSizeOverrun,input,crc,target::write)
                    if(current.generalPurposeBit.usesEncryption())work.encryptedZip(current,password,operation){input,crc->copy(input,crc)}
                    else work.input({zip.getInputStream(current)}){copy(it,current.crc)}
                }
            }
        }
        ArchiveFormat.SEVEN_Z->codecs.seven(bounds,operation,password,retain,treeWork){seven,work->
            var ordinal=0
            while(true){val current=seven.nextEntry?:break
                entry(ordinal++,current.name,current.size,work){target,member->
                    // The parent SevenZFile owns its decoder/folder. This child is
                    // one scoped stream reference, not a second archive closer.
                    work.input({object:InputStream(){
                        private var closed=false
                        override fun read():Int{check(!closed);return seven.read()}
                        override fun read(b:ByteArray,o:Int,n:Int):Int{check(!closed);return seven.read(b,o,n)}
                        override fun close(){closed=true}
                    }}){decodeNativeStream(member,operation,{checkpoint();work.checkpoint()},onSizeOverrun,it,null,target::write)}
                }
            }
        }
        else->codecs.tarWork(bounds,operation,format,retain,treeWork){tar,work->
            var ordinal=0
            while(true){val current=tar.nextEntry?:break
                entry(ordinal++,current.name,current.size,work){target,member->decodeNativeStream(member,operation,{checkpoint();work.checkpoint()},onSizeOverrun,tar,null,target::write)}
            }
            tar.verifyEnd()
        }
    }
    if(found!=selected.size)reject(ArchiveCode.SOURCE_FAILED)
}
