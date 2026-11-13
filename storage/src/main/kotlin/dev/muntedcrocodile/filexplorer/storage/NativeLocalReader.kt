package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class NativeLocalReadBounds(val maxObservedBytes:Long=Long.MAX_VALUE,val deadlineNanos:Long=Long.MAX_VALUE){
    init{require(maxObservedBytes>=0&&deadlineNanos>0)}
}
data class NativeLocalReadProgress(val observedBytes:Long,val readCalls:Long,val eofObserved:Boolean)
/** Same actual FD/tasks; live bytes, NOT an observed/strict receipt or snapshot.
 * Optional original expectations never weaken. No pathname re-open on read. */
class NativeLocalReader internal constructor(issuer:NativeLocalIo,slot:OwnedIoRegistry.Slot,private val location:Location.Local,
    private val expected:ObjectEvidence?,offset:Long,private val bounds:NativeLocalReadBounds,closeActual:(Long)->Int):
    NativeLocalOpening(issuer,slot,location,closeActual),ContentReader,AsyncContentClose{
    private val serial=Mutex();private var resource:PrivateIoResource?=null;private var position=offset
    private var reserved=0L;@Volatile private var progress=NativeLocalReadProgress(0,0,false)
    fun progress():NativeLocalReadProgress=progress
    private fun checkpoint(){if(System.nanoTime()>=bounds.deadlineNanos)throw java.io.IOException("Native read deadline exhausted")}
    private fun validate(entry:DirectoryEntry){expected?.let{want->val actual=entry.evidence
        if((want.objectToken!=null&&want.objectToken!=actual.objectToken)||(want.revisionToken!=null&&want.revisionToken!=actual.revisionToken)||
            (want.sizeBytes !is Metadata.Unknown&&want.sizeBytes!=actual.sizeBytes)||(want.modified !is Metadata.Unknown&&want.modified!=actual.modified))
            fail(FailureCode.CHANGED,"Original available Local evidence changed")
    }}
    internal suspend fun acquire(path:ByteArray,before:()->Unit)=perform{
        checkpoint();val r=resource();resource=r;before();nativeResult(NativePrivateIo.userMetadata0(r.token,path))
        val entry=userEntry(location,r,issuer.context)
        if(entry.metadata.type.valueOrNull()!=EntryType.REGULAR_FILE)unsupported("Native bytes require an actual ordinary file")
        validate(entry);observed=entry;nativeResult(NativePrivateIo.userPromoteRead0(r.token));validate(userEntry(location,r,issuer.context));checkpoint()
    }
    override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int=serial.withLock{
        require(offset>=0&&length>=0&&offset<=buffer.size-length)
        if(length==0)return@withLock 0
        var owned:ByteArray?=null
        try{
            val result=perform{
                checkpoint();if(progress.eofObserved)return@perform -1
                val left=bounds.maxObservedBytes-reserved
                if(left<=0)throw java.io.IOException("Native read cap exhausted; EOF unknown")
                val allowed=minOf(length.toLong(),left,32768).toInt();reserved=Math.addExact(reserved,allowed.toLong())
                val output=ByteArray(allowed).also{owned=it};val r=resource!!
                validate(userEntry(location,r,issuer.context));progress=progress.copy(readCalls=Math.addExact(progress.readCalls,1))
                val n=NativePrivateIo.userRead0(r.token,output,allowed,position);if(n<0)nativeResult(-n);check(n in 0..allowed)
                position=Math.addExact(position,n.toLong());progress=progress.copy(observedBytes=Math.addExact(progress.observedBytes,n.toLong()),eofObserved=n==0)
                reserved-=allowed-n // Only accountable short-read/EOF reservations refund.
                validate(userEntry(location,r,issuer.context))
                if(expected!=null)current(location,observed!!,r)
                checkpoint();if(n==0)-1 else n
            }
            currentCoroutineContext().ensureActive()
            if(result>0)owned!!.copyInto(buffer,offset,0,result);result
        }catch(primary:Throwable){withContext(NonCancellable){if(closeAndJoin() is Outcome.Failed)primary.addSuppressed(java.io.IOException("Actual Native reader retained"))};throw primary}
        finally{owned?.fill(0)} // perform joins actual work even after discarded delivery.
    }
    /** Blocking compatibility close. Async consumers should call closeAndJoin directly.
     * No concurrent raw close or integer retry; failed close remains issuer-held. */
    override fun close(){if(onThread())throw ContentCloseException(Failure(FailureCode.IO,"Cannot close Native reader from itself"))
        when(val closed=runBlocking{closeAndJoin()}){is Outcome.Success->Unit;is Outcome.Failed->throw ContentCloseException(closed.failure)}}
}
