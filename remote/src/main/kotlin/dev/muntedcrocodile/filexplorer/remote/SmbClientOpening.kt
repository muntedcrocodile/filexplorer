package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import java.io.IOException

/** Constructor custody only. The canonical backend owner retains the actual producer
 * task. This object captures real socket/state/client refs before getters or return;
 * a sealed constructor or absence of a ref never certifies successful retirement. */
internal class SmbClientOpening {
    private val lock=Any()
    private val sealed=CompletableDeferred<Unit>()
    private val rawDone=CompletableDeferred<Unit>()
    private var begun=false;private var constructing=false;private var returned=false
    private var stopped=false;private var failed=false;private var nativeAttempt=false
    private var raw:OwnedSmbSocket?=null;private var state:SmbOwnedState?=null;private var client:SmbConnection?=null
    fun begin():Boolean=synchronized(lock){
        check(!begun)
        if(stopped)false else{begun=true;constructing=true;true}
    }
    fun noAllocation(){synchronized(lock){check(!begun);returned=true};sealed.complete(Unit)}
    fun captureSocket(actual:OwnedSmbSocket){synchronized(lock){check(begun&&raw==null);raw=actual}}
    fun captureState(actual:SmbOwnedState){val close=synchronized(lock){check(begun&&state==null&&actual.socket===raw);state=actual;stopped};if(close)actual.close()}
    fun captureClient(actual:SmbConnection){val close=synchronized(lock){check(begun&&client==null);client=actual;stopped};if(close){synchronized(lock){state}?.close();throw IOException("Actual SMB opening stopped")}}
    fun returned(actual:SmbConnection){synchronized(lock){check(client===actual);returned=true}}
    fun failed(){synchronized(lock){failed=true}}
    fun seal(){synchronized(lock){constructing=false};sealed.complete(Unit)}
    fun requestClose(){val actual=synchronized(lock){
        stopped=true
        // The constructor's begin gate now refuses before allocating anything. The
        // enclosing canonical owner STILL joins its actual producer before retirement.
        if(!begun){returned=true;sealed.complete(Unit)}
        state
    };actual?.close()}
    suspend fun retire(){
        requestClose();sealed.await()
        val captured=synchronized(lock){Triple(state,raw,client)}
        if(captured.first!=null){
            val actual=captured.first!!;val result=actual.awaitRetirement()
            if(!result.retired||result.rawClose!=OwnedSmbSocket.RawClose.CONFIRMED||result.calls!=0||result.nativeOutputCalls!=0||result.heldResults!=0||!result.cleanupComplete||result.failed)
                throw IOException("Actual SMB opening retirement unconfirmed")
        }else if(captured.second!=null){
            val actual=captured.second!!
            val start=synchronized(lock){if(nativeAttempt)false else{nativeAttempt=true;true}}
            if(start)try{withContext(NonCancellable+Dispatchers.IO){actual.close()}}catch(_:Throwable){synchronized(lock){failed=true}}finally{rawDone.complete(Unit)}
            rawDone.await()
            // Pre-state construction was interrupted; actual raw closure alone does not
            // establish complete Java/library acquisition. Preserve the original graph.
            throw IOException("Partial SMB state construction remains held")
        }
        if(synchronized(lock){failed||constructing||!returned||begun&&captured.third==null})
            throw IOException("Actual SMB constructor outcome remains held")
    }
}
