package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*

/** Concrete original binding, not a profile/id/facts authority. This helper does no
 * transport IO and never copies a positive element into an independent producer. */
internal class CanonicalJobEffects(private val registry:OwnedIoRegistry){
    private val lock=Any();private val issuer=Any()
    private var backend:StorageBackend?=null;private var member:JobEffectBackendMember?=null
    private var started=false;private var bindingFailed=false
    fun bind(actualBackend:StorageBackend,actualMember:JobEffectBackendMember):Outcome<Unit>{
        if(!actualMember.belongsTo(actualBackend))return failed(FailureCode.CHANGED,"Foreign actual job effect backend member")
        synchronized(lock){
            if(started||member!=null||bindingFailed)return failed(FailureCode.CONFLICT,"Actual effect binding is already fixed or used")
            backend=actualBackend;member=actualMember;bindingFailed=true
        }
        // Source only: no actual backend/registry monitor held while session validates.
        return try{actualMember.bindRegistry(actualBackend,registry);synchronized(lock){bindingFailed=false};Outcome.Success(Unit)}
        catch(_:Exception){failed(FailureCode.AMBIGUOUS_OUTCOME,"Actual effect registry binding remains unconfirmed")}
    }
    suspend fun capture(actualBackend:StorageBackend):CanonicalJobUse?{
        currentCoroutineContext().ensureActive()
        val original=synchronized(lock){
            if(bindingFailed)throw CanonicalIoException(Failure(FailureCode.DISCONNECTED,"Actual job effect binding is unavailable"))
            if(member==null)return null
            if(backend!==actualBackend)throw CanonicalIoException(Failure(FailureCode.CHANGED,"Actual backend effect issuer differs"))
            member!!
        }
        val captured=try{original.capture(actualBackend)}catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){throw CanonicalIoException(Failure(FailureCode.DISCONNECTED,"Original job effect session remains held"))}
        return when(captured){
            is Outcome.Failed->throw CanonicalIoException(captured.failure)
            is Outcome.Success->captured.value?.let{CanonicalJobUse.issued(issuer,actualBackend,it)}
        }
    }
    /** Validate BEFORE registry allocation/producer/credentials. Null remains an
     * explicit unbound call, never membership fabricated from operation facts. */
    fun admit(request:CanonicalIoRequest,captured:CanonicalJobUse?):Outcome<Unit> = synchronized(lock){
        if(bindingFailed)return@synchronized failed(FailureCode.DISCONNECTED,"Actual effect binding remains unavailable")
        if(captured!=null&&!captured.belongsTo(issuer,backend))return@synchronized failed(FailureCode.CHANGED,"Foreign original canonical job use")
        if(member!=null&&request.effect&&captured==null)return@synchronized failed(FailureCode.UNSUPPORTED,"A bound effect requires the original actual job execution scope")
        started=true;Outcome.Success(Unit)
    }
    fun reserve(captured:CanonicalJobUse?,slot:OwnedIoRegistry.Slot,request:CanonicalIoRequest,
        onAcknowledged:()->Unit,retainActualEntry:(JobEffectEntry)->Unit):JobEffectEntry?{
        if(captured==null)return null
        val actual=synchronized(lock){check(!bindingFailed);checkNotNull(backend)}
        return captured.reserve(issuer,actual,slot,JobRemoteIoRequest(request.kind.name,request.location,request.expected,
            request.offsetBytes,request.rawName,request.creationKind,request.operationId,request.stage,request.resume),onAcknowledged,retainActualEntry)
    }
    private fun failed(code:FailureCode,message:String)=Outcome.Failed(Failure(code,message))
}

/** Exact explicitly captured original use. No public constructor, active writer,
 * Job/dispatcher/context value, retry or metadata-ACK capability is exposed. */
internal class CanonicalJobUse private constructor(private val issuer:Any,private val backend:StorageBackend,
    private val original:CapturedJobEffectUse){
    companion object{
        internal fun issued(issuer:Any,backend:StorageBackend,original:CapturedJobEffectUse)=CanonicalJobUse(issuer,backend,original)
    }
    fun belongsTo(actualIssuer:Any,actualBackend:StorageBackend?)=issuer===actualIssuer&&backend===actualBackend
    fun reserve(actualIssuer:Any,actualBackend:StorageBackend,slot:OwnedIoRegistry.Slot,request:JobRemoteIoRequest,
        acknowledged:()->Unit,retainActualEntry:(JobEffectEntry)->Unit):JobEffectEntry{
        require(belongsTo(actualIssuer,actualBackend));return original.reserve(actualBackend,slot,request,acknowledged,retainActualEntry)
    }
}
