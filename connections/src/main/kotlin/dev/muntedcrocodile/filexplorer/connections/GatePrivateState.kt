package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.file.Path

/** Explicit gate-backed private store. All presence/type/size decisions and bytes use
 * SAME actual member, never a parallel Path lookup or a generic content-read exemption.
 * The existing state schema, credential codec/AAD and atomic rename ordering are intact. */
internal class GatePrivateState(directory:Path,private val member:PrivateIoMember,
    private val opening:ConnectionStateOpening,private val fault:(String)->Unit):ConnectionDiskState {
    private val existed:Boolean
    init{
        opening.attachState(this)
        opening.claimDirectory(directory) // process legacy-duplicate exclusion BEFORE owner FD
        val owner=probe("owner.lock")
        existed=owner!=null
        owner?.let{regular(it)}
        opening.acquirePrivatePrimary(member)
        opening.privateForce(member)
    }
    private fun probe(name:String):PrivateIoProbe.Present?=when(val fact=opening.privateProbe(member,name)){
        PrivateIoProbe.Missing->null
        is PrivateIoProbe.Present->{
            if(fact.mode and 0x3f != 0)fail(ConnectionCode.INVALID)
            fact
        }
    }
    private fun regular(fact:PrivateIoProbe.Present){if(fact.type!=PrivateIoNodeType.REGULAR)fail(ConnectionCode.CORRUPT)}
    override fun load():ByteArray? {
        if(probe("profiles.pending")!=null)fail(ConnectionCode.RECOVERY_REQUIRED)
        val record=probe("profiles.bin")?:return if(existed)fail(ConnectionCode.CORRUPT)else null
        regular(record);if(record.size==null||record.size !in 0..MAX.toLong())fail(ConnectionCode.CORRUPT)
        return opening.privateFile(member,"profiles.bin",PrivateIoFilePurpose.SNAPSHOT_READ){file->
            val size=file.size();if(size !in 0..MAX.toLong())fail(ConnectionCode.CORRUPT)
            val bytes=ByteArray(size.toInt());var offset=0
            while(offset<bytes.size){val n=file.read(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));if(n<=0)fail(ConnectionCode.CORRUPT);offset+=n}
            if(file.read(size,ByteArray(1))!=-1)fail(ConnectionCode.CORRUPT)
            bytes
        }
    }
    override fun save(bytes:ByteArray){
        require(bytes.size<=MAX)
        opening.privateFile(member,"profiles.pending",PrivateIoFilePurpose.TEMP_NEW){file->
            var offset=0
            while(offset<bytes.size){val n=file.write(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));if(n<=0)fail(ConnectionCode.IO);offset+=n}
            file.force();fault("before-rename")
            opening.privateReplace(member,file,"profiles.bin")
            fault("after-rename")
            opening.privateForce(member)
        }
    }
    fun bind(actual:Connections):PrivateIoStoreBinding=opening.bindPrivateStore(member,actual)
    override fun close(){if(opening.closeLocal()!=ConnectionOpeningClose.RELEASED)throw ConnectionException(ConnectionCode.IO)}
    companion object {private const val MAX=32*1024*1024}
}
