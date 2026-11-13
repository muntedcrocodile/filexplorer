// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

/** Actual captured opening; no FD, UI path, reset or caller-issued release proof. */
data class TerminalMemberStoreFacts(val id:Long,val phase:String,val resources:Int,
    val uncertainResources:Int,val ownerRetained:Boolean,val hasFailure:Boolean)
class TerminalMemberStoreOpening internal constructor(private val modes:TerminalStoreModes,
    private val closeFile:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()},
    private val closeOwner:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()}) {
    private class Row {var close:(()->Outcome<Unit>)?=null;var attempted=false;var unknown=false}
    private val monitor=Any();private val serial=Any();private val rows=IdentityHashMap<Row,Row>()
    private val id=ids.incrementAndGet();private var phase="CAPTURED";private var mode=false
    private var store:Any?=null;private var primary:Throwable?=null
    private var owner:PrivateIoFileOpening?=null;private var ownerFile:PrivateIoFile?=null
    private var ownerAttempted=false
    fun snapshot()=synchronized(monitor){TerminalMemberStoreFacts(id,phase,rows.size,rows.values.count{it.unknown},owner!=null,primary!=null)}
    internal fun enter(actual:Any){
        synchronized(monitor){check(phase=="CAPTURED"&&store==null);store=actual;phase="RESERVING"}
        modes.native(this)
        synchronized(monitor){mode=true;phase="OPENING"}
    }
    internal fun failed(original:Throwable)=synchronized(monitor){if(primary==null)primary=original;phase="HELD"}
    internal fun published()=synchronized(monitor){check(phase=="OPENING"&&primary==null);phase="OPEN"}
    internal fun usable()=synchronized(monitor){phase=="OPEN"&&primary==null}
    internal fun <T> operation(action:()->T):T=synchronized(serial){
        check(usable()){"Original terminal metadata unavailable"}
        try{action()}catch(primary:Throwable){failed(primary);throw primary}
    }
    private fun reserve()=synchronized(monitor){check(phase in setOf("OPENING","OPEN")&&rows.size<16);Row().also{rows[it]=it}}
    private fun settle(row:Row){
        val close=synchronized(monitor){check(rows[row]===row&&!row.attempted);row.attempted=true;row.close}
        val result=try{close?.invoke()?:held()}catch(_:Throwable){held()}
        synchronized(monitor){if(result is Outcome.Success)rows.remove(row)else{row.unknown=true;phase="HELD"}}
        if(result is Outcome.Failed)throw IOException("Actual terminal auxiliary resource remains held")
    }
    private fun <T> auxiliary(action:(Row)->T):T {
        val row=reserve();var original:Throwable?=null
        try{return action(row)}catch(primary:Throwable){original=primary;failed(primary);throw primary}
        finally{try{settle(row)}catch(close:Throwable){if(original==null){failed(close);throw close}else original.addSuppressed(close)}}
    }
    internal fun asset(open:()->java.io.InputStream):ByteArray = auxiliary{row->
        val stream=open()
        synchronized(monitor){row.close={stream.close();Outcome.Success(Unit)}}
        val out=java.io.ByteArrayOutputStream(8193);val buffer=ByteArray(8193)
        while(true){
            val n=stream.read(buffer,0,buffer.size)
            if(n == -1)break
            check(n in 1..buffer.size&&out.size()+n<=8192){"Selected asset bounded progress required"}
            out.write(buffer,0,n)
        };out.toByteArray()
    }
    internal fun probe(member:PrivateIoMember,name:String)=auxiliary{row->member.probe(name){actual->synchronized(monitor){row.close=actual::close}}}
    internal fun names(member:PrivateIoMember,max:Int=4096)=auxiliary{row->member.listNames(max){actual->synchronized(monitor){row.close=actual::close}}}
    internal fun child(parent:PrivateIoMember,name:String,create:Boolean):PrivateIoMember=parent.child(name,create){} // original gate retains actual metadata member before FS
    internal fun owner(member:PrivateIoMember,name:String,actualStore:Any):PrivateIoStoreBinding {
        val old=probe(member,name);if(old is PrivateIoProbe.Present)privateFile(old)
        val actual=member.claimFile(name,PrivateIoFilePurpose.OWNER_LOCK){captured->synchronized(monitor){check(owner==null);owner=captured}}
        synchronized(monitor){ownerFile=actual;check(store===actualStore)}
        return member.bindStore(actual,actualStore)
    }
    internal fun <T> file(member:PrivateIoMember,name:String,purpose:PrivateIoFilePurpose,action:(PrivateIoFile)->T):T=auxiliary{row->
        val actual=member.claimFile(name,purpose){captured->synchronized(monitor){row.close={closeFile(captured)}}};action(actual)
    }
    internal fun force(member:PrivateIoMember)=auxiliary{row->member.forceDirectory{actual->synchronized(monitor){row.close={closeFile(actual)}}}}
    internal fun replace(member:PrivateIoMember,source:PrivateIoFile,name:String)=auxiliary{row->member.replace(source,name){actual->synchronized(monitor){row.close={closeFile(actual)}}}}
    private fun privateFile(meta:PrivateIoProbe.Present){require(meta.type==PrivateIoNodeType.REGULAR&&meta.mode and 0x1ff==0x180)}
    internal fun read(member:PrivateIoMember,name:String,max:Int):ByteArray {
        val meta=probe(member,name);check(meta is PrivateIoProbe.Present);privateFile(meta)
        return file(member,name,PrivateIoFilePurpose.SNAPSHOT_READ){actual->
            val size=actual.size();check(size in 0..max.toLong());val bytes=ByteArray(size.toInt());var at=0
            while(at<bytes.size){val count=actual.read(at.toLong(),bytes,at,minOf(32768,bytes.size-at));check(count>0);at+=count}
            check(actual.read(size,ByteArray(1))==-1);bytes
        }
    }
    internal fun write(member:PrivateIoMember,temp:String,target:String,bytes:ByteArray){
        file(member,temp,PrivateIoFilePurpose.TEMP_NEW){actual->
            var at=0;while(at<bytes.size){val count=actual.write(at.toLong(),bytes,at,minOf(32768,bytes.size-at));check(count>0);at+=count}
            actual.force();replace(member,actual,target)
        };force(member)
    }
    /** Only the original store's policy may admit closure. Uncertainty is sticky;
     * aux resources precede primary, no retry/no-op/isClosed upgrade. */
    internal fun closeResources():Outcome<Unit> = synchronized(serial) closing@{
        val plan=synchronized(monitor){
            if(phase=="CLOSED")return@closing Outcome.Success(Unit)
            if(phase=="CAPTURED"&&!mode&&store==null){phase="CLOSED";return@closing Outcome.Success(Unit)}
            phase="CLOSING";rows.keys.toList()
        }
        for(row in plan)if(!row.attempted)try{settle(row)}catch(_:Throwable){}
        if(synchronized(monitor){rows.isNotEmpty().also{if(it)phase="HELD"}})return@closing held()
        val actual=synchronized(monitor){
            if(ownerAttempted){phase="HELD";return@closing held()}
            ownerAttempted=true;owner
        }
        val result=try{actual?.let(closeOwner)?:if(synchronized(monitor){primary==null})Outcome.Success(Unit)else held()}catch(_:Throwable){held()}
        if(result is Outcome.Failed){synchronized(monitor){phase="HELD"};return@closing result}
        val release=synchronized(monitor){owner=null;ownerFile=null;phase="CLOSED";mode.also{mode=false}}
        if(release)modes.releaseNative(this)
        Outcome.Success(Unit)
    }
    /** Only a genuinely untouched captured opening can release through this API.
     * Published store closure is invoked by its actual actor, never a public fact. */
    suspend fun closeAndJoin():Outcome<Unit> = withContext(Dispatchers.IO){
        if(synchronized(monitor){phase=="CAPTURED"&&store==null&&!mode})closeResources()else held()
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original terminal metadata resources remain held"))
    companion object{private val ids=AtomicLong()}
}
