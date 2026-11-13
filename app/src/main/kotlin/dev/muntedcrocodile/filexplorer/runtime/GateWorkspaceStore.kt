package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.workspace.*
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID

/** Facts only, no path/channel or release/admission authority. */
data class GateWorkspaceOpeningSnapshot(val id:String,val phase:String,val retainedResources:Int,
    val uncertainResources:Int,val ownerRetained:Boolean,val failure:Failure?)

/** Actual partial store retained before any metadata/channel acquisition. Synchronous
 * operations run on the controller IO lane; inspection never waits for that lane. */
class GateWorkspaceOpening internal constructor(private val closeAux:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()}) {
    private val monitor=Any();private val serial=Any()
    private class Resource {var close:(()->Outcome<Unit>)?=null;var attempted=false;var uncertain=false}
    private val resources=IdentityHashMap<Resource,Resource>()
    private var owner:PrivateIoFileOpening?=null;private var ownerFile:PrivateIoFile?=null
    private var actual:GateWorkspaceStore?=null
    private var phase="OPENING";private var failure:Failure?=null
    private val id=UUID.randomUUID().toString()
    fun snapshot()=synchronized(monitor){GateWorkspaceOpeningSnapshot(id,phase,resources.size,
        resources.values.count{it.uncertain},owner!=null,failure)}
    internal fun attach(store:GateWorkspaceStore)=synchronized(monitor){check(actual==null&&phase=="OPENING");actual=store}
    private fun reserve():Resource=synchronized(monitor){
        check(phase in setOf("OPENING","OPEN")&&resources.size<16)
        Resource().also{resources[it]=it}
    }
    private fun settle(row:Resource){
        val close=synchronized(monitor){
            check(resources[row]===row&&!row.attempted);row.attempted=true
            row.close?:run{row.uncertain=true;throw IOException("Workspace acquisition remains held")}
        }
        val result=try{close()}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.IO,"Workspace resource close unconfirmed"))}
        synchronized(monitor){if(result is Outcome.Success)resources.remove(row)else{
            row.uncertain=true;phase="HELD";failure=Failure(FailureCode.IO,"Workspace resource close unconfirmed")
        }}
        if(result is Outcome.Failed)throw IOException("Actual workspace resource remains held")
    }
    private fun <T> auxiliary(action:(Resource)->T):T {
        val row=reserve();var primary:Throwable?=null
        try{return action(row)}catch(error:Throwable){primary=error;throw error}
        finally{try{settle(row)}catch(error:Throwable){
            if(primary==null)throw error else primary.addSuppressed(IOException("Actual workspace resource retained"))
        }}
    }
    internal fun probe(member:PrivateIoMember,name:String):PrivateIoProbe=auxiliary{row->
        member.probe(name){captured->synchronized(monitor){row.close=captured::close}}
    }
    internal fun <T> file(member:PrivateIoMember,name:String,purpose:PrivateIoFilePurpose,action:(PrivateIoFile)->T):T=auxiliary{row->
        val file=member.claimFile(name,purpose){captured->synchronized(monitor){row.close={closeAux(captured)}}}
        action(file)
    }
    internal fun force(member:PrivateIoMember)=auxiliary{row->member.forceDirectory{captured->synchronized(monitor){row.close={closeAux(captured)}}}}
    internal fun replace(member:PrivateIoMember,file:PrivateIoFile)=auxiliary{row->
        member.replace(file,"workspace.bin"){captured->synchronized(monitor){row.close={closeAux(captured)}}}
    }
    internal fun initialize(member:PrivateIoMember):Boolean=synchronized(serial){
        check(synchronized(monitor){phase=="OPENING"})
        val previous=probe(member,"owner.lock")
        if(previous is PrivateIoProbe.Present)require(previous.type==PrivateIoNodeType.REGULAR&&previous.mode and 0x3f==0)
        val primary=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){captured->synchronized(monitor){check(owner==null);owner=captured}}
        synchronized(monitor){ownerFile=primary}
        force(member)
        check(probe(member,"workspace.pending")==PrivateIoProbe.Missing){"Workspace pending record requires recovery"}
        synchronized(monitor){check(phase=="OPENING");phase="OPEN"}
        previous!=PrivateIoProbe.Missing
    }
    internal fun binding(member:PrivateIoMember,store:GateWorkspaceStore):PrivateIoStoreBinding {
        val file=synchronized(monitor){check(actual===store&&phase=="OPEN");checkNotNull(ownerFile)}
        return member.bindStore(file,store)
    }
    internal fun <T> operation(action:()->T):T=synchronized(serial){
        check(synchronized(monitor){phase=="OPEN"&&failure==null})
        try{action()}catch(primary:Throwable){poison();throw primary}
    }
    private fun poison()=synchronized(monitor){
        if(failure==null)failure=Failure(FailureCode.IO,"Workspace store operation failed; original owner retained")
        if(phase!="CLOSED")phase="HELD"
    }
    internal fun failed(primary:Throwable){
        poison()
        if(close() is Outcome.Failed)primary.addSuppressed(RetainedGateWorkspace(this))
    }
    /** Same native once-only owner ledger; known no-close dependency refusal is
     * drainable, unknown raw close remains sticky. No isClosed/no-op inference. */
    fun close():Outcome<Unit> = synchronized(serial) closing@{
        val plan=synchronized(monitor){if(phase=="CLOSED")return@closing Outcome.Success(Unit);phase="CLOSING";resources.keys.toList()}
        for(row in plan)if(!row.attempted)try{settle(row)}catch(_:Throwable){}
        if(synchronized(monitor){resources.isNotEmpty()}){poison();return@closing held()}
        val result=synchronized(monitor){owner}?.close()?:Outcome.Success(Unit)
        if(result is Outcome.Success)synchronized(monitor){owner=null;ownerFile=null;phase="CLOSED"}
        else poison()
        result
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.IO,"Original workspace opening/resources remain held"))
}
internal class RetainedGateWorkspace(val opening:GateWorkspaceOpening):IOException("Actual workspace owner retained")

