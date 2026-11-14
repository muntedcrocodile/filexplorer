package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.util.IdentityHashMap

data class NativeLocalStageNamespaceSnapshot(val location:Location?,val namespaceAttempted:Boolean,
    val acquisitionComplete:Boolean,val releaseAttempted:Boolean,val unlinkAcknowledged:Boolean)

/** Namespace custody is independent of physical slot and durable effect metadata.
 * Internal until writer/publication adapters and original App binding are ready. */
internal class NativeLocalStages(private val io:NativeLocalIo){
    private val stages=IdentityHashMap<NativeLocalStage,Unit>()
    private val releases=IdentityHashMap<NativeLocalStage,NativeLocalStageRelease>()
    fun hasRetainedNamespace()=synchronized(io.gate.monitor){stages.isNotEmpty()}
    fun owners():List<NativeLocalStage> = synchronized(io.gate.monitor){stages.keys.toList()}
    fun inspect(limit:Int):List<NativeLocalStageNamespaceSnapshot> = synchronized(io.gate.monitor){
        require(limit in 1..64)
        java.util.Collections.unmodifiableList(stages.keys.take(limit).map{p->
            NativeLocalStageNamespaceSnapshot(p.actualStage?.location,p.namespaceAttempted,p.acquisitionComplete,
                releases.containsKey(p),releases[p]?.unlinkAcknowledged==true)})
    }
    suspend fun create(backend:StorageBackend,request:JobLocalIoRequest,use:CapturedJobEffectUse,
        retain:(NativeLocalStage)->Unit):Outcome<StagedObject>{
        val frozen=request.owned()
        io.requireFactoryBackend(backend)
        if(frozen.kind!="STAGE"||frozen.guarantee!=MutationGuarantee.CHECKED||frozen.parent==null)
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Explicit checked bound Native stage required"))
        val owner=synchronized(io.gate.monitor){
            if(stages.size>=64)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Native stage namespace custody full"))
            val slot=when(val r=io.reserveOpening(OwnedIoOperation.WRITER_PREFLIGHT)){is Outcome.Success->r.value;is Outcome.Failed->return r}
            NativeLocalStage(io,slot,backend,frozen){}.also{stages[it]=Unit}
        }
        try{owner.bind(use);retain(owner);return Outcome.Success(owner.acquire())}
        catch(primary:Throwable){return owner.failed(primary)} // Index retains any unknown/lost result.
    }
    suspend fun openWrite(backend:StorageBackend,actual:StagedObject,resume:ResumePoint?,use:CapturedJobEffectUse,
        retain:(NativeLocalWriter)->Unit):Outcome<ContentWriter>{
        io.requireFactoryBackend(backend)
        if(resume!=null)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Native writer resume is not implemented"))
        val original=synchronized(io.gate.monitor){
            stages.keys.firstOrNull{it.owns(actual)&&!releases.containsKey(it)}
                ?:return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign or releasing Native stage"))
        }
        val writer=try{original.reserveWriter()}catch(_:Exception){return Outcome.Failed(Failure(FailureCode.IO,"Original Native writer lease unavailable"))}
        try{writer.bind(use);retain(writer);writer.ready();return Outcome.Success(writer)}
        catch(primary:Throwable){return original.failed(primary)}
    }
    suspend fun release(backend:StorageBackend,actual:StagedObject,use:CapturedJobEffectUse,
        retain:(NativeLocalStageRelease)->Unit,closeActual:(Long)->Int=NativePrivateIo::closeSlot0):Outcome<Unit>{
        io.requireFactoryBackend(backend)
        val actor=synchronized(io.gate.monitor){
            val original=stages.keys.firstOrNull{it.owns(actual)}
                ?:return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign Native stage object"))
            if(releases.containsKey(original)||!original.acquisitionComplete)
                return Outcome.Failed(Failure(FailureCode.IO,"Native stage release unavailable; no replay"))
            val slot=when(val r=io.reserveOpening()){is Outcome.Success->r.value;is Outcome.Failed->return r}
            NativeLocalStageRelease(io,slot,backend,original,closeActual=closeActual).also{releases[original]=it}
        }
        try{
            actor.bind(use);retain(actor)
            when(val closed=actor.original.closeAndJoin()){is Outcome.Failed->return closed;is Outcome.Success->Unit}
            actor.unlink()
            return withContext(NonCancellable){
                val closed=actor.closeAndJoin()
                if(closed is Outcome.Success)acknowledge(actor)
                closed
            }
        }catch(primary:Throwable){return actor.failed(primary)}
    }
    fun acknowledge(actual:NativeLocalStageRelease)=synchronized(io.gate.monitor){
        check(releases[actual.original]===actual&&actual.namespaceConfirmed)
        check(stages.remove(actual.original)!=null);releases.remove(actual.original);Unit
    }
}

