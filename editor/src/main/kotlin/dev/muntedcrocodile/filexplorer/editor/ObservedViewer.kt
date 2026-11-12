package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@JvmInline value class ObservedViewerId(val value:String) {
    init { require(UUID.fromString(value).toString()==value) }
}
enum class ObservedViewerState { OPENING, READY, READING, FINISHED, CLOSING, CLOSED, CLOSE_FAILED }
enum class ObservedViewerTermination { EOF, BYTE_LIMIT }
data class ObservedViewerReadResult(val termination:ObservedViewerTermination,val receipt:ObservedReadReceipt) {
    val complete get()=termination==ObservedViewerTermination.EOF
    init { require(receipt.eofObserved==complete) }
}
data class ObservedViewerSnapshot(val id:ObservedViewerId,val request:ObservedReadRequest,
    val state:ObservedViewerState,val observedBytes:Long,val readCalls:Long,
    val result:ObservedViewerReadResult?,val failure:Failure?) {
    override fun toString()="ObservedViewerSnapshot(id=$id, state=$state, bytes=$observedBytes)"
}

/** Exact process/runtime-owned read. One consumption only; emit is backpressured and may
 * suspend between pages without reopening or resetting the original allowance. Never save
 * authority, a snapshot, a wire-cost limit or an offset-resume token. */
