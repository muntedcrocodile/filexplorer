package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID

/** Negative descriptor-family exclusion, never output/admission/disposal authority. */
internal class ArchiveAdmissionModes {
    private val monitor=Any();private val legacy=IdentityHashMap<ArchiveAdmissions,ArchiveAdmissions>()
    private val native=IdentityHashMap<GateArchiveAdmissionOpening,GateArchiveAdmissionOpening>()
    fun legacy(actual:ArchiveAdmissions)=synchronized(monitor){if(native.isNotEmpty()||legacy.size>=64)false else{legacy[actual]=actual;true}}
    fun releaseLegacy(actual:ArchiveAdmissions)=synchronized(monitor){check(legacy.remove(actual)===actual)}
    fun native(actual:GateArchiveAdmissionOpening)=synchronized(monitor){if(legacy.isNotEmpty()||native.size>=8)false else{native[actual]=actual;true}}
    fun releaseNative(actual:GateArchiveAdmissionOpening)=synchronized(monitor){check(native.remove(actual)===actual)}
    companion object{val process=ArchiveAdmissionModes()}
}
data class GateArchiveAdmissionFacts(val id:String,val phase:String,val resources:Int,val uncertain:Int,val ownerRetained:Boolean,val hasFailure:Boolean)
class GateArchiveAdmissionOpening internal constructor(private val modes:ArchiveAdmissionModes=ArchiveAdmissionModes.process,
    private val closeFile:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()}) {
    private class Resource{var close:(()->Outcome<Unit>)?=null;var attempted=false;var uncertain=false}
    private val monitor=Any();private val serial=Any();private val rows=IdentityHashMap<Resource,Resource>()
    private var owner:PrivateIoFileOpening?=null;private var ownerFile:PrivateIoFile?=null
    private var store:GateArchiveAdmissions?=null;private var heldMode=false
    private var phase="CAPTURED";private var failure:Throwable?=null;private val id=UUID.randomUUID().toString()
    fun snapshot()=synchronized(monitor){GateArchiveAdmissionFacts(id,phase,rows.size,rows.values.count{it.uncertain},owner!=null,failure!=null)}
    internal fun enter(actual:GateArchiveAdmissions){
        synchronized(monitor){check(phase=="CAPTURED"&&store==null);phase="RESERVING";store=actual}
        check(modes.native(this)){"Original legacy archive owner remains held; no native allocation"}
        synchronized(monitor){heldMode=true;phase="OPENING"}
    }
    internal fun failed(original:Throwable)=synchronized(monitor){if(failure==null)failure=original;phase="HELD"}
    private fun reserve()=synchronized(monitor){check(phase in setOf("OPENING","OPEN")&&rows.size<16);Resource().also{rows[it]=it}}
    private fun settle(row:Resource){
        val close=synchronized(monitor){check(rows[row]===row&&!row.attempted);row.attempted=true;row.close}
        val result=try{close?.invoke()?:held()}catch(_:Throwable){held()}
        synchronized(monitor){if(result is Outcome.Success)rows.remove(row)else{row.uncertain=true;phase="HELD"}}
        if(result is Outcome.Failed)throw IOException("Actual archive admission resource remains held")
    }
    private fun <T> auxiliary(action:(Resource)->T):T {
        val row=reserve();var primary:Throwable?=null
        try{return action(row)}catch(original:Throwable){primary=original;throw original}
        finally{try{settle(row)}catch(error:Throwable){if(primary==null)throw error else primary.addSuppressed(error)}}
    }
    internal fun probe(member:PrivateIoMember,name:String)=auxiliary{row->member.probe(name){actual->synchronized(monitor){row.close=actual::close}}}
    internal fun names(member:PrivateIoMember)=auxiliary{row->member.listNames(4096){actual->synchronized(monitor){row.close=actual::close}}}
    internal fun file(member:PrivateIoMember,name:String,purpose:PrivateIoFilePurpose,action:(PrivateIoFile)->Unit)=auxiliary{row->
        val file=member.claimFile(name,purpose){actual->synchronized(monitor){row.close={closeFile(actual)}}};action(file)
    }
    internal fun force(member:PrivateIoMember)=auxiliary{row->member.forceDirectory{actual->synchronized(monitor){row.close={closeFile(actual)}}}}
    internal fun replace(member:PrivateIoMember,file:PrivateIoFile)=auxiliary{row->member.replace(file,"admissions.bin"){actual->synchronized(monitor){row.close={closeFile(actual)}}}}
    internal fun initialize(member:PrivateIoMember,actual:GateArchiveAdmissions):Pair<PrivateIoStoreBinding,Boolean>{
        val previous=probe(member,"admissions.owner")
        if(previous is PrivateIoProbe.Present)require(previous.type==PrivateIoNodeType.REGULAR&&previous.mode and 0x3f==0)
        val original=member.claimFile("admissions.owner",PrivateIoFilePurpose.OWNER_LOCK){captured->synchronized(monitor){check(owner==null);owner=captured}}
        synchronized(monitor){ownerFile=original}
        val used=original.size()>0
        original.write(0,byteArrayOf(1)).also{check(it==1)};original.force();force(member)
        synchronized(monitor){check(store===actual);phase="OPEN"}
        return member.bindStore(original,actual) to used
    }
    internal fun <T> operation(action:()->T):T=synchronized(serial){
        check(synchronized(monitor){phase=="OPEN"&&failure==null})
        try{action()}catch(original:Throwable){failed(original);throw original}
    }
    internal fun <T,R> preparedOperation(prepare:()->T,publish:(T)->R):R=synchronized(serial){
        check(synchronized(monitor){phase=="OPEN"&&failure==null})
        val candidate=prepare() // A definite pre-publication refusal is not an uncertain native effect.
        try{publish(candidate)}catch(original:Throwable){failed(original);throw original}
    }
    internal fun <T> inspectCurrent(action:()->T):T=synchronized(serial){
        check(synchronized(monitor){phase=="OPEN"&&failure==null});action()
    }
    fun close():Outcome<Unit> = synchronized(serial) closing@{
        val plan=synchronized(monitor){if(phase=="CLOSED")return@closing Outcome.Success(Unit);phase="CLOSING";rows.keys.toList()}
        for(row in plan)if(!row.attempted)try{settle(row)}catch(_:Throwable){}
        if(synchronized(monitor){rows.isNotEmpty()})return@closing held()
        val result=synchronized(monitor){owner}?.close()?:Outcome.Success(Unit)
        if(result is Outcome.Success){
            val release=synchronized(monitor){owner=null;ownerFile=null;phase="CLOSED";heldMode.also{heldMode=false}}
            if(release)modes.releaseNative(this)
        }else synchronized(monitor){phase="HELD"}
        result
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original native archive admission store held"))
}

/** Same v1/v2 metadata image, native original member/control owner only. Records
 * retain outcomes; they cannot adopt a cache path or authorize a private Copy. */
internal class GateArchiveAdmissions private constructor(private val member:PrivateIoMember,private val opening:GateArchiveAdmissionOpening):ArchiveAdmissionStore {
    @Volatile override var blocked=false;private set
    @Volatile override var poisoned=false;private set
    @Volatile override var records:List<ArchiveAdmission> = emptyList();private set
    private var closed=false
    val binding:PrivateIoStoreBinding
    init{
        opening.enter(this)
        val (issued,previous)=opening.initialize(member,this);binding=issued
        val unknown=opening.names(member).any{it.startsWith("archive-")||it.startsWith("admissions.pending-")}
        val present=opening.probe(member,"admissions.bin")
        if(present is PrivateIoProbe.Missing){check(!previous&&!unknown){"Missing archive state cannot reset"};write(emptyList())}
        else{
            require(present is PrivateIoProbe.Present&&present.type==PrivateIoNodeType.REGULAR&&present.mode and 0x3f==0)
            var image:ByteArray?=null
            opening.file(member,"admissions.bin",PrivateIoFilePurpose.SNAPSHOT_READ){file->
                val size=file.size();require(size in 36..ArchiveAdmissions.MAX.toLong())
                val bytes=ByteArray(size.toInt());var offset=0
                while(offset<bytes.size){val n=file.read(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n>0);offset+=n}
                require(file.read(size,ByteArray(1))==-1);image=bytes
            }
            records=own(ArchiveAdmissions.decode(checkNotNull(image)))
        }
        blocked=unknown||records.isNotEmpty()
    }
    companion object {
        fun open(member:PrivateIoMember,retain:(GateArchiveAdmissionOpening)->Unit)=openOwned(member,GateArchiveAdmissionOpening(),retain)
        internal fun openOwned(member:PrivateIoMember,opening:GateArchiveAdmissionOpening,retain:(GateArchiveAdmissionOpening)->Unit):GateArchiveAdmissions {
            retain(opening)
            try{return GateArchiveAdmissions(member,opening)}catch(primary:Throwable){opening.failed(primary);throw primary}
        }
    }
    private fun own(next:List<ArchiveAdmission>):List<ArchiveAdmission>{
        val result=ArrayList<ArchiveAdmission>();val iterator=next.iterator()
        while(iterator.hasNext()){
            require(result.size<32);val value=iterator.next()
            val request=value.request;val source=ownedApplicationList(request.sources,1);require(source.size==1)
            val binding=request.expectedDestinationDirectory?.let{it.copy(descendants=ownedApplicationList(it.descendants,256))}
            val full=ownedApplicationRequest(request.copy(sources=source,expectedDestinationDirectory=binding)) as OperationRequest.Copy
            val managed=value.managed?.let{facts->facts.copy(originalSource=StrictReadRequest(facts.originalSource,maxOf(1L,facts.sizeBytes)).owned().source)}
            result+=value.copy(request=full,managed=managed)
        }
        require(result.map{it.id}.toSet().size==result.size)
        return java.util.Collections.unmodifiableList(result)
    }
    private fun write(next:List<ArchiveAdmission>){
        val bytes=ArchiveAdmissions.encode(next)
        opening.file(member,"admissions.pending-${UUID.randomUUID()}",PrivateIoFilePurpose.TEMP_NEW){file->
            var offset=0;while(offset<bytes.size){val n=file.write(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n>0);offset+=n}
            file.force();opening.replace(member,file)
        }
        opening.force(member)
    }
    private var publication=0L
    private val removals=IdentityHashMap<ArchiveAdmissionRemoval,Boolean>()
    private fun invalidateReintroduced(){for(ack in removals.keys)if(records.any{it.id==ack.id})removals[ack]=false}
    override fun commit(next:List<ArchiveAdmission>){
        opening.operation{
            check(!closed&&!poisoned)
            val owned=own(next);ArchiveAdmissions.encode(owned) // serial bounded ownership before persistent effects
            try{write(owned);records=owned;publication=Math.addExact(publication,1L);invalidateReintroduced()}catch(primary:Throwable){blocked=true;poisoned=true;throw primary}
        }
    }
    private fun publish(owned:List<ArchiveAdmission>){
        try{write(owned);records=owned;publication=Math.addExact(publication,1L);invalidateReintroduced()}
        catch(primary:Throwable){blocked=true;poisoned=true;throw primary}
    }
    override fun upsert(record:ArchiveAdmission):ArchiveAdmission=opening.preparedOperation({
        check(!closed&&!poisoned)
        own(records.filter{it.id!=record.id}+record).also{ArchiveAdmissions.encode(it)}
    }){owned->publish(owned);records.single{it.id==record.id}}
    override fun removeExact(record:ArchiveAdmission):ArchiveAdmissionRemoval=opening.preparedOperation({
        check(!closed&&!poisoned&&records.any{it===record}){"Original current archive admission required"}
        check(removals.size<64){"Archive removal receipt custody is full"}
        val owned=own(records.filter{it!==record}).also{ArchiveAdmissions.encode(it)}
        val ack=ArchiveAdmissionRemoval.issue(this,record.id,Math.addExact(publication,1L))
        removals[ack]=false // Actual bounded receipt retained BEFORE persistent publication.
        owned to ack
    }){(owned,ack)->publish(owned);removals[ack]=true;ack}
    override fun recognizesRemoval(actual:ArchiveAdmissionRemoval)=opening.inspectCurrent{
        !closed&&!poisoned&&actual.issuedBy(this)&&removals[actual]==true&&records.none{it.id==actual.id}
    }
    override fun retireRemoval(actual:ArchiveAdmissionRemoval):Outcome<Unit> = opening.inspectCurrent{
        if(!recognizesRemoval(actual))Outcome.Failed(Failure(FailureCode.CHANGED,"Original applicable removal receipt required"))
        else{check(removals.remove(actual)==true);Outcome.Success(Unit)}
    }
    override fun close(){if(closed)return;if(opening.close() is Outcome.Failed)throw IOException("Original archive admission store remains held");closed=true}
}
