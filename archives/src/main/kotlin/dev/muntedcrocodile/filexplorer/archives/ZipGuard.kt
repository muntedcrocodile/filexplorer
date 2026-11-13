package dev.muntedcrocodile.filexplorer.archives

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel

/** Same bounded central-directory preflight for legacy snapshots and actual owned
 * codec aliases. This accepts a channel capability, never a user/private pathname. */
internal object ZipGuard {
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