class ObservedViewerSession internal constructor(val id:ObservedViewerId,val request:ObservedReadRequest,
    private val workspace:FileWorkspace,private val released:(ObservedViewerSession)->Unit) {
    private val lifecycle=Any()
    private val closure=Mutex()
    private val consumed=AtomicBoolean(false)
    private var stopping=false
    private var operation:Job?=null
    @Volatile private var reader:OwnedObservedRead?=null
    @Volatile private var state=ObservedViewerState.OPENING
    @Volatile private var bytes=0L
    @Volatile private var calls=0L
    @Volatile private var result:ObservedViewerReadResult?=null
    @Volatile private var failure:Failure?=null
    fun snapshot()=ObservedViewerSnapshot(id,request,state,bytes,calls,result,failure)
    override fun toString()="ObservedViewerSession(id=$id)"

    private suspend fun <T> active(action:suspend()->T):T=coroutineScope {
        val actual=currentCoroutineContext()[Job]!!
        synchronized(lifecycle) {
            if(stopping||operation!=null)fail(FailureCode.IO,"Observed viewer is closing or already active")
            operation=actual
        }
        try { action() } finally { synchronized(lifecycle){if(operation===actual)operation=null} }
    }
    internal suspend fun acquire()=active {
        workspace.openReadObserved(request){actual->
            check(reader==null){"Owned viewer callback repeated"}
            reader=actual // actual opening BEFORE any metadata/network/OPEN or await delivery
            val opening=actual.snapshot()
            check(opening.id==actual.id&&opening.request==request&&opening.state==ObservedReadState.OPENING&&
                opening.observedBytes==0L&&opening.readCalls==0L&&!opening.eofObserved&&opening.receipt==null)
        }.get()
        val actual=reader ?: fail(FailureCode.IO,"Owned viewer acquisition did not retain its holder")
        val ready=actual.snapshot()
        if(ready.id!=actual.id||ready.request!=request||ready.state!=ObservedReadState.OPEN||
            ready.observedBytes!=0L||ready.readCalls!=0L||ready.eofObserved||ready.receipt!=null)
            fail(FailureCode.IO,"Owned viewer did not establish an unused ready lease")
        state=ObservedViewerState.READY
    }
    private suspend fun read(buffer:ByteArray,offset:Int,length:Int,onReadBytes:(Long)->Unit):Int {
        currentCoroutineContext().ensureActive()
        require(offset>=0&&length>0&&offset<=buffer.size-length)
        val remaining=request.maxObservedBytes-bytes
        if(remaining==0L)throw ViewerSourceLimit()
        val allowed=minOf(remaining,length.toLong(),65536L).toInt()
        // Only one consumer can enter this session, and every failure consumes that one use.
        // Actual issuer reserves its own allowance before IO; unknown work is never retried.
        calls=Math.addExact(calls,1)
        val n=requireNotNull(reader).read(buffer,offset,allowed)
        if(n < -1||n==0||n>allowed)fail(FailureCode.IO,"Owned viewer reader returned invalid count; consumption stopped")
        if(n>0){bytes=Math.addExact(bytes,n.toLong());onReadBytes(bytes)}
        return n
    }
    suspend fun text(choice:EncodingChoice=EncodingChoice.AutoUnicode,onReadBytes:(Long)->Unit={},
        emit:suspend(ViewerTextChunk)->Unit):Outcome<ObservedViewerReadResult> {
        val frozen=when(choice){
            is EncodingChoice.Legacy->{if(choice.charsetName.length>128)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Encoding choice exceeds bound"));choice.copy()}
            else->choice
        }
        return consume { ViewerTextDecoder.decode(frozen,{b,o,n->read(b,o,n,onReadBytes)},emit) }
    }
    suspend fun bytes(chunkBytes:Int=65536,onReadBytes:(Long)->Unit={},emit:suspend(ByteArray)->Unit):Outcome<ObservedViewerReadResult> {
        if(chunkBytes !in 1..65536)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Viewer chunk exceeds bound"))
        return consume {
            val buffer=ByteArray(chunkBytes)
            while(true){val n=read(buffer,0,buffer.size,onReadBytes);if(n==-1)break;emit(buffer.copyOf(n))}
        }
    }
    private suspend fun consume(action:suspend()->Unit):Outcome<ObservedViewerReadResult> {
        if(!consumed.compareAndSet(false,true))return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"This viewer was consumed; new acquisition requires explicit fresh consent"))
        var primary:Throwable?=null
        var answer:Outcome<ObservedViewerReadResult>?=null
        try {
            answer=result {
                withContext(Dispatchers.IO) { active {
                    if(state!=ObservedViewerState.READY)fail(FailureCode.IO,"Observed viewer is not ready")
                    state=ObservedViewerState.READING
                    var limited=false
                    try { action() }catch(_:ViewerSourceLimit){limited=true}
                    val actual=requireNotNull(reader)
                    val receipt=actual.finish().get()
                    validate(receipt,actual,limited)
                    val completed=ObservedViewerReadResult(if(limited)ObservedViewerTermination.BYTE_LIMIT else ObservedViewerTermination.EOF,receipt)
                    result=completed;state=ObservedViewerState.FINISHED;completed
                } }
            }
            if(answer is Outcome.Failed)failure=Failure(answer.failure.code,"Observed viewer stopped; partial observations retained")
        }catch(error:Throwable){primary=error;failure=Failure(FailureCode.IO,"Observed viewer stopped; partial observations retained");throw error}
        finally {
            withContext(NonCancellable+Dispatchers.IO) {
                val settled=try{closeAndJoin()}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.IO,"Observed viewer close/join unconfirmed"))}
                if(settled is Outcome.Failed&&primary==null&&answer !is Outcome.Failed)answer=settled
            }
        }
        return requireNotNull(answer)
    }
    private fun validate(receipt:ObservedReadReceipt,actual:OwnedObservedRead,limited:Boolean) {
        if(receipt.id!=actual.id||receipt.request!=request||receipt.observedBytes!=bytes||receipt.readCalls!=calls||receipt.eofObserved==limited||
            !receipt.checks.containsAll(listOf(ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ,
                ObservedReadCheck.ACTUAL_ELIGIBILITY_ON_OWNED_READER,ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ)))
            fail(FailureCode.IO,"Owned viewer receipt lacks actual read/check correspondence")
        val before=receipt.before ?: fail(FailureCode.IO,"Owned viewer has no original eligibility observation")
        val after=receipt.after ?: fail(FailureCode.IO,"Owned viewer has no post-read observation")
        observedPathMismatch(before,request.source)?.let{throw EditorFailure(it)}
        observedPathMismatch(after,request.source,ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE in receipt.checks)?.let{throw EditorFailure(it)}
        val regular=if(request.source.interpretation==ObservedPathInterpretation.REPORTED_REGULAR_FILE)
            before.metadata.type==Metadata.Reported(EntryType.REGULAR_FILE)&&after.metadata.type==Metadata.Reported(EntryType.REGULAR_FILE)
        else before.metadata.type.valueOrNull()==EntryType.REGULAR_FILE&&after.metadata.type.valueOrNull()==EntryType.REGULAR_FILE
        if(!regular)fail(FailureCode.UNSUPPORTED,"Actual viewer eligibility is not an ordinary file")
    }
    /** Cancel/join the genuine consumer before closure; a UI acknowledgement wait is not
     * allowed to block shutdown. Only SAME holder CLOSED+Success clears retained custody.
     * Failed raw-close retry safety remains the issuer's responsibility, never an FD retry. */
    suspend fun closeAndJoin():Outcome<Unit> {
        val caller=currentCoroutineContext()[Job]
        return withContext(NonCancellable+Dispatchers.IO) { result {
            val running=synchronized(lifecycle){
                if(operation===caller)fail(FailureCode.IO,"Cannot join viewer consumer from its own callback")
                stopping=true;operation
            }
            try{reader?.abort()}catch(_:Throwable){/* signal is not closure proof */}
            running?.cancelAndJoin()
            closure.withLock {
                if(state==ObservedViewerState.CLOSED)return@withLock
                state=ObservedViewerState.CLOSING
                val actual=reader
                val settled=try { actual?.closeAndJoin() ?: Outcome.Success(Unit) }
                    catch(_:Throwable){Outcome.Failed(Failure(FailureCode.IO,"Observed viewer close/join unconfirmed"))}
                val snapshot=try{actual?.snapshot()}catch(_:Throwable){null}
                if(settled is Outcome.Failed||(actual!=null&&(snapshot?.id!=actual.id||snapshot.request!=request||snapshot.state!=ObservedReadState.CLOSED))){
                    failure=Failure(FailureCode.IO,"Observed viewer close/join requires attention; actual holder retained")
                    state=ObservedViewerState.CLOSE_FAILED;throw EditorFailure(failure!!)
                }
                state=ObservedViewerState.CLOSED;released(this@ObservedViewerSession)
            }
        } }
    }
}

