package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.DiskBackend
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.UUID

/** Actual controlled host files/channels. Test-only owned port; no claim of production
 * Android FD, SAF, remote or hostile concurrent ancestry guarantees. */
internal class ObservedScreenDiskBackend(val disk:DiskBackend,private val userRoot:Path):StorageBackend by disk {
    var acquisitions=0;var reads=0;var closed=0
    var written=0;var beforeWrite:(suspend()->Unit)?=null
    var supportReplacement=true
    var failClose=false;var noOpClose=false
    var beforeAcquire:(suspend()->Unit)?=null
    val live=linkedMapOf<ObservedReadId,Lease>()
    override fun observedPathCapabilities()=setOf(ObservedPathVerb.READ_OWNED,ObservedPathVerb.READ)+if(supportReplacement)setOf(ObservedPathVerb.REPLACE_FILE)else emptySet()
    override suspend fun inspect(location:Location):Outcome<DirectoryEntry> {
        val actual=disk.inspect(location)
        return if(actual is Outcome.Success&&disk.path(location).startsWith(userRoot))
            Outcome.Success(actual.value.copy(evidence=actual.value.evidence.copy(objectToken=null,revisionToken=null))) else actual
    }
    inner class Lease(val request:ObservedReadRequest):OwnedObservedRead {
        override val id=ObservedReadId(UUID.randomUUID().toString())
        var state=ObservedReadState.OPENING;var channel:FileChannel?=null
        var bytes=0L;var calls=0L;var eof=false;var before:DirectoryEntry?=null
        var receipt:ObservedReadReceipt?=null;var failure:Failure?=null
        override fun snapshot()=ObservedReadSnapshot(id,request,state,bytes,calls,eof,receipt,failure)
        override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int {
            check(state==ObservedReadState.OPEN);currentCoroutineContext().ensureActive()
            val allowed=minOf(length.toLong(),request.maxObservedBytes-bytes).toInt();check(allowed>0)
            calls++;reads++
            val n=channel!!.read(ByteBuffer.wrap(buffer,offset,allowed))
            check(n in -1..allowed&&n!=0);if(n>0)bytes+=n else eof=true
            return n
        }
        override suspend fun finish():Outcome<ObservedReadReceipt> {
            val after=(inspect(request.source.location) as Outcome.Success).value
            observedPathMismatch(after,request.source,afterRead=calls>0)?.let{return Outcome.Failed(it)}
            receipt=ObservedReadReceipt(id,request,before,after,bytes,calls,eof,listOf(
                ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ,ObservedReadCheck.ACTUAL_ELIGIBILITY_ON_OWNED_READER,
                ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ,ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE))
            state=ObservedReadState.FINISHED;return Outcome.Success(receipt!!)
        }
        override fun abort(){}
        override suspend fun closeAndJoin():Outcome<Unit> {
            if(noOpClose)return Outcome.Success(Unit)
            if(failClose){failure=Failure(FailureCode.IO,"Controlled channel remains held before raw close");state=ObservedReadState.CLOSE_FAILED;return Outcome.Failed(failure!!)}
            if(channel!=null){channel!!.close();channel=null;closed++}
            state=ObservedReadState.CLOSED;live.remove(id);return Outcome.Success(Unit)
        }
    }
    override suspend fun openReadOwnedObserved(request:ObservedReadRequest,retain:(OwnedObservedRead)->Unit):Outcome<Unit> {
        val actual=Lease(request);live[actual.id]=actual;retain(actual)
        acquisitions++;beforeAcquire?.invoke()
        val chosen=(inspect(request.source.location) as Outcome.Success).value
        observedPathMismatch(chosen,request.source)?.let{return Outcome.Failed(it)}
        check(chosen.metadata.type==Metadata.Reported(EntryType.REGULAR_FILE))
        actual.before=chosen;actual.channel=FileChannel.open(disk.path(chosen.location),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)
        actual.state=ObservedReadState.OPEN;return Outcome.Success(Unit)
    }
    // Actual legacy reported-file job IO used only by host composition tests. This does NOT
    // establish the future owned-STRICT consumer settlement/admission reservation barrier.
    override suspend fun openReadObserved(source:ObservedPathSource,offset:Long):Outcome<ContentReader> {
        require(offset==0L)
        val actual=(inspect(source.location) as Outcome.Success).value
        observedPathMismatch(actual,source)?.let{return Outcome.Failed(it)}
        val channel=FileChannel.open(disk.path(source.location),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)
        return Outcome.Success(object:ContentReader{
            override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=channel.read(ByteBuffer.wrap(buffer,offset,length))
            override fun close(){channel.close()}
        })
    }
    override suspend fun openReplaceObserved(source:ObservedPathSource):Outcome<ObservedPathWriter> {
        val actual=(inspect(source.location) as Outcome.Success).value
        observedPathMismatch(actual,source)?.let{return Outcome.Failed(it)}
        val channel=FileChannel.open(disk.path(source.location),StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)
        channel.truncate(0)
        return Outcome.Success(object:ObservedPathWriter{
            override suspend fun write(buffer:ByteArray,offset:Int,length:Int){
                beforeWrite?.invoke();val data=ByteBuffer.wrap(buffer,offset,length)
                while(data.hasRemaining())check(channel.write(data)>0)
                written+=length
            }
            override suspend fun finish():ObservedPathMutationReceipt {
                channel.force(true);channel.close()
                val after=(inspect(source.location) as Outcome.Success).value
                return ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(after.location,PathObservation.from(after)),null,
                    listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT,ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE)))
            }
            override fun close(){channel.close()}
        })
    }
}
