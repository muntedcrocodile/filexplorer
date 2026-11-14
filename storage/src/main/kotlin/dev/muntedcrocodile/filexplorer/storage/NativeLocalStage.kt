package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.IdentityHashMap

/** Captured original effect owner and actual FD; namespace ownership is separate
 * from physical closure and metadata ACK. Not reconstructed from a StagedObject. */
internal class NativeLocalStage(
    issuer:NativeLocalIo,slot:OwnedIoRegistry.Slot,private val backend:StorageBackend,
    request:JobLocalIoRequest,
    construction:NativeStageConstruction=NativeStageConstruction(),
    writerAdmission:NativeLocalWriterAdmission=NativeLocalWriterAdmission(),
    private val onMetadataRetired:(NativeLocalStage)->Unit,
):NativeLocalOpening(issuer,slot,request.location,retirementGate={when(val result=construction.beforeClose()){is Outcome.Failed->result;is Outcome.Success->writerAdmission.beforeClose()}}),ContentWriter,AsyncContentClose{
    private val constructionState=construction
    private val writerState=writerAdmission
    internal val request=request.owned()
    private val metadata=IdentityHashMap<JobEffectEntry,Unit>()
    private val writes=Mutex();private var file:PrivateIoResource?=null;private var position=0L
    @Volatile var actualStage:StagedObject?=null;private set
    @Volatile var createdEntry:DirectoryEntry?=null;private set
    @Volatile var namespaceAttempted=false;private set
    @Volatile internal var acquisitionComplete=false;private set
    @Volatile internal var closeConfirmed=false;private set
    @Volatile internal var latestEntry:DirectoryEntry?=null;private set
    init{require(this.request.kind=="STAGE"&&slot.operation==OwnedIoOperation.WRITER_PREFLIGHT)}
    fun owns(stage:StagedObject)=actualStage===stage
    suspend fun bind(use:CapturedJobEffectUse){
        constructionState.start(currentCoroutineContext()[Job])
        var original:JobEffectEntry?=null
        var succeeded=false
        try{use.reserve(backend,slot,request,{
            // Original entry callback only after parent full-image ACK. No effect
            // resource or namespace retirement follows from these metadata facts.
            synchronized(metadata){check(metadata.remove(checkNotNull(original))!=null)};onMetadataRetired(this)
        },{entry->original=entry;synchronized(metadata){metadata[entry]=Unit}});succeeded=true}
        finally{constructionState.finished(succeeded)}
    }
    private fun name()=checkNotNull(request.rawName)
    private fun address()=Location.Local(AbsolutePath(request.location.navigationPath.value.trimEnd('/')+"/"+name()))
    private fun validateParent(binding:DirectoryBinding){
        for(id in listOf(binding.anchor)+binding.descendants){val r=resource()
            try{val loc=id.location as? Location.Local?:unsupported("Native stage parent requires Local")
                nativeResult(NativePrivateIo.userMetadata0(r.token,userPathBytes(loc.navigationPath.value)))
                val entry=userEntry(loc,r,issuer.context)
                if(entry.evidence.objectToken==null)unsupported("Strong Native stage directory identity unavailable")
                if(entry.metadata.type.valueOrNull()!=EntryType.DIRECTORY||entry.evidence.objectToken!=id.objectToken)
                    fail(FailureCode.CHANGED,"Chosen Native stage directory changed")
            }finally{retire(r)}
        }
    }
    suspend fun acquire():StagedObject{
        if(request.guarantee!=MutationGuarantee.CHECKED)unsupported("Native stage requires explicitly selected CHECKED parent policy")
        constructionState.awaitReady()
        return perform{
            val binding=checkNotNull(request.parent);validateParent(binding)
            val parent=resource();nativeResult(NativePrivateIo.userMetadata0(parent.token,userPathBytes(request.location.navigationPath.value)))
            val held=userEntry(request.location,parent,issuer.context)
            if(binding.parent.location!=request.location||held.evidence.objectToken!=binding.parent.objectToken)fail(FailureCode.CHANGED,"Held Native parent changed")
            val output=resource();file=output;namespaceAttempted=true
            nativeResult(NativePrivateIo.userCreateFile0(output.token,parent.token,privateComponentBytes(name())))
            // Capture known actual result BEFORE subsequent path validation/hooks.
            val entry=heldEntry(address(),output.stat(false),issuer.context.bootId,backend.id)
            createdEntry=entry;latestEntry=entry;observed=entry
            val stage=StagedObject(backend.id,checkNotNull(request.operationId),entry.location,entry.evidence);actualStage=stage
            for(entryOwner in synchronized(metadata){metadata.keys.toList()})entryOwner.returnedAddress(entry.location)
            retire(parent);validateParent(binding);acquisitionComplete=true;stage
        }
    }
    internal fun reserveWriter():NativeLocalWriter{
        check(acquisitionComplete&&!closeConfirmed)
        check(writes.tryLock()){ "Original Native stage operation remains active" }
        try{
            // Null resume never silently continues earlier direct writes. Admission
            // also serializes with already-entered stage writes/checkpoints.
            check(position==0L&&latestEntry?.evidence?.sizeBytes?.valueOrNull()==0L)
            return writerState.reserve(this)
        }finally{writes.unlock()}
    }
    internal fun requireWriter(actual:NativeLocalWriter)=writerState.check(actual)
    internal fun reserveWriteEffect(actual:NativeLocalWriter,use:CapturedJobEffectUse){
        requireWriter(actual)
        val stage=checkNotNull(actualStage)
        val write=JobLocalIoRequest("WRITE",stage.location as Location.Local,operationId=stage.operationId,stage=stage).owned()
        var original:JobEffectEntry?=null
        use.reserve(backend,slot,write,{synchronized(metadata){check(metadata.remove(checkNotNull(original))!=null)};onMetadataRetired(this)},
            {entry->original=entry;synchronized(metadata){metadata[entry]=Unit}})
        original!!.returnedAddress(stage.location)
    }
    override suspend fun write(buffer:ByteArray,offset:Int,length:Int)=writeFrom(null,buffer,offset,length)
    internal suspend fun writeFrom(actual:NativeLocalWriter?,buffer:ByteArray,offset:Int,length:Int){
        writerState.check(actual)
        require(offset>=0&&length>=0&&offset<=buffer.size-length)
        // Bound owned copy before dispatch, even for caller arrays changed later.
        require(length<=32768);val owned=buffer.copyOfRange(offset,offset+length)
        try{writes.withLock{perform{
            writerState.check(actual)
            var at=0;while(at<owned.size){val part=owned.copyOfRange(at,owned.size)
                try{val n=NativePrivateIo.userWrite0(checkNotNull(file).token,part,position);if(n<0)nativeResult(-n);check(n in 1..part.size)
                    at+=n;position=Math.addExact(position,n.toLong())}finally{part.fill(0)}
            }
            latestEntry=heldEntry(address(),checkNotNull(file).stat(false),issuer.context.bootId,backend.id)
        }}}finally{owned.fill(0)}
    }
    override suspend fun checkpoint():ObjectEvidence=checkpointFrom(null)
    internal suspend fun checkpointFrom(writer:NativeLocalWriter?):ObjectEvidence{
        writerState.check(writer)
        return writes.withLock{perform{
        writerState.check(writer)
        val actual=checkNotNull(file);nativeResult(NativePrivateIo.force0(actual.token))
        heldEntry(address(),actual.stat(false),issuer.context.bootId,backend.id).also{latestEntry=it}.evidence
    }}}
    override fun physicalRetired(receipt:OwnedIoRegistry.ClosedSlotReceipt){
        for(entry in synchronized(metadata){metadata.keys.toList()})entry.localRetirementConfirmed(receipt)
        closeConfirmed=true
    }
    override fun close(){if(onThread())throw ContentCloseException(Failure(FailureCode.IO,"Cannot close Native stage from itself"))
        when(val r=runBlocking{closeAndJoin()}){is Outcome.Success->Unit;is Outcome.Failed->throw ContentCloseException(r.failure)}}
}