/** SAME existing Workspace schema/checksum. All bytes and controls use SAME member;
 * no ordinary FileChannel or path fallback. Restored records remain powerless facts. */
internal class GateWorkspaceStore private constructor(private val member:PrivateIoMember,
    private val opening:GateWorkspaceOpening):WorkspaceStore {
    private val previouslyOwned:Boolean
    val binding:PrivateIoStoreBinding
    init{
        opening.attach(this)
        try{previouslyOwned=opening.initialize(member);binding=opening.binding(member,this)}
        catch(primary:Throwable){opening.failed(primary);throw primary}
    }
    companion object {
        fun open(member:PrivateIoMember,retain:(GateWorkspaceOpening)->Unit):GateWorkspaceStore {
            return openOwned(member,GateWorkspaceOpening(),retain)
        }
        internal fun openOwned(member:PrivateIoMember,opening:GateWorkspaceOpening,retain:(GateWorkspaceOpening)->Unit):GateWorkspaceStore {
            try{retain(opening);return GateWorkspaceStore(member,opening)}
            catch(primary:Throwable){opening.failed(primary);throw primary}
        }
    }
    override fun load():WorkspaceRecord?=opening.operation{
        val record=opening.probe(member,"workspace.bin")
        if(record==PrivateIoProbe.Missing){check(!previouslyOwned){"Committed workspace missing; explicit recovery required"};null}
        else{
            require(record is PrivateIoProbe.Present&&record.type==PrivateIoNodeType.REGULAR&&record.mode and 0x3f==0)
            require(record.size!=null&&record.size in 36..WorkspacePersistenceCodec.MAX_BYTES)
            opening.file(member,"workspace.bin",PrivateIoFilePurpose.SNAPSHOT_READ){file->
                val size=file.size();require(size in 36..WorkspacePersistenceCodec.MAX_BYTES)
                val bytes=ByteArray(size.toInt());var at=0
                while(at<bytes.size){val n=file.read(at.toLong(),bytes,at,minOf(32768,bytes.size-at));check(n>0);at+=n}
                require(file.read(size,ByteArray(1))==-1)
                WorkspacePersistenceCodec.decode(bytes)
            }
        }
    }
    override fun commit(record:WorkspaceRecord)=opening.operation{
        val bytes=WorkspacePersistenceCodec.encode(record)
        opening.file(member,"workspace.pending",PrivateIoFilePurpose.TEMP_NEW){file->
            var at=0;while(at<bytes.size){val n=file.write(at.toLong(),bytes,at,minOf(32768,bytes.size-at));check(n>0);at+=n}
            file.force();opening.replace(member,file)
        }
        opening.force(member)
    }
    override fun close(){if(opening.close() is Outcome.Failed)throw RetainedGateWorkspace(opening)}
}
