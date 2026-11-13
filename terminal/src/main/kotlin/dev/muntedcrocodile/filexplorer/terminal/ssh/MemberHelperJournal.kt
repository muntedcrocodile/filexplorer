// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.io.IOException
import java.util.IdentityHashMap
import java.util.Collections

/** Actual native member resources. No path, raw FD or release/reset capability in facts. */
data class HelperMemberJournalFacts(val identity:Long,val phase:String,val retainedResources:Int,val uncertainResources:Int,val ownerRetained:Boolean,val hasPrimaryFailure:Boolean,val published:Boolean)
class HelperMemberJournalOpening internal constructor(private val modes:HelperJournalModeClaims,
    private val closeFile:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()}) {
    private val identity=identities.updateAndGet{check(it<Long.MAX_VALUE);it+1}
    internal companion object{private val identities=java.util.concurrent.atomic.AtomicLong()}
    private class Resource {var close:(()->Outcome<Unit>)?=null;var attempted=false;var unknown=false}
    private val monitor=Any()
    private val resources=IdentityHashMap<Resource,Resource>()
    private var owner:PrivateIoFileOpening?=null
    private var ownerFile:PrivateIoFile?=null
    private var journal:MemberHelperJournal?=null
    private var directory:PrivateIoMember?=null
    private var phase="CAPTURED"
    private var everPublished=false
    private var mode=false
    private var primary:Throwable?=null
    internal fun hasFailure()=synchronized(monitor){primary!=null}
    fun snapshot()=synchronized(monitor){HelperMemberJournalFacts(identity,phase,resources.size,resources.values.count{it.unknown},owner!=null,primary!=null,everPublished)}
    internal fun reserveMode():Boolean {
        synchronized(monitor){if(mode||phase!="CAPTURED")return false;phase="RESERVING"}
        if(!modes.reserveMember(this)){synchronized(monitor){phase="CAPTURED"};return false}
        synchronized(monitor){check(!mode&&phase=="RESERVING");mode=true;phase="OPENING"};return true
    }
    internal fun attach(actual:MemberHelperJournal)=synchronized(monitor){check(journal==null&&phase=="OPENING");journal=actual}
    internal fun failed(original:Throwable)=synchronized(monitor){if(primary==null)primary=original;phase="HELD"}
    internal fun published()=synchronized(monitor){check(phase=="OPENING");everPublished=true;phase="OPEN"}
    private fun reserve()=synchronized(monitor){check(phase in setOf("OPENING","OPEN")&&resources.size<16);Resource().also{resources[it]=it}}
    private fun settle(row:Resource){
        val action=synchronized(monitor){check(resources[row]===row&&!row.attempted);row.attempted=true;row.close}
        val result=try{action?.invoke()?:held()}catch(_:Throwable){held()}
        synchronized(monitor){if(result is Outcome.Success)resources.remove(row)else{row.unknown=true;phase="HELD"}}
        if(result is Outcome.Failed)throw IOException("Actual helper auxiliary resource remains held")
    }
    private fun <T> auxiliary(action:(Resource)->T):T {
        val row=reserve();var original:Throwable?=null
        try{return action(row)}catch(error:Throwable){original=error;failed(error);throw error}
        finally{try{settle(row)}catch(error:Throwable){if(original==null)throw error else original.addSuppressed(error)}}
    }
    internal fun probe(member:PrivateIoMember,name:String)=auxiliary{row->member.probe(name){actual->synchronized(monitor){row.close=actual::close}}}
    internal fun child(parent:PrivateIoMember,create:Boolean):PrivateIoMember = parent.child("terminal-ssh-owner",create){actual->synchronized(monitor){directory=actual}}
    internal fun owner(parent:PrivateIoMember):PrivateIoFile {
        val actual=parent.claimFile("terminal-ssh-owner.lock",PrivateIoFilePurpose.OWNER_LOCK){captured->synchronized(monitor){check(owner==null);owner=captured}}
        synchronized(monitor){ownerFile=actual};return actual
    }
    internal fun <T> file(member:PrivateIoMember,name:String,purpose:PrivateIoFilePurpose,action:(PrivateIoFile)->T):T=auxiliary{row->
        val actual=member.claimFile(name,purpose){captured->synchronized(monitor){row.close={closeFile(captured)}}};action(actual)
    }
    internal fun force(member:PrivateIoMember)=auxiliary{row->member.forceDirectory{actual->synchronized(monitor){row.close={closeFile(actual)}}}}
    internal fun replace(member:PrivateIoMember,source:PrivateIoFile,name:String)=auxiliary{row->member.replace(source,name){actual->synchronized(monitor){row.close={closeFile(actual)}}}}
    /** Only journal policy calls this after no retained source/outcome/reference remains.
     * The SAME actual native primary owns its close-once/busy distinction; no raw retry. */
    internal fun closeResources():Boolean {
        val plan=synchronized(monitor){if(phase=="CLOSED")return true;phase="CLOSING";resources.keys.toList()}
        for(row in plan)if(!row.attempted)try{settle(row)}catch(_:Throwable){}
        if(synchronized(monitor){resources.isNotEmpty()})return false
        val result=synchronized(monitor){owner}?.close()?:Outcome.Success(Unit)
        if(result is Outcome.Failed){synchronized(monitor){phase="HELD"};return false}
        val release=synchronized(monitor){owner=null;ownerFile=null;phase="CLOSED";mode.also{mode=false}}
        if(release)modes.releaseMember(this)
        return true
    }
    suspend fun closeAndJoin():HelperShutdownDisposition=withContext(Dispatchers.IO){
        val actual=synchronized(monitor){journal}
        if(actual!=null){if(actual.closeLocalLock()==HelperJournalCloseResult.ReleasedLocalLock)HelperShutdownDisposition.ReleasedLocalReferences else HelperShutdownDisposition.HeldUnknown}
        else if(synchronized(monitor){
            if(phase=="CLOSED")true
            else if(phase=="CAPTURED"&&!mode&&resources.isEmpty()&&owner==null){phase="CLOSED";true}else false
        })HelperShutdownDisposition.ReleasedLocalReferences
        else HelperShutdownDisposition.HeldUnknown
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original helper resource remains held"))
}

/** Same v1 metadata/anchor, Native member IO only. It supplies no mapped lease,
 * custodian continuity, remote exit or recovery authority. */
internal class MemberHelperJournal private constructor(private val parent:PrivateIoMember,
    private val opening:HelperMemberJournalOpening):HelperJournalStore {
    private val serial=Any()
    private var records:Map<String,HelperJournalRecord> = emptyMap()
    private var revision=0L
    @Volatile private var poisoned=false
    @Volatile private var closed=false
    @Volatile private var stopping=false
    private val directory:PrivateIoMember
    val binding:PrivateIoStoreBinding
    init {
        opening.attach(this)
        val previous=opening.probe(parent,"terminal-ssh-owner.lock");if(previous is PrivateIoProbe.Present)privateFile(previous)
        val owner=opening.owner(parent)
        binding=parent.bindStore(owner,this)
        check(opening.probe(parent,"terminal-ssh-owner.anchor.next") is PrivateIoProbe.Missing)
        val anchor=opening.probe(parent,"terminal-ssh-owner.anchor")
        val child=opening.probe(parent,"terminal-ssh-owner")
        if(anchor is PrivateIoProbe.Missing&&child is PrivateIoProbe.Missing){
            write(parent,"terminal-ssh-owner.anchor.next","terminal-ssh-owner.anchor","INITIALIZING\n".toByteArray())
            directory=opening.child(parent,true);opening.force(parent)
            writeState(emptyMap(),0)
            write(parent,"terminal-ssh-owner.anchor.next","terminal-ssh-owner.anchor","READY1\n".toByteArray())
        }else{
            require(anchor is PrivateIoProbe.Present&&child is PrivateIoProbe.Present&&child.type==PrivateIoNodeType.DIRECTORY&&child.mode and 0x1ff==0x1c0)
            privateFile(anchor)
            directory=opening.child(parent,false)
            require(read(parent,"terminal-ssh-owner.anchor",7).contentEquals("READY1\n".toByteArray()))
            check(opening.probe(directory,"state-v1.next") is PrivateIoProbe.Missing)
            val image=HelperJournalImageCodec.decode(read(directory,"state-v1.bin",HelperJournalImageCodec.MAX_BYTES))
            revision=image.revision;records=image.records
        }
        opening.published()
    }
    companion object {
        fun open(parent:PrivateIoMember,retain:(HelperMemberJournalOpening)->Unit):MemberHelperJournal =
            openOwned(parent,HelperMemberJournalOpening(HelperJournalModeClaims.process),retain)
        internal fun openOwned(parent:PrivateIoMember,opening:HelperMemberJournalOpening,retain:(HelperMemberJournalOpening)->Unit):MemberHelperJournal {
            retain(opening) // actual partial owner BEFORE mode/FS acquisition
            if(!opening.reserveMode())throw IOException("Original legacy helper journal mode remains held; no native allocation")
            try{return MemberHelperJournal(parent,opening)}catch(primary:Throwable){opening.failed(primary);throw primary}
        }
        private fun privateFile(metadata:PrivateIoProbe.Present){require(metadata.type==PrivateIoNodeType.REGULAR&&metadata.mode and 0x1ff==0x180)}
    }
    private fun read(member:PrivateIoMember,name:String,max:Int):ByteArray {
        val metadata=opening.probe(member,name);require(metadata is PrivateIoProbe.Present);privateFile(metadata)
        return opening.file(member,name,PrivateIoFilePurpose.SNAPSHOT_READ){file->
            val size=file.size();require(size in 0..max.toLong());val bytes=ByteArray(size.toInt());var offset=0
            while(offset<bytes.size){val n=file.read(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n>0);offset+=n}
            require(file.read(size,ByteArray(1))==-1);bytes
        }
    }
    private fun write(member:PrivateIoMember,temp:String,target:String,bytes:ByteArray){
        opening.file(member,temp,PrivateIoFilePurpose.TEMP_NEW){file->
            var offset=0;while(offset<bytes.size){val n=file.write(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n>0);offset+=n}
            file.force();opening.replace(member,file,target)
        }
        opening.force(member)
    }
    private fun writeState(value:Map<String,HelperJournalRecord>,revision:Long)=write(directory,"state-v1.next","state-v1.bin",HelperJournalImageCodec.encode(value,revision))
    override fun snapshot()=synchronized(serial){HelperRecoverySnapshot(revision,Collections.unmodifiableList(records.values.toList()),poisoned)}
    override fun allowsNewControl()=!poisoned&&!closed&&!stopping&&!opening.hasFailure()
    override fun transact(expectedRevision:Long,record:HelperJournalRecord):HelperPersistResult {
        val owned=try{HelperJournalRecords.freeze(record)}catch(_:Exception){return HelperPersistResult.RefusedNoWrite("Invalid helper metadata")}
        return synchronized(serial){
            if(!allowsNewControl())return@synchronized HelperPersistResult.Uncertain(revision)
            if(expectedRevision!=revision)return@synchronized HelperPersistResult.RefusedNoWrite("Helper local revision changed")
            if(revision==Long.MAX_VALUE)return@synchronized HelperPersistResult.RefusedNoWrite("Helper revision exhausted")
            val candidate=try{
                require(owned.key in records||records.size<HelperJournalImageCodec.MAX_RECORDS)
                LinkedHashMap(records).also{it[owned.key]=HelperJournalRecords.advance(records[owned.key],owned);HelperJournalImageCodec.encode(it,revision+1)}
            }catch(_:Exception){return@synchronized HelperPersistResult.RefusedNoWrite("Invalid helper transition/bounds")}
            try{writeState(candidate,revision+1);records=candidate;revision++;HelperPersistResult.Committed(revision)}
            catch(primary:Throwable){opening.failed(primary);poisoned=true;HelperPersistResult.Uncertain(revision)}
        }
    }
    override fun persist(record:NamespaceJournalRecord):Outcome<Unit> = synchronized(serial){
        val old=records["namespace:${record.id}"] as? HelperJournalRecord.Namespace
        when(transact(revision,HelperJournalRecords.namespace(old,record))){
            is HelperPersistResult.Committed->Outcome.Success(Unit)
            is HelperPersistResult.RefusedNoWrite->Outcome.Failed(Failure(FailureCode.IO,"Helper metadata refused"))
            is HelperPersistResult.Uncertain->Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original helper journal remains held"))
        }
    }
    override fun closeLocalLock():HelperJournalCloseResult=synchronized(serial){
        if(closed)return@synchronized HelperJournalCloseResult.ReleasedLocalLock
        if(poisoned||opening.hasFailure()||records.values.any(HelperJournalImageCodec::holds))return@synchronized HelperJournalCloseResult.Held
        stopping=true
        if(opening.closeResources()){closed=true;HelperJournalCloseResult.ReleasedLocalLock}else HelperJournalCloseResult.Held
    }
}
