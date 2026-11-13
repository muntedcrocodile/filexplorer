package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
/** Concrete CONTROL-only once mutation owner, not a catalog/user-data capability. */
class PrivateMetadataDisposition internal constructor(private val member:PrivateIoMember,private val file:PrivateIoFile){
 private val lock=Any();private val closure=Mutex();private var attemptedRetirement=false
 private var state=PrivateDispositionState.OPENING;private var result:Outcome<Unit>?=null
 @Volatile private var acknowledgement:Outcome<Unit>?=null
 @Volatile private var thread:Thread?=null
 private var primary:Throwable?=null;private var stopped=false;private var scopeJob:CompletableJob?=null;private var task:Deferred<Unit>?=null
 internal val directory=PrivateIoResource(member.gate)
 private class Marker(val owner:PrivateMetadataDisposition):AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:CoroutineContext.Key<Marker>}
 init{member.gate.retainMetadataDisposition(this)}
 fun snapshot()=synchronized(lock){PrivateDispositionSnapshot(state,(result as? Outcome.Failed)?.failure)}
 internal fun onOperationThread()=thread===Thread.currentThread()
 internal fun verifyOriginal(actual:PrivateIoFile):Outcome<Unit> = if(actual!==file)Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign metadata owner"))else acknowledgement?:Outcome.Failed(Failure(FailureCode.IO,"Original metadata acknowledgement pending"))
 private fun unknown(t:Throwable)=synchronized(lock){if(primary==null)primary=t;state=PrivateDispositionState.UNKNOWN;result=Outcome.Failed(Failure(FailureCode.IO,"Actual private metadata disposition unconfirmed; no retry"))}
 internal suspend fun start(retain:(PrivateMetadataDisposition)->Unit):Outcome<Unit>{
  val negative=currentCoroutineContext().negativeRetirementContext()
  try{
   retain(this);synchronized(lock){check(!stopped && task==null)}
   val job=SupervisorJob();synchronized(lock){scopeJob=job};val scope=CoroutineScope(job+Dispatchers.IO)
   val actual=scope.async(negative+Marker(this),start=CoroutineStart.LAZY){
    thread=Thread.currentThread()
    try{
     synchronized(member.gate.monitor){
      check(file.member===member && file.metadataDisposition===this@PrivateMetadataDisposition);file.requireMetadataPurpose()
      member.resource.requireOpen();file.resource.requireOpen();member.gate.reserve(directory)
      synchronized(lock){check(!stopped);state=PrivateDispositionState.DISPOSING}
      nativeResult(NativePrivateIo.metadataRemove0(file.resource.token,member.resource.token,directory.token,privateComponentBytes(file.rawName)))
     }
     val d=directory.closeNow();val f=file.resource.closeNow() // Attempt OTHER resource even when first failed.
     if(d is Outcome.Failed || f is Outcome.Failed)error("Original metadata descriptor close unconfirmed")
     synchronized(member.gate.monitor){nativeResult(NativePrivateIo.metadataRetire0(file.resource.token,directory.token));synchronized(lock){state=PrivateDispositionState.DISPOSED;result=Outcome.Success(Unit)}}
    }catch(t:Throwable){directory.closeNow();file.resource.closeNow();unknown(t);if(t is CancellationException)throw t}
    finally{thread=null}
   }
   synchronized(lock){task=actual};actual.start();actual.await();closeAndJoin()
   return synchronized(lock){result?:Outcome.Failed(Failure(FailureCode.IO,"Metadata disposition result unavailable"))}
  }catch(t:Throwable){if(synchronized(lock){task==null})unknown(t)
   withContext(NonCancellable){if(closeAndJoin() is Outcome.Failed)t.addSuppressed(java.io.IOException("Original metadata disposition retained"))};throw t}
 }
 suspend fun closeAndJoin():Outcome<Unit>{
  if(onOperationThread() || currentCoroutineContext()[Marker]?.owner===this)return Outcome.Failed(Failure(FailureCode.IO,"Cannot join metadata mutation from itself"))
  return withContext(NonCancellable+Dispatchers.IO){closure.withLock{
   val actual=synchronized(lock){stopped=true;task};actual?.join();synchronized(lock){scopeJob}?.let{it.cancel();it.join()}
   val known=synchronized(lock){result?:Outcome.Failed(Failure(FailureCode.IO,"Metadata acquisition unconfirmed"))}
   if(known is Outcome.Success && !attemptedRetirement){attemptedRetirement=true
    try{member.gate.retireMetadataDisposition(this@PrivateMetadataDisposition)}catch(t:Throwable){unknown(t);synchronized(member.gate.monitor){member.gate.failedClose()};return@withLock synchronized(lock){result!!}}}
   if(known is Outcome.Success)acknowledgement=known
   known
  }}
 }
}
