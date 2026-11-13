package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID
import java.security.MessageDigest

/** Private facts; no pathname/FD/lease/input admission is exposed. */
data class GateDraftOpeningSnapshot(val id:String,val phase:String,val resources:Int,val uncertain:Int,val ownerRetained:Boolean,val preparations:Int)
class GateDraftOpening internal constructor(private val closeFile:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()}) {
    private class Resource{var close:(()->Outcome<Unit>)?=null;var attempted=false;var unknown=false}
    private val monitor=Any();private val serial=Any()
    private val rows=IdentityHashMap<Resource,Resource>()
    private var primary:PrivateIoFileOpening?=null
    private var owner:PrivateIoFile?=null
    private var store:GateDraftStore?=null
    private var phase="OPENING"
    private var operations=0
    private var primaryFailure:Throwable?=null
    private val id=UUID.randomUUID().toString()
    fun snapshot()=synchronized(monitor){GateDraftOpeningSnapshot(id,phase,rows.size,rows.values.count{it.unknown},primary!=null,operations)}
    internal fun attach(actual:GateDraftStore)=synchronized(monitor){check(store==null);store=actual}
    private fun reserve()=synchronized(monitor){
        check(phase in setOf("OPENING","OPEN")&&rows.size<16)
        Resource().also{rows[it]=it}
    }
    private fun settle(row:Resource){
        val close=synchronized(monitor){check(rows[row]===row&&!row.attempted);row.attempted=true;row.close}
        val result=try{close?.invoke()?:Outcome.Failed(Failure(FailureCode.IO,"Draft acquisition is unsettled"))}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.IO,"Draft resource close is unsettled"))}
        synchronized(monitor){if(result is Outcome.Success)rows.remove(row)else{row.unknown=true;phase="HELD"}}
        if(result is Outcome.Failed)throw IOException("Actual draft resource remains held")
    }
    private fun <T> auxiliary(action:(Resource)->T):T {
        val row=reserve();var original:Throwable?=null
        try{return action(row)}catch(error:Throwable){original=error;throw error}
        finally{try{settle(row)}catch(error:Throwable){if(original==null)throw error else original.addSuppressed(error)}}
    }
    internal fun probe(member:PrivateIoMember,name:String):PrivateIoProbe=auxiliary{row->member.probe(name){actual->synchronized(monitor){row.close=actual::close}}}
    internal fun names(member:PrivateIoMember):List<String> = auxiliary{row->member.listNames(4096){actual->synchronized(monitor){row.close=actual::close}}}
    internal fun <T> file(member:PrivateIoMember,name:String,purpose:PrivateIoFilePurpose,action:(PrivateIoFile)->T):T=auxiliary{row->
        val file=member.claimFile(name,purpose){actual->synchronized(monitor){row.close={closeFile(actual)}}};action(file)
    }
    internal fun force(member:PrivateIoMember)=auxiliary{row->member.forceDirectory{actual->synchronized(monitor){row.close={closeFile(actual)}}}}
    internal fun replace(member:PrivateIoMember,file:PrivateIoFile,name:String)=auxiliary{row->member.replace(file,name){actual->synchronized(monitor){row.close={closeFile(actual)}}}}
    internal fun initialize(member:PrivateIoMember,actual:GateDraftStore):PrivateIoStoreBinding=synchronized(serial){
        val previous=probe(member,"owner.lock")
        if(previous is PrivateIoProbe.Present)require(previous.type==PrivateIoNodeType.REGULAR&&previous.mode and 0x3f==0)
        owner=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){captured->synchronized(monitor){check(primary==null);primary=captured}}
        force(member)
        // Old unknown/pending inputs are not adopted, discarded or recreated. The
        // same format remains readable; custody migration needs its actual issuer.
        for(name in names(member)){
            if(name=="owner.lock")continue
            check(name.startsWith("draft-")&&name.endsWith(".bin")){"Draft custody requires explicit migration/recovery"}
            DraftId(name.removePrefix("draft-").removeSuffix(".bin"))
        }
        synchronized(monitor){check(store===actual);phase="OPEN"}
        member.bindStore(checkNotNull(owner),actual)
    }
    internal fun begin()=synchronized(monitor){check(phase=="OPEN"&&operations<64);operations++}
    internal fun end()=synchronized(monitor){check(operations>0);operations--}
    internal fun <T> operation(action:()->T):T=synchronized(serial){
        begin();try{action()}catch(primary:Throwable){failed(primary);throw primary}finally{end()}
    }
    internal fun failed(primary:Throwable)=synchronized(monitor){if(primaryFailure==null)primaryFailure=primary;phase="HELD"}
    fun close():Outcome<Unit> = synchronized(serial) closing@{
        val planned=synchronized(monitor){
            if(phase=="CLOSED")return@closing Outcome.Success(Unit)
            if(operations!=0)return@closing held()
            phase="CLOSING";rows.keys.toList()
        }
        for(row in planned)if(!row.attempted)try{settle(row)}catch(_:Throwable){}
        if(synchronized(monitor){rows.isNotEmpty()})return@closing held()
        val result=synchronized(monitor){primary}?.close()?:Outcome.Success(Unit)
        synchronized(monitor){if(result is Outcome.Success){phase="CLOSED";primary=null;owner=null}else phase="HELD"}
        result
    }
    suspend fun closeAndJoin():Outcome<Unit> = withContext(Dispatchers.IO){close()}
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original draft resources remain held"))
}

/** Same existing draft bytes/checksum, all enumeration/bytes through actual member.
 * This primary is Application-owned; generation views provide original files for
 * managed staging. It never exposes a control read as user content. */
