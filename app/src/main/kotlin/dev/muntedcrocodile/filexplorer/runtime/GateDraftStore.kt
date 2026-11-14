package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.jobs.DurableJobEngine
import dev.muntedcrocodile.filexplorer.jobs.ManagedInputRetirement
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.*
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID
import java.security.MessageDigest

/** Private facts; no pathname/FD/lease/input admission is exposed. */
data class GateDraftOpeningSnapshot(val id:String,val phase:String,val resources:Int,val uncertain:Int,val ownerRetained:Boolean,val activeOperations:Int)
class GateDraftOpening internal constructor(private val closeFile:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()}) {
    private class Resource{var close:(()->Outcome<Unit>)?=null;var attempted=false;var unknown=false}
    private val monitor=Any();private val serial=Any()
    private val rows=IdentityHashMap<Resource,Resource>()
    private var primary:PrivateIoFileOpening?=null
    private var owner:PrivateIoFile?=null
    private var store:GateDraftStore?=null
    private var issuedBinding:PrivateIoStoreBinding?=null
    @Volatile private var phase="OPENING"
    private var operations=0
    private var primaryFailure:Throwable?=null
    private val id=UUID.randomUUID().toString()
    internal fun allowsNewControl()=phase=="OPEN"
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
    internal suspend fun <T> retainedFile(member:PrivateIoMember,name:String,retain:(PrivateIoFileOpening,PrivateIoFile?)->Unit,
        action:suspend(PrivateIoFile)->T):T {
        val row=reserve();var primary:Throwable?=null
        try{
            var captured:PrivateIoFileOpening?=null
            val file=member.claimFile(name,PrivateIoFilePurpose.SNAPSHOT_READ){actual->
                synchronized(monitor){captured=actual;row.close={closeFile(actual)}};retain(actual,null)
            }
            retain(checkNotNull(captured),file);return action(file)
        }catch(error:Throwable){primary=error;throw error}
        finally{try{settle(row)}catch(error:Throwable){if(primary==null)throw error else primary.addSuppressed(error)}}
    }
    internal suspend fun removeMetadata(member:PrivateIoMember,file:PrivateIoFile,retain:(PrivateMetadataDisposition)->Unit):Outcome<Unit> {
        val row=reserve();var primary:Throwable?=null
        try{
            return member.removeMetadata(file){actual->
                synchronized(monitor){row.close={file.verifyMetadataDisposition(actual)}}
                retain(actual) // No opening/registry monitor held across the private capture.
            }
        }catch(error:Throwable){primary=error;throw error}
        finally{try{settle(row)}catch(error:Throwable){if(primary==null)throw error else primary.addSuppressed(error)}}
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
            check(name.endsWith(".bin")){"Draft custody requires explicit migration/recovery"}
            when{
                name.startsWith("draft-")->DraftId(name.removePrefix("draft-").removeSuffix(".bin"))
                name.startsWith("input-authority-")->UUID.fromString(name.removePrefix("input-authority-").removeSuffix(".bin"))
                else->error("Draft custody requires explicit migration/recovery")
            }
        }
        synchronized(monitor){check(store===actual);phase="OPEN"}
        member.bindStore(checkNotNull(owner),actual).also{synchronized(monitor){issuedBinding=it}}
    }
    internal fun validateBinding(actual:GateDraftStore,token:PrivateIoStoreBinding){
        val original=synchronized(monitor){check(store===actual&&issuedBinding===token&&phase=="OPEN");checkNotNull(owner)}
        original.size() // actual retained native owner fstat, outside registry monitor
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
internal class GateDraftStore private constructor(private val member:PrivateIoMember,private val opening:GateDraftOpening,private val reservationHooks:GateReservationHooks):DraftStore {
    private class Preparation(val id:String,val expected:Long):OwnedEditorInput {
        @Volatile var actual:ManagedInputPreparation?=null
        @Volatile var input:PrivateEditorInput?=null
        @Volatile var capability:PreparedManagedInput?=null
        @Volatile var failure:Failure?=null
        @Volatile var deliveryFailure:Failure?=null
        @Volatile var expectedDigest:Digest?=null
        @Volatile var staging=true
        var recovering=false
        @Volatile var validationUncertain=false
        @Volatile var retirement:ManagedInputRetirement?=null
        @Volatile var explicitOpening:GateInputOpening?=null
        override fun snapshot()=EditorInputSnapshot(id,when{failure!=null->EditorInputPhase.ATTENTION;input!=null->EditorInputPhase.SEALED;else->EditorInputPhase.PREPARING},expected,input,false,failure)
    }
    private val monitor=Any()
    private val preparations=ArrayList<Preparation>()
    private val reservationIssuer=Any()
    private val reservedOpenings=IdentityHashMap<GateInputOpening,Preparation>()
    private var reservationSlots=0

    private class CommittedInput(val generation:Long,val bytes:ByteArray,val input:PrivateEditorInput,val capability:PreparedManagedInput)
    private val committedInputs=linkedMapOf<DraftId,CommittedInput>()
    private val committedGenerations=linkedMapOf<DraftId,Long>()
    private var nextCommitGeneration=0L
    private var committedInputBytes=0L
    private val commitSerial=kotlinx.coroutines.sync.Mutex()
    private val authorities=linkedMapOf<String,EditorInputAuthority>()
    private val recovered=linkedMapOf<String,EditorInputAuthority>()
    private var encodingBytes=0L
    private val inputs=IdentityHashMap<PrivateEditorInput,Preparation>()
    // Reference equality is positive capability correlation; ref equality is ONLY
    // a negative retention guard for any actually committed copied-input record.
    private val committedReferences=linkedMapOf<DraftId,ManagedInputRef?>()
    private val uninspectedDrafts=linkedSetOf<DraftId>()
    private class MetadataRemoval(val row:Preparation,val authority:EditorInputAuthority,val bytes:ByteArray){
        var opening:PrivateIoFileOpening?=null;var file:PrivateIoFile?=null
        var disposition:PrivateMetadataDisposition?=null;var failure:Throwable?=null
    }
    private val removals=IdentityHashMap<Preparation,MetadataRemoval>()
    private var retirementIssuer:DurableJobEngine?=null
    internal fun bindRetirementIssuer(actual:DurableJobEngine)=synchronized(monitor){
        check(opening.allowsNewControl())
        val original=retirementIssuer
        if(original==null){check(preparations.isEmpty());retirementIssuer=actual}else check(original===actual)
    }
    val binding:PrivateIoStoreBinding
    init{
        opening.attach(this);binding=opening.initialize(member,this)
        for(name in opening.names(member)){
          if(name.startsWith("draft-")&&name.endsWith(".bin"))uninspectedDrafts+=DraftId(name.removePrefix("draft-").removeSuffix(".bin"))
          if(name.startsWith("input-authority-")){
            val id=name.removePrefix("input-authority-").removeSuffix(".bin");UUID.fromString(id)
            val authority=DraftPersistenceCodec.decodeInputAuthority(readBytes(name,DraftPersistenceCodec.MAX_INPUT_AUTHORITY_BYTES.toLong()))
            require(DraftPersistenceCodec.inputAuthorityFacts(authority,true).inputId==id&&recovered.size<64)
            recovered[id]=authority // historical values only; never a live prepared capability
          }
        }
    }
    companion object {
        fun open(member:PrivateIoMember,retain:(GateDraftOpening)->Unit):GateDraftStore=openOwned(member,GateDraftOpening(),retain)
        internal fun openOwned(member:PrivateIoMember,opening:GateDraftOpening,retain:(GateDraftOpening)->Unit):GateDraftStore =
            openOwnedWithReservationHooks(member,opening,GateReservationHooks.NONE,retain)
        internal fun openOwnedWithReservationHooks(member:PrivateIoMember,opening:GateDraftOpening,hooks:GateReservationHooks,retain:(GateDraftOpening)->Unit):GateDraftStore {
            retain(opening) // actual partial owner BEFORE any FS/owner/list/constructor IO
            try{return GateDraftStore(member,opening,hooks)}catch(primary:Throwable){opening.failed(primary);throw primary}
        }
    }
    private fun readBytes(name:String,max:Long):ByteArray {
        val metadata=opening.probe(member,name)
        require(metadata is PrivateIoProbe.Present&&metadata.type==PrivateIoNodeType.REGULAR&&metadata.mode and 0x3f==0)
        return opening.file(member,name,PrivateIoFilePurpose.SNAPSHOT_READ){file->
            val size=file.size();require(size in 36..max)
            val bytes=ByteArray(size.toInt());var offset=0
            while(offset<bytes.size){val n=file.read(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n>0);offset+=n}
            require(file.read(size,ByteArray(1))==-1);bytes
        }
    }
    private fun writeBytes(name:String,bytes:ByteArray){
        opening.file(member,"pending-${UUID.randomUUID()}",PrivateIoFilePurpose.TEMP_NEW){file->
            var offset=0;while(offset<bytes.size){val n=file.write(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n>0);offset+=n}
            file.force();opening.replace(member,file,name)
        }
        opening.force(member)
    }
    private fun name(id:DraftId)="draft-${id.value}.bin"
    override suspend fun ids():List<DraftId> = withContext(Dispatchers.IO){commitSerial.withLock{opening.operation{
        opening.names(member).filter{it.startsWith("draft-")&&it.endsWith(".bin")}.map{DraftId(it.removePrefix("draft-").removeSuffix(".bin"))}
    }}}
    override suspend fun load(id:DraftId):DraftRecord?=withContext(Dispatchers.IO){commitSerial.withLock{opening.operation{
        val metadata=opening.probe(member,name(id))
        val result=if(metadata is PrivateIoProbe.Missing)null else{
            val bytes=readBytes(name(id),DraftPersistenceCodec.MAX_BYTES)
            val decoded=DraftPersistenceCodec.decode(bytes).also{require(it.id==id)}
            val known=synchronized(monitor){committedInputs[id]}
            if(known==null)decoded else{
                opening.validateBinding(this@GateDraftStore,binding)
                check(synchronized(monitor){committedGenerations[id]==known.generation&&inputs[known.input]?.capability===known.capability})
                check(bytes.contentEquals(known.bytes)){"Actual committed draft bytes changed; original binding held"}
                check(decoded.save?.input==known.input)
                decoded.copy(save=checkNotNull(decoded.save).copy(input=known.input))
            }
        }
        synchronized(monitor){
            if(result==null)committedReferences.remove(id)else {
                check(id in committedReferences||committedReferences.size<256)
                committedReferences[id]=result.save?.input?.managedRef
            }
            uninspectedDrafts.remove(id)
        }
        result
    }}}
    override suspend fun commit(record:DraftRecord)=withContext(Dispatchers.IO){
        // At most one bounded encoder/full-byte candidate at once; no IO under the
        // private registry monitor. Only actual staged reference membership can be captured.
        commitSerial.lock()
        try{
            val original=record.save?.input
            val capability=synchronized(monitor){original?.let{input->inputs[input]?.takeIf{it.input===input&&it.failure==null&&!it.recovering&&!it.validationUncertain}?.capability}}
            val bytes=DraftPersistenceCodec.encode(record)
            val generation=synchronized(monitor){
                check(nextCommitGeneration<Long.MAX_VALUE&& (record.id in committedGenerations||committedGenerations.size<256))
                if(capability!=null){
                    check(committedInputs.size<64||record.id in committedInputs)
                    check(bytes.size.toLong()<=DraftPersistenceCodec.MAX_BYTES-committedInputBytes+(committedInputs[record.id]?.bytes?.size?:0))
                }
                ++nextCommitGeneration // private/nonreused; never reconstructed from persisted facts
            }
            opening.operation{
                writeBytes(name(record.id),bytes) // replace, source/dir resource closures, force ACK
                synchronized(monitor){
                    committedGenerations[record.id]=generation
                    committedReferences[record.id]=record.save?.input?.managedRef;uninspectedDrafts.remove(record.id)
                    committedInputs.remove(record.id)?.let{committedInputBytes-=it.bytes.size}
                    // A copied input commits facts only, even when encoded bytes are identical.
                    if(original!=null&&capability!=null){
                        check(inputs[original]?.capability===capability)
                        committedInputs[record.id]=CommittedInput(generation,bytes,original,capability)
                        committedInputBytes+=bytes.size
                    }
                }
            }
        }finally{commitSerial.unlock()}
    }
    override fun supportsInputLedger()=true
    override suspend fun recordInputAuthority(authority:EditorInputAuthority){
        val facts=DraftPersistenceCodec.inputAuthorityFacts(authority,false)
        val bytes=DraftPersistenceCodec.encodeInputAuthority(authority)
        withContext(Dispatchers.IO){commitSerial.withLock{opening.operation{
            val row=synchronized(monitor){preparations.singleOrNull{it.id==facts.inputId}}
                ?:throw IOException("Original input preparation is not retained")
            val original=checkNotNull(row.input)
            check(row.capability!=null&&row.failure==null)
            val previous=synchronized(monitor){authorities[facts.inputId]}
            DraftPersistenceCodec.validateAuthorityTransition(previous,authority,original,false)
            writeBytes("input-authority-${facts.inputId}.bin",bytes)
            synchronized(monitor){authorities[facts.inputId]=authority}
        }}}
    }
    override suspend fun inputAuthority(inputId:String):EditorInputAuthority? {
        UUID.fromString(inputId)
        return synchronized(monitor){authorities[inputId]?:recovered[inputId]}
    }
    override fun privateInputFacts():List<PrivateInputFacts> = synchronized(monitor){
        recovered.values.map{DraftPersistenceCodec.inputAuthorityFacts(it,true)}+preparations.mapNotNull{row->
            val input=row.input?:return@mapNotNull null
            authorities[row.id]?.let{DraftPersistenceCodec.inputAuthorityFacts(it,false)}?:PrivateInputFacts(row.id,null,null,row.expected,
                input.digest,null,false,null,null,false,false,null,row.failure?.code)
        }
    }
    /** Pure original issuer handoff. No sidecar IO occurs during Engine publication. */
    internal fun captureInputRetirement(engine:DurableJobEngine,event:ManagedInputRetirement):Boolean {
        if(synchronized(monitor){retirementIssuer!==engine})return false
        check(engine.recognizesManagedInputRetirement(event,event.admission))
        return synchronized(monitor){
            val row=preparations.singleOrNull{it.capability===event.admission}?:return@synchronized false
            check(row.retirement==null||row.retirement===event);row.retirement=event;true
        }
    }
    /** Reclaim metadata only after SAME actual input event + durably DISPOSED editor
     * authority + absence of every known committed reference. History/ref facts alone
     * cannot enter this path. Unknown historical drafts conservatively block it. */
    internal suspend fun compactRetiredMetadata():Outcome<Int> = withContext(Dispatchers.IO){
        commitSerial.withLock{
            opening.begin()
            try{
                val candidates=synchronized(monitor){preparations.filter{row->
                    val input=row.input;val cap=row.capability;val event=row.retirement
                    input!=null&&cap!=null&&event!=null&&event.admission===cap&&inputs[input]===row&&row.failure==null&&
                        !removals.containsKey(row)&&uninspectedDrafts.isEmpty()&&committedInputs.values.none{it.input===input||it.capability===cap}&&
                        committedReferences.values.none{it==input.managedRef}&&authorities[row.id]?.let{
                            DraftPersistenceCodec.inputAuthorityFacts(it,false).phase==PrivateInputPhase.DISPOSED
                        }==true
                }}
                var removed=0
                for(row in candidates){
                    val input=checkNotNull(row.input);val cap=checkNotNull(row.capability);val event=checkNotNull(row.retirement)
                    val authority=synchronized(monitor){checkNotNull(authorities[row.id])}
                    val facts=DraftPersistenceCodec.inputAuthorityFacts(authority,false);val receipt=checkNotNull(facts.disposed)
                    check(event.admission===cap&&event.receipt.ref==cap.seal.ref&&input.managedRef==cap.seal.ref&&
                        event.receipt.sha256==input.digest.hex&&event.receipt.sizeBytes==input.bytes&&event.receipt.actualJob==facts.actualJob&&
                        event.receipt.acceptedAt==receipt.acceptedAt&&event.receipt.completedAt==receipt.completedAt)
                    synchronized(monitor){check(removals.size<32)}
                    val encoded=DraftPersistenceCodec.encodeInputAuthority(authority) // Pure bounded encoding outside registry monitor.
                    val attempt=synchronized(monitor){check(removals.size<32)
                        MetadataRemoval(row,authority,encoded).also{removals[row]=it}}
                    try{
                        withContext(NonCancellable){
                            opening.retainedFile(member,"input-authority-${row.id}.bin",{partial,file->attempt.opening=partial;attempt.file=file}){file->
                                val size=file.size();check(size==attempt.bytes.size.toLong())
                                val bytes=ByteArray(attempt.bytes.size);var offset=0
                                try{
                                    while(offset<bytes.size){val n=file.read(offset.toLong(),bytes,offset,minOf(32768,bytes.size-offset));check(n in 1..minOf(32768,bytes.size-offset));offset+=n}
                                    check(file.read(size,ByteArray(1))==-1&&bytes.contentEquals(attempt.bytes))
                                }finally{bytes.fill(0)}
                                when(val result=opening.removeMetadata(member,file){actual->check(attempt.disposition==null);attempt.disposition=actual}){
                                    is Outcome.Failed->throw ContentCloseException(result.failure);is Outcome.Success->Unit
                                }
                                when(val result=file.verifyMetadataDisposition(checkNotNull(attempt.disposition))){
                                    is Outcome.Failed->throw ContentCloseException(result.failure);is Outcome.Success->Unit
                                }
                            } // Actual file-wrapper close ACK must ALSO precede index retirement.
                            synchronized(monitor){
                                check(authorities[row.id]===authority&&inputs[input]===row&&preparations.contains(row)&&
                                    uninspectedDrafts.isEmpty()&&committedReferences.values.none{it==input.managedRef})
                                authorities.remove(row.id);inputs.remove(input);preparations.remove(row);removals.remove(row)
                            }
                            attempt.bytes.fill(0);removed++
                        }
                    }catch(primary:Throwable){attempt.failure=primary;opening.failed(primary);throw primary}
                }
                Outcome.Success(removed)
            }finally{opening.end()}
        }
    }
    /** Explicit new path only. Row/index/byte reservation precede scope/task allocation,
     * retainer precedes start/dispatch; no legacy row can gain this private issuer key. */
    internal fun reserveThrough(jobs:ApplicationResidentJobs.Lease,expectedBytes:Long,expectedDigest:Digest,
        negative:kotlin.coroutines.CoroutineContext,retain:(OwnedEditorInput)->Unit):Outcome<OwnedEditorInput> {
        jobs.resident.verifyLease(jobs,jobs.generation)
        require(expectedBytes in 0..32L*1024*1024&&expectedDigest.algorithm==ChecksumAlgorithm.SHA256&&expectedDigest.hex.matches(Regex("[0-9a-f]{64}")))
        opening.begin()
        var original:GateInputOpening?=null;var ready=false
        try{
            val quota=synchronized(monitor){
                if(reservationSlots>=64||expectedBytes>64L*1024*1024-encodingBytes)false
                else{reservationSlots++;encodingBytes+=expectedBytes;true}
            }
            if(!quota){opening.end();return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original Gate opening capacity reached"))} // actual pure pre-allocation refusal only

            val row=Preparation(UUID.randomUUID().toString(),expectedBytes).also{it.expectedDigest=expectedDigest}
            val actual=GateInputOpening.issue(reservationIssuer,row.id,expectedBytes,expectedDigest,jobs)
            row.explicitOpening=actual
            synchronized(monitor){reservedOpenings[actual]=row};original=actual // BEFORE any Scope/Task allocation
            actual.initialize(negative){core->synchronized(monitor){check(reservedOpenings[actual]===row&&row.actual==null);row.actual=core}}
            ready=true
            var primary:Throwable?=null
            try{actual.retaining{retain(actual)}}catch(failure:Throwable){primary=failure;actual.deliveryFailed(failure);throw failure}
            finally{try{actual.startReservation()}catch(secondary:Throwable){if(primary==null)throw secondary else primary.addSuppressed(java.io.IOException("Original Gate reservation start remains held"))}}
            return Outcome.Success(actual)
        }catch(primary:CancellationException){if(!ready)opening.failed(primary);original?.deliveryFailed(primary);throw primary}
        catch(primary:Throwable){if(!ready)opening.failed(primary);original?.deliveryFailed(primary);return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original Gate reservation remains held"))}
    }
    private fun reservedOwner(original:OwnedEditorInput,jobs:ApplicationResidentJobs.Lease):GateInputOpening {
        jobs.resident.verifyLease(jobs,jobs.generation)
        val actual=original as? GateInputOpening?:throw IOException("Foreign or legacy Gate opening")
        check(actual.issuedBy(reservationIssuer)&&actual.lease===jobs){"Original Gate opening/lease is not a member"}
        return actual
    }
    internal fun requireLeaseSettled(jobs:ApplicationResidentJobs.Lease)=synchronized(monitor){
        check(reservedOpenings.keys.none{it.lease===jobs}){"Original Gate opening remains held"}
    }
    internal suspend fun prepareReservedThrough(jobs:ApplicationResidentJobs.Lease,original:OwnedEditorInput,bytes:ByteArray):PrivateEditorInput {
        val actual=reservedOwner(original,jobs)
        val row=synchronized(monitor){checkNotNull(reservedOpenings[actual])}
        try{return actual.prepare(bytes,before={
            if(synchronized(monitor){preparations.size+recovered.size>=64})when(val result=compactRetiredMetadata()){
                is Outcome.Failed->throw ContentCloseException(result.failure);is Outcome.Success->Unit}
            synchronized(monitor){check(reservedOpenings[actual]===row&&preparations.size+recovered.size<64);preparations+=row}
        },capture={cap->synchronized(monitor){check(row.capability==null);row.capability=cap}},publish={cap->
            reservationHooks.beforePublish() // actual cap already captured; outside all registry/issuer monitors
            val known=when(val result=jobs.files.inspectManagedInput(cap)){is Outcome.Success->result.value;is Outcome.Failed->{row.validationUncertain=true;throw ContentCloseException(result.failure)}}
            if(known!==cap.seal||known.ref!=row.actual?.ref||known.sizeBytes!=row.expected||known.sha256!=row.expectedDigest?.hex){row.validationUncertain=true;error("Original native input did not match frozen bytes")}
            PrivateEditorInput(row.id,known.source.location,checkNotNull(row.expectedDigest),row.expected,known.ref).also{input->synchronized(monitor){row.input=input;row.failure=null;row.deliveryFailure=null;inputs[input]=row}}
        },settled={
            var release=false
            synchronized(monitor){row.staging=false;if(preparations.any{it===row}&&reservedOpenings[actual]===row){reservedOpenings.remove(actual);reservationSlots--;encodingBytes-=row.expected;release=true}}
            if(release)opening.end() // actual Task+scope+encoding wipe, not Native/disposition acknowledgement
        })}catch(primary:Throwable){
            synchronized(monitor){val failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original Gate production/delivery remains held");row.failure=failure;row.deliveryFailure=failure}
            throw primary
        }
    }
    internal suspend fun settleUnstartedThrough(jobs:ApplicationResidentJobs.Lease,original:OwnedEditorInput,
        retain:(OwnedEditorInputUnstartedSettlement)->Unit):Outcome<Unit> {
        val actual=try{reservedOwner(original,jobs)}catch(_:Throwable){return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Original Gate opening unavailable"))}
        val row=synchronized(monitor){reservedOpenings[actual]}?:return Outcome.Failed(Failure(FailureCode.CONFLICT,"Original Gate opening already retired or transferred"))
        return actual.settleUnstarted(retain){
            try{
                synchronized(monitor){check(reservedOpenings[actual]===row&&preparations.none{it===row});reservedOpenings.remove(actual);reservationSlots--;encodingBytes-=row.expected}
                opening.end()
            }catch(primary:Throwable){
                opening.failed(primary)
                synchronized(monitor){if(reservedOpenings[actual]==null){reservedOpenings[actual]=row;reservationSlots++;encodingBytes+=row.expected}}
                throw primary
            }
        }
    }
    internal suspend fun verifyUnstartedThrough(jobs:ApplicationResidentJobs.Lease,original:OwnedEditorInput,receipt:OwnedEditorInputUnstartedSettlement):Outcome<Unit> {
        val actual=try{reservedOwner(original,jobs)}catch(_:Throwable){return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Original Gate opening unavailable"))}
        return actual.verifyUnstarted(receipt)
    }
    internal suspend fun stageThrough(files:FileWorkspace,bytes:ByteArray,retain:(OwnedEditorInput)->Unit):PrivateEditorInput {
        require(bytes.size<=32*1024*1024)
        if(synchronized(monitor){preparations.size+recovered.size>=64}){
            when(val compacted=compactRetiredMetadata()){
                is Outcome.Failed->throw ContentCloseException(compacted.failure);is Outcome.Success->Unit
            }
        }
        opening.begin()
        var reserved=false
        var frozen:ByteArray?=null
        var originalRow:Preparation?=null
        try{
            // Both count and in-flight byte admission precede copying/hashing. Unknown
            // outcome rows never evict; wiping a local encoding buffer is not outcome retirement.
            val row=synchronized(monitor){
                check(preparations.size+recovered.size<64&&bytes.size.toLong()<=64L*1024*1024-encodingBytes)
                Preparation(UUID.randomUUID().toString(),bytes.size.toLong()).also{
                    preparations+=it;originalRow=it;encodingBytes+=it.expected;reserved=true
                }
            }
            try{
                val owned=bytes.copyOf();frozen=owned
                val digest=Digest(ChecksumAlgorithm.SHA256,MessageDigest.getInstance("SHA-256").digest(owned).joinToString(""){"%02x".format(it)})
                row.expectedDigest=digest // Frozen original bytes/count/hash BEFORE foreign callback or engine effect.
                retain(row) // outer actual wrapper BEFORE engine/producer effects
                val result=files.prepareManagedInput(owned){actual->check(row.actual==null);row.actual=actual}
                val cap=when(result){is Outcome.Success->result.value;is Outcome.Failed->throw IOException(result.failure.code.name)}
                row.capability=cap // Retain actual returned issuer before getters/validation/delivery.
                if(cap.seal.sha256!=digest.hex||cap.seal.sizeBytes!=row.expected||row.actual?.ref!=cap.seal.ref){row.validationUncertain=true;error("Original prepared bytes did not match")}
                val input=PrivateEditorInput(row.id,cap.seal.source.location,digest,row.expected,cap.seal.ref)
                synchronized(monitor){row.capability=cap;row.input=input;inputs[input]=row}
                return input
            }catch(primary:Throwable){
                val failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original managed preparation retained; no replay")
                row.deliveryFailure=failure;row.failure=failure;throw primary
            }
        }finally{
            frozen?.fill(0)
            if(reserved)synchronized(monitor){encodingBytes-=bytes.size;originalRow?.staging=false}
            opening.end()
        }
    }
    /** Original issuer recovery, not serialization/phase adoption or a new staging call. */
    internal suspend fun recoverThrough(files:FileWorkspace,original:OwnedEditorInput,retain:(PrivateEditorInput)->Unit):Outcome<Unit> {
        fun refused(code:FailureCode,message:String)=Outcome.Failed(Failure(code,message))
        val row=synchronized(monitor){
            if(original is GateInputOpening&&original.issuedBy(reservationIssuer))
                preparations.firstOrNull{it.explicitOpening===original&&it.actual===original.originalCore()}?:reservedOpenings[original]
            else preparations.firstOrNull{it===original}
        }
            ?:return refused(FailureCode.INVALID_INPUT,"Original owned preparation is not a member of this store")
        try{opening.begin()}catch(primary:CancellationException){throw primary}catch(_:Throwable){return refused(FailureCode.AMBIGUOUS_OUTCOME,"Original draft metadata owner is held")}
        var reserved=false
        try{
            val admitted=synchronized(monitor){
                val ref=row.actual?.ref
                if(row.staging||row.recovering||row.validationUncertain||row.actual==null||row.expectedDigest==null||row.retirement!=null||removals.containsKey(row)||
                    (row.failure!=null&&row.failure!==row.deliveryFailure)||authorities.containsKey(row.id)||
                    uninspectedDrafts.isNotEmpty()||committedReferences.values.any{ref!=null&&it==ref})false
                else{row.recovering=true;reserved=true;true}
            }
            if(!admitted)return refused(FailureCode.CONFLICT,"Original preparation is busy, referenced, retired or unavailable")
            val actual=checkNotNull(row.actual)
            val returned=files.recoverPreparedManagedInput(actual){cap->
                // Actual Core positive path only. Retain before ANY getter or possible delivery failure.
                synchronized(monitor){
                    val previous=row.capability
                    if(previous==null)row.capability=cap else if(previous!==cap){row.validationUncertain=true;error("Original preparation issuer changed")}
                }
            }
            if(returned is Outcome.Failed)return returned
            val cap=checkNotNull(row.capability)
            val seal=when(val inspected=files.inspectManagedInput(cap)){
                is Outcome.Success->inspected.value
                is Outcome.Failed->{row.validationUncertain=true;row.failure=inspected.failure;return inspected}
            }
            val digest=checkNotNull(row.expectedDigest)
            if(seal!==cap.seal||seal.ref!=actual.ref||seal.sizeBytes!=row.expected||seal.sha256!=digest.hex){row.validationUncertain=true;error("Original native seal did not match frozen bytes")}
            currentCoroutineContext().ensureActive()
            val input=commitSerial.withLock{
                synchronized(monitor){
                    check(opening.allowsNewControl()&&row.recovering&&preparations.any{it===row}&&row.actual===actual&&row.capability===cap&&
                        row.retirement==null&&!removals.containsKey(row)&&!authorities.containsKey(row.id)&&uninspectedDrafts.isEmpty()&&
                        committedReferences.values.none{it==seal.ref}&&(row.failure==null||row.failure===row.deliveryFailure))
                    val existing=row.input
                    if(existing!=null){check(inputs[existing]===row&&existing.managedRef==seal.ref&&existing.location==seal.source.location&&existing.digest==digest&&existing.bytes==row.expected)}
                    val originalInput=existing?:PrivateEditorInput(row.id,seal.source.location,digest,row.expected,seal.ref).also{row.input=it;inputs[it]=row}
                    row.failure=null;row.deliveryFailure=null;originalInput
                }
            }
            if(original is GateInputOpening)original.recovered(actual,cap,input)
            retain(input) // Same original reference, outside store/issuer monitors and serials.
            currentCoroutineContext().ensureActive()
            return Outcome.Success(Unit)
        }catch(primary:CancellationException){
            if(original is GateInputOpening)original.deliveryFailed(primary)
            if(reserved)synchronized(monitor){val failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original recovered input delivery remains uncertain");row.deliveryFailure=failure;row.failure=failure}
            throw primary
        }catch(primary:Throwable){
            if(original is GateInputOpening)original.deliveryFailed(primary)
            if(reserved)synchronized(monitor){val failure=Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original preparation recovery remains held");row.deliveryFailure=failure;row.failure=failure}
            return refused(FailureCode.AMBIGUOUS_OUTCOME,"Original preparation recovery remains held")
        }finally{
            if(reserved)synchronized(monitor){row.recovering=false}
            opening.end()
        }
    }
    internal fun actualManagedInput(input:PrivateEditorInput):PreparedManagedInput?=synchronized(monitor){if(!opening.allowsNewControl())null else inputs[input]?.takeIf{it.input===input&&it.failure==null&&!it.recovering&&!it.validationUncertain}?.capability}
    override fun managedInput(input:PrivateEditorInput):PreparedManagedInput?=actualManagedInput(input)
    internal suspend fun validateThrough(files:FileWorkspace,input:PrivateEditorInput){
        val cap=actualManagedInput(input)?:throw IOException("Original prepared input capability is unavailable; no lookup adoption")
        val actual=when(val result=files.inspectManagedInput(cap)){is Outcome.Success->result.value;is Outcome.Failed->throw IOException(result.failure.code.name)}
        check(input.managedRef==actual.ref&&actual.ref==cap.seal.ref&&actual.source==cap.seal.source&&actual.sha256==input.digest.hex&&actual.sizeBytes==input.bytes&&actual.source.location==input.location)
    }
    override fun inputPreparations():List<EditorInputSnapshot> = synchronized(monitor){
        val pending=reservedOpenings.values.toSet()
        preparations.filter{it !in pending}.map{it.snapshot()}+reservedOpenings.keys.map{it.snapshot()}
    }
    override suspend fun stage(bytes:ByteArray):PrivateEditorInput=throw IOException("Actual generation routing is required")
    override suspend fun validate(input:PrivateEditorInput):Unit=throw IOException("Original native validation requires current generation routing")
    override suspend fun release(input:PrivateEditorInput):Unit=throw IOException("Original managed disposition acknowledgement is required")
    override fun close(){
        check(!hasGateInputRetirementDependencyOnCurrentThread()) { "Cannot retire Gate store from its producer" }
        synchronized(monitor){check(reservedOpenings.isEmpty()){ "Actual Gate opening remains held" }}
        if(opening.close() is Outcome.Failed)throw IOException("Actual draft owner remains held")
        synchronized(monitor){
            committedInputs.values.forEach{it.bytes.fill(0)}
            committedInputs.clear();committedGenerations.clear();committedInputBytes=0
        } // only confirmed physical close; unknown openings retain their original bindings
    }
}
