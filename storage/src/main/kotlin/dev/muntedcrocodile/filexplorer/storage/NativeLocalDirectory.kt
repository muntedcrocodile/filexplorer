package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.math.BigInteger
import java.time.Instant
import java.util.Collections

data class NativeLocalDirectoryBounds(val maxEntries:Int=10000,val maxNameBytes:Long=2560000,
    val maxPages:Int=10001,val deadlineNanos:Long){
    init{require(maxEntries in 1..10000 && maxNameBytes in 1..2560000 && maxPages in 1..10001 && deadlineNanos>0)}
}
class NativeLocalDirectoryPage(entries:List<DirectoryEntry>,val eofObserved:Boolean,val entriesObserved:Int,val nameBytesObserved:Long){
    val entries:List<DirectoryEntry> = Collections.unmodifiableList(ArrayList(entries))
}
/** Retains actual getdents cursor and SAME held directory, never resumes by name or
 * caller offset. Page results are observations; earlier pages survive later errors. */
class NativeLocalDirectory internal constructor(issuer:NativeLocalIo,slot:OwnedIoRegistry.Slot,private val location:Location.Local,
    private val bounds:NativeLocalDirectoryBounds):NativeLocalOpening(issuer,slot,location){
    private var directory:PrivateIoResource?=null
    private var original:DirectoryEntry?=null
    private var entries=0;private var names=0L;private var pages=0
    @Volatile private var last:NativeLocalDirectoryPage?=null
    fun lastPage():NativeLocalDirectoryPage?=last
    private fun checkpoint(){if(System.nanoTime()>=bounds.deadlineNanos)throw StorageFailure(Failure(FailureCode.IO,"Local directory deadline exhausted; partial"))}
    internal suspend fun acquire(path:ByteArray)=perform{
        checkpoint();val r=resource();directory=r
        nativeResult(NativePrivateIo.userMetadata0(r.token,path));val actual=userEntry(location,r,issuer.context)
        if(actual.metadata.type.valueOrNull()!=EntryType.DIRECTORY)unsupported("Local list requires an actual directory")
        original=actual;observed=actual
        nativeResult(NativePrivateIo.userPromote0(r.token,true));checkpoint()
    }
    suspend fun nextPage():Outcome<NativeLocalDirectoryPage>{
        try{return Outcome.Success(perform{
            checkpoint();last?.takeIf{it.eofObserved}?.let{return@perform it}
            check(pages<bounds.maxPages && entries<bounds.maxEntries){"Local directory bound exhausted; EOF unknown"}
            pages=Math.addExact(pages,1) // nonrefundable attempt BEFORE actual getdents
            current(location,original!!,directory!!)
            val count=minOf(128,bounds.maxEntries-entries);val buffer=ByteArray(1+count*257)
            val used=NativePrivateIo.userNext0(directory!!.token,count,buffer)
            if(used<0)nativeResult(-used);check(used in 1..buffer.size && buffer[0] in 0..1)
            val raw=ArrayList<String>(count);var pos=1
            while(pos<used){check(used-pos>=2);val length=((buffer[pos].toInt() and 255) shl 8) or (buffer[pos+1].toInt() and 255);pos+=2
                check(length in 1..255 && length<=used-pos && raw.size<count)
                names=Math.addExact(names,length.toLong());check(names<=bounds.maxNameBytes){"Local directory name bound exhausted"}
                val bytes=buffer.copyOfRange(pos,pos+length);val name=exactUserText(bytes,length);privateComponentBytes(name);raw+=name;pos+=length
            }
            entries=Math.addExact(entries,raw.size)
            val values=ArrayList<DirectoryEntry>(raw.size)
            for(name in raw){checkpoint();val r=resource()
                try{nativeResult(NativePrivateIo.userChild0(r.token,directory!!.token,privateComponentBytes(name)))
                    val child=Location.Local(AbsolutePath(location.navigationPath.value.trimEnd('/')+"/"+name));values+=userEntry(child,r,issuer.context)
                }finally{retire(r)}
            }
            current(location,original!!,directory!!);checkpoint()
            NativeLocalDirectoryPage(values,buffer[0]==1.toByte(),entries,names).also{last=it}
        })}catch(primary:Throwable){return failed(primary)}
    }
}

/** Pure held FSTAT projection, no principal lookup/realpath or hidden path probe.
 * Unclassified/FUSE kernel access metadata stays explicitly synthetic; no tokens. */
internal fun userEntry(location:Location.Local,resource:PrivateIoResource,context:LocalStrictEvidenceContext):DirectoryEntry{
    context.issuer.requireEvidence(context);val stat=resource.stat(true);val v=stat.values
    val p=NativePrivateIo.userPosix0(resource.token);if(p<0)nativeResult(-p);val posix=p==1
    val type=when(v[2].toInt() and 0xF000){0x8000->EntryType.REGULAR_FILE;0x4000->EntryType.DIRECTORY;0xA000->EntryType.SYMBOLIC_LINK
        0x6000->EntryType.BLOCK_DEVICE;0x2000->EntryType.CHARACTER_DEVICE;0x1000->EntryType.FIFO;0xC000->EntryType.SOCKET;else->EntryType.OTHER}
    if(type==EntryType.REGULAR_FILE && posix)return heldEntry(location,stat,context.bootId,"android-local-v1")
    fun <T> access(value:T):Metadata<T> = if(posix)Metadata.Reported(value)else Metadata.Synthetic(value,"Kernel access view on unclassified filesystem; not underlying POSIX authority")
    fun instant(n:Int)=Instant.ofEpochSecond(v[n],v[n+1])
    val size:Metadata<Long> = if(v[6]>=0)Metadata.Reported(v[6])else unknown()
    val modified=Metadata.Reported(instant(10))
    val target:Metadata<String> = if(type==EntryType.SYMBOLIC_LINK){val buffer=ByteArray(4097);val n=NativePrivateIo.userLink0(resource.token,buffer);if(n<0)nativeResult(-n);Metadata.Reported(exactUserText(buffer,n))}else unknown()
    return DirectoryEntry(location,location.navigationPath.value.substringAfterLast('/').ifEmpty{"/"},EntryMetadata(
        type=Metadata.Reported(type),mode=access(PosixMode(v[2].toInt() and 0xFFF)),linkCount=access(v[3]),owner=access(Principal(v[4],null)),group=access(Principal(v[5],null)),
        sizeBytes=size,modified=modified,accessed=Metadata.Reported(instant(8)),changed=Metadata.Reported(instant(12)),symlinkTarget=target,
        device=access(BigInteger(java.lang.Long.toUnsignedString(v[0]))),inode=access(BigInteger(java.lang.Long.toUnsignedString(v[1]))),
        allocatedBlocks=if(v[7]>=0)Metadata.Reported(BlockCount(v[7],512))else unknown()),
        if(posix)ObjectEvidence("android-local-v1:${context.bootId}:${v[0]}:${v[1]}","${v[12]}:${v[13]}:${v[10]}:${v[11]}:${v[6]}:${v[2]}:${v[4]}:${v[5]}:${v[3]}",size,modified)
        else ObjectEvidence(null,null,size,modified))
}