internal class GateDraftStore private constructor(private val member:PrivateIoMember,private val opening:GateDraftOpening):DraftStore {
    private class Preparation(val id:String,val expected:Long):OwnedEditorInput {
        @Volatile var actual:ManagedInputPreparation?=null
        @Volatile var input:PrivateEditorInput?=null
        @Volatile var capability:PreparedManagedInput?=null
        @Volatile var failure:Failure?=null
        override fun snapshot()=EditorInputSnapshot(id,when{failure!=null->EditorInputPhase.ATTENTION;input!=null->EditorInputPhase.SEALED;else->EditorInputPhase.PREPARING},expected,input,false,failure)
    }
    private val monitor=Any()
    private val preparations=ArrayList<Preparation>()
    private var encodingBytes=0L
    private val inputs=IdentityHashMap<PrivateEditorInput,Preparation>()
    val binding:PrivateIoStoreBinding
    init{opening.attach(this);binding=opening.initialize(member,this)}
    companion object {
        fun open(member:PrivateIoMember,retain:(GateDraftOpening)->Unit):GateDraftStore=openOwned(member,GateDraftOpening(),retain)
        internal fun openOwned(member:PrivateIoMember,opening:GateDraftOpening,retain:(GateDraftOpening)->Unit):GateDraftStore {
            retain(opening) // BEFORE any FS/owner/list/constructor IO
            try{return GateDraftStore(member,opening)}catch(primary:Throwable){opening.failed(primary);throw primary}
        }
    }
    private fun name(id:DraftId)="draft-${id.value}.bin"
    override suspend fun ids():List<DraftId> = withContext(Dispatchers.IO){opening.operation{
        opening.names(member).filter{it.startsWith("draft-")&&it.endsWith(".bin")}.map{DraftId(it.removePrefix("draft-").removeSuffix(".bin"))}
    }}
    override suspend fun load(id:DraftId):DraftRecord?=withContext(Dispatchers.IO){opening.operation{
        val metadata=opening.probe(member,name(id))
        if(metadata is PrivateIoProbe.Missing)null else{
            require(metadata is PrivateIoProbe.Present&&metadata.type==PrivateIoNodeType.REGULAR&&metadata.mode and 0x3f==0)
            opening.file(member,name(id),PrivateIoFilePurpose.SNAPSHOT_READ){file->
                val size=file.size();require(size in 36..DraftPersistenceCodec.MAX_BYTES)
                val bytes=ByteArray(size.toInt());var offset=0
                while(offset<bytes.size){val n=file.read(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n>0);offset+=n}
                require(file.read(size,ByteArray(1))==-1)
                DraftPersistenceCodec.decode(bytes).also{require(it.id==id)}
            }
        }
    }}
    override suspend fun commit(record:DraftRecord){
        val bytes=DraftPersistenceCodec.encode(record) // own bounded values BEFORE dispatch
        withContext(Dispatchers.IO){opening.operation{
            opening.file(member,"pending-${UUID.randomUUID()}",PrivateIoFilePurpose.TEMP_NEW){file->
                var offset=0;while(offset<bytes.size){val n=file.write(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n>0);offset+=n}
                file.force();opening.replace(member,file,name(record.id))
            }
            opening.force(member)
        }}
    }
    internal suspend fun stageThrough(files:FileWorkspace,bytes:ByteArray,retain:(OwnedEditorInput)->Unit):PrivateEditorInput {
        require(bytes.size<=32*1024*1024)
        opening.begin()
        var reserved=false
        var frozen:ByteArray?=null
        try{
            // Both count and in-flight byte admission precede copying/hashing. Unknown
            // outcome rows never evict; wiping a local encoding buffer is not outcome retirement.
            val row=synchronized(monitor){
                check(preparations.size<64&&bytes.size.toLong()<=64L*1024*1024-encodingBytes)
                Preparation(UUID.randomUUID().toString(),bytes.size.toLong()).also{
                    preparations+=it;encodingBytes+=it.expected;reserved=true
                }
            }
            try{
                val owned=bytes.copyOf();frozen=owned
                val digest=Digest(ChecksumAlgorithm.SHA256,MessageDigest.getInstance("SHA-256").digest(owned).joinToString(""){"%02x".format(it)})
                retain(row) // outer actual wrapper BEFORE engine/producer effects
                val result=files.prepareManagedInput(owned){actual->check(row.actual==null);row.actual=actual}
                val cap=when(result){is Outcome.Success->result.value;is Outcome.Failed->throw IOException(result.failure.code.name)}
                check(cap.seal.sha256==digest.hex&&cap.seal.sizeBytes==row.expected&&row.actual?.ref==cap.seal.ref)
                val input=PrivateEditorInput(row.id,cap.seal.source.location,digest,row.expected)
                synchronized(monitor){row.capability=cap;row.input=input;inputs[input]=row}
                return input
            }catch(primary:Throwable){row.failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original managed preparation retained; no replay");throw primary}
        }finally{
            frozen?.fill(0)
            if(reserved)synchronized(monitor){encodingBytes-=bytes.size}
            opening.end()
        }
    }
    internal fun actualManagedInput(input:PrivateEditorInput):PreparedManagedInput?=synchronized(monitor){inputs[input]?.takeIf{it.input===input&&it.failure==null}?.capability}
    override fun inputPreparations():List<EditorInputSnapshot> = synchronized(monitor){preparations.map{it.snapshot()}}
    override suspend fun stage(bytes:ByteArray):PrivateEditorInput=throw IOException("Actual generation routing is required")
    override suspend fun validate(input:PrivateEditorInput):Unit=throw IOException("Original native validation requires current generation routing")
    override suspend fun release(input:PrivateEditorInput):Unit=throw IOException("Original managed disposition acknowledgement is required")
    override fun close(){if(opening.close() is Outcome.Failed)throw IOException("Actual draft owner remains held")}
}