/** Allocated before superclass publication; early Root close never calls through
 * uninitialized subclass fields. Negative construction barrier, no authority. */
internal class NativeStageConstruction{
    val settled=CompletableDeferred<Unit>()
    private var started=false;private var ready=false;private var job:Job?=null;private var thread:Thread?=null
    fun start(actual:Job?)=synchronized(this){check(!started);started=true;job=actual;thread=Thread.currentThread()}
    fun finished(succeeded:Boolean){synchronized(this){ready=succeeded;thread=null};settled.complete(Unit)}
    suspend fun awaitReady(){
        synchronized(this){if(!started)fail(FailureCode.IO,"Original Native stage binding has not started")}
        settled.await()
        synchronized(this){if(!ready)fail(FailureCode.IO,"Original Native stage binding failed; no acquisition permitted")}
    }
    suspend fun beforeClose():Outcome<Unit>{
        if(!settled.isCompleted){
            val caller=currentCoroutineContext()[Job]
            synchronized(this){
                if(!started)return Outcome.Failed(Failure(FailureCode.IO,"Original Native stage binding has not settled"))
                if(Thread.currentThread()===thread||caller===job)return Outcome.Failed(Failure(FailureCode.IO,"Cannot retire Native stage from its construction hook"))
            }
            withContext(NonCancellable){settled.await()}
        }
        return Outcome.Success(Unit)
    }
}
