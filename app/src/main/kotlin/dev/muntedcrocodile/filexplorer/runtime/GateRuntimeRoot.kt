package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.io.IOException
import java.util.IdentityHashMap

/** Actual private channels only. Does not claim a graph seal or generic-read authority.
 * This object is attached to the original opening before any member operation. */
internal class GateRuntimeRootResources(private val member:PrivateIoMember,private val parent:PrivateIoMember) {
    private class Resource {var close:(()->Outcome<Unit>)?=null;var attempted=false;var uncertain=false}
    private val monitor=Any();private val closing=Any()
    private val resources=IdentityHashMap<Resource,Resource>()
    private var owner:PrivateIoFileOpening?=null
    private var ownerFile:PrivateIoFile?=null
    private var state=RuntimeRootOpeningState.OPENING
    private var exclusion=RuntimeRootExclusion.NOT_ACQUIRED
    private var failure:Failure?=null
    private var reservations=0
    private var pendingChild=false
    internal val directories=linkedMapOf<String,PrivateIoMember>()
    fun snapshot(id:String)=synchronized(monitor){RuntimeRootOpeningSnapshot(id,state,resources.size,
        resources.values.count{it.uncertain}+(if(pendingChild)1 else 0),owner!=null,exclusion,failure)}
    private fun acquireResource():Resource=synchronized(monitor){
        check(state in setOf(RuntimeRootOpeningState.OPENING,RuntimeRootOpeningState.OPEN)&&resources.size<16)
        Resource().also{resources[it]=it;reservations++}
    }
    private fun closeResource(row:Resource){
        val close=synchronized(monitor){
            if(resources[row]!==row)return
            check(!row.attempted);row.attempted=true
            row.close?:run{row.uncertain=true;throw IOException("Private root acquisition remains unknown")}
        }
        val outcome=try{close()}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.IO,"Private root resource close unconfirmed"))}
        synchronized(monitor){
            if(outcome is Outcome.Success){resources.remove(row);reservations--}
            else{row.uncertain=true;state=RuntimeRootOpeningState.CLOSE_FAILED;failure=Failure(FailureCode.IO,"Private root auxiliary retained")}
        }
        if(outcome is Outcome.Failed)throw IOException("Private root auxiliary close unconfirmed")
    }
    private fun <T> auxiliary(action:(Resource)->T):T {
        val row=acquireResource();var primary:Throwable?=null
        try{return action(row)}catch(error:Throwable){primary=error;throw error}
        finally{
            try{closeResource(row)}catch(error:Throwable){
                if(primary==null)throw error else primary.addSuppressed(IOException("Actual private root auxiliary retained"))
            }
        }
    }
    fun probe(name:String):PrivateIoProbe=auxiliary{row->member.probe(name){actual->synchronized(monitor){row.close=actual::close}}}
    private fun forceDirectory(selected:PrivateIoMember=member)=auxiliary{row->selected.forceDirectory{actual->synchronized(monitor){row.close=actual::close}}}
    private fun <T> file(name:String,purpose:PrivateIoFilePurpose,action:(PrivateIoFile)->T):T=auxiliary{row->
        val actual=member.claimFile(name,purpose){captured->synchronized(monitor){row.close=captured::close}}
        action(actual)
    }
    private fun child(name:String,create:Boolean=false){
        synchronized(monitor){pendingChild=true}
        member.child(name,create){actual->directories[name]=actual}
        synchronized(monitor){pendingChild=false}
    }
    fun initialize(fresh:Boolean,names:List<String>) {
        val existing=probe("runtime.owner")
        require(existing==PrivateIoProbe.Missing||existing is PrivateIoProbe.Present&&existing.type==PrivateIoNodeType.REGULAR&&existing.mode and 0x3f==0)
        val primary=member.claimFile("runtime.owner",PrivateIoFilePurpose.OWNER_LOCK){actual->synchronized(monitor){
            check(owner==null);owner=actual;exclusion=RuntimeRootExclusion.UNKNOWN
        }}
        synchronized(monitor){ownerFile=primary;exclusion=RuntimeRootExclusion.HELD}
        val content="FileXplorer private runtime v1\n".toByteArray(Charsets.UTF_8)
        if(fresh){
            require(existing==PrivateIoProbe.Missing)
            names.forEach{name->child(name,true)}
            file("layout-v1",PrivateIoFilePurpose.TEMP_NEW){actual->
                var at=0;while(at<content.size){val n=actual.write(at.toLong(),content,at,content.size-at);check(n>0);at+=n};actual.force()
            }
            forceDirectory();forceDirectory(parent)
        }else{
            val marker=probe("layout-v1")
            require(marker is PrivateIoProbe.Present&&marker.type==PrivateIoNodeType.REGULAR&&marker.size==content.size.toLong()&&marker.mode and 0x3f==0)
            file("layout-v1",PrivateIoFilePurpose.SNAPSHOT_READ){actual->
                require(actual.size()==content.size.toLong());val bytes=ByteArray(content.size);var at=0
                while(at<bytes.size){val n=actual.read(at.toLong(),bytes,at,bytes.size-at);check(n>0);at+=n}
                require(actual.read(at.toLong(),ByteArray(1))==-1&&bytes.contentEquals(content))
            }
            names.forEach{name->child(name)}
        }
        synchronized(monitor){check(state==RuntimeRootOpeningState.OPENING&&resources.isEmpty()&&reservations==0);state=RuntimeRootOpeningState.OPEN}
    }
    fun bind(actual:PrivateRuntimeRoot):PrivateIoStoreBinding=member.bindStore(checkNotNull(ownerFile),actual)
    fun close()=synchronized(closing){
        if(synchronized(monitor){state==RuntimeRootOpeningState.CLOSED})return@synchronized
        val plan=synchronized(monitor){state=RuntimeRootOpeningState.CLOSING;resources.keys.toList()}
        // Never deliberately attempt exclusion while auxiliary custody remains uncertain.
        for(row in plan){if(!row.attempted)try{closeResource(row)}catch(_:Throwable){}}
        if(synchronized(monitor){resources.isNotEmpty()||reservations!=0||pendingChild}){
            synchronized(monitor){state=RuntimeRootOpeningState.CLOSE_FAILED;failure=Failure(FailureCode.IO,"Private root auxiliary remains retained")};throw IOException("Private root auxiliary remains retained")
        }
        val actual=synchronized(monitor){owner}
        val result=actual?.close()?:Outcome.Success(Unit)
        synchronized(monitor){
            if(result is Outcome.Success){owner=null;ownerFile=null;exclusion=RuntimeRootExclusion.RELEASED;state=RuntimeRootOpeningState.CLOSED}
            else{state=RuntimeRootOpeningState.CLOSE_FAILED;exclusion=RuntimeRootExclusion.UNKNOWN;failure=Failure(FailureCode.IO,"Private root owner close unconfirmed")}
        }
        if(result is Outcome.Failed)throw IOException("Private root owner remains held; no kernel-lock claim")
    }
}