/** Actual effect entry/task/resources are captured before metadata or unlink.
 * The original namespace never retires from a snapshot, id, count or copied stage. */
internal class NativeLocalStageRelease(io:NativeLocalIo,slot:OwnedIoRegistry.Slot,
    private val backend:StorageBackend,internal val original:NativeLocalStage,
    construction:NativeStageConstruction=NativeStageConstruction(),
    closeActual:(Long)->Int=NativePrivateIo::closeSlot0,
):NativeLocalOpening(io,slot,original.actualStage!!.location as Location.Local,closeActual,{construction.beforeClose()}){
    private val constructionState=construction
    private var entry:JobEffectEntry?=null
    @Volatile internal var unlinkAcknowledged=false;private set
    @Volatile internal var namespaceConfirmed=false;private set
    suspend fun bind(use:CapturedJobEffectUse){
        constructionState.start(currentCoroutineContext()[Job]);var ready=false
        try{
            val stage=checkNotNull(original.actualStage)
            val request=JobLocalIoRequest("RELEASE_STAGE",stage.location as Location.Local,
                operationId=stage.operationId,stage=stage,parent=original.request.parent).owned()
            use.reserve(backend,slot,request,{entry=null},{entry=it});ready=true
        }finally{constructionState.finished(ready)}
    }
    private fun validateChain(binding:DirectoryBinding){
        for(id in listOf(binding.anchor)+binding.descendants){val r=resource()
            try{val loc=id.location as? Location.Local?:unsupported("Native parent must be Local")
                nativeResult(NativePrivateIo.userMetadata0(r.token,userPathBytes(loc.navigationPath.value)))
                val e=userEntry(loc,r,issuer.context)
                if(e.metadata.type.valueOrNull()!=EntryType.DIRECTORY||e.evidence.objectToken!=id.objectToken)
                    fail(FailureCode.CHANGED,"Original Native stage parent changed")
            }finally{retire(r)}
        }
    }
    suspend fun unlink(){
        constructionState.awaitReady()
        check(original.closeConfirmed)
        perform{
            val stage=checkNotNull(original.actualStage);val expected=checkNotNull(original.latestEntry)
            val binding=checkNotNull(original.request.parent);validateChain(binding)
            val parent=resource();nativeResult(NativePrivateIo.userMetadata0(parent.token,userPathBytes(original.request.location.navigationPath.value)))
            val held=userEntry(original.request.location,parent,issuer.context)
            if(binding.parent.location!=held.location||binding.parent.objectToken!=held.evidence.objectToken)fail(FailureCode.CHANGED,"Held stage parent changed")
            val leaf=resource();val name=privateComponentBytes(checkNotNull(original.request.rawName))
            nativeResult(NativePrivateIo.userChild0(leaf.token,parent.token,name))
            val now=userEntry(stage.location as Location.Local,leaf,issuer.context)
            if(now.evidence!=expected.evidence||now.metadata.type.valueOrNull()!=EntryType.REGULAR_FILE)
                fail(FailureCode.CHANGED,"Original Native stage changed before release")
            nativeResult(NativePrivateIo.userUnlinkFile0(parent.token,leaf.token,name))
            unlinkAcknowledged=true // Known physical effect retained before any later callback/close.
            entry!!.returnedAddress(stage.location)
            retire(leaf);retire(parent);validateChain(binding)
            namespaceConfirmed=true
        }
    }
    override fun physicalRetired(receipt:OwnedIoRegistry.ClosedSlotReceipt){
        entry?.localRetirementConfirmed(receipt)
    }
}
