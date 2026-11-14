package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*

/** One actual lease on the original stage holder, not another FD/resource owner.
 * WRITE has its own original effect entry; both entries retire only with the SAME
 * stage task/FD/registry receipt, then independent full-image metadata ACKs. */
internal class NativeLocalWriter(internal val original:NativeLocalStage):ContentWriter,AsyncContentClose{
    internal val construction=NativeStageConstruction()
    suspend fun bind(use:CapturedJobEffectUse){
        construction.start(currentCoroutineContext()[Job]);var ready=false
        try{original.reserveWriteEffect(this,use);ready=true}finally{construction.finished(ready)}
    }
    suspend fun ready(){construction.awaitReady();original.requireWriter(this)}
    override suspend fun write(buffer:ByteArray,offset:Int,length:Int)=original.writeFrom(this,buffer,offset,length)
    override suspend fun checkpoint():ObjectEvidence=original.checkpointFrom(this)
    override fun abort()=original.abort()
    override suspend fun closeAndJoin():Outcome<Unit> = original.closeAndJoin()
    override fun close()=original.close()
}

/** Pure prepublication state, shared with superclass retirement hook. Admission
 * closes atomically before taking the actual callback owner to settle; no callout
 * or wait occurs under this monitor. A callback close can never start later IO. */
internal class NativeLocalWriterAdmission{
    private var actual:NativeLocalWriter?=null
    private var stopped=false
    fun reserve(original:NativeLocalStage):NativeLocalWriter=synchronized(this){
        check(!stopped&&actual==null);NativeLocalWriter(original).also{actual=it}
    }
    fun check(writer:NativeLocalWriter?)=synchronized(this){check(!stopped&&actual===writer)}
    suspend fun beforeClose():Outcome<Unit>{
        val selected=synchronized(this){
            // A foreign synchronous hook can wait for an unrelated child. We do
            // not own/join that caller: refuse BEFORE any wait/abort/close. Its
            // original factory must settle before a subsequent close attempt.
            if(actual?.construction?.settled?.isCompleted==false)
                return Outcome.Failed(Failure(FailureCode.IO,"Native WRITE binding remains active; no close attempted"))
            stopped=true;actual
        }
        return selected?.construction?.beforeClose()?:Outcome.Success(Unit)
    }
}