/** No IO at construction. The service generation retains every opening before dispatch. */
internal class OwnedObservedViewers(private val workspace:FileWorkspace) {
    private val lock=Any()
    private var closing=false
    private val sessions=ConcurrentHashMap<ObservedViewerId,ObservedViewerSession>()
    fun snapshots():List<ObservedViewerSnapshot> = sessions.values.map{it.snapshot()}
    suspend fun close(id:ObservedViewerId):Outcome<Unit> {
        val actual=sessions[id] ?: return Outcome.Failed(Failure(FailureCode.NOT_FOUND,"Actual retained viewer is unavailable"))
        return actual.closeAndJoin()
    }
    suspend fun open(request:ObservedReadRequest,retain:(ObservedViewerSession)->Unit):Outcome<ObservedViewerSession> {
        val frozen=try{request.owned()}catch(_:IllegalArgumentException){return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Observed viewer choice exceeds bounded contract"))}
        if(frozen.maxObservedBytes==0L||frozen.offsetBytes!=0L||frozen.source.location is Location.Archive||!frozen.source.interpretation.accepts(frozen.source.location))
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Observed viewer requires positive cap and supported initial context"))
        return result {
            val session=synchronized(lock){
                if(closing)fail(FailureCode.IO,"Observed viewer service is closing")
                if(sessions.size>=16)fail(FailureCode.UNSUPPORTED,"Observed viewer ownership capacity is full")
                val id=ObservedViewerId(UUID.randomUUID().toString())
                ObservedViewerSession(id,frozen,workspace){sessions.remove(it.id,it)}.also{sessions[id]=it}
            }
            try {
                retain(session) // actual opening before first dispatcher/metadata/network/OPEN
                withContext(Dispatchers.IO){session.acquire();session}
            }catch(error:Throwable){
                withContext(NonCancellable+Dispatchers.IO){
                    try{session.closeAndJoin()}catch(_:Throwable){
                        error.addSuppressed(java.io.IOException("Observed viewer cleanup unconfirmed; actual session retained"))
                    }
                }
                throw error // actual failed closure remains in sessions; cancellation stays primary
            }
        }
    }
    suspend fun closeAndJoin():Outcome<Unit> = result {
        val all=synchronized(lock){closing=true;sessions.values.toList()}
        for(session in all)session.closeAndJoin()
        if(sessions.isNotEmpty())fail(FailureCode.IO,"Observed viewer service has unsettled actual holders")
    }
}
