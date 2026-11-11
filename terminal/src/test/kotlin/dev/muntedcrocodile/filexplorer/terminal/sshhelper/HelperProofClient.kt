// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.sshhelper

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.terminal.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.IdentityHashMap

/** TEST SOURCE ONLY, private fixture registry. NOT actual PreparedSshAuthority/app routing.
 * Valid native cwd can never mint a ShellBinding, namespace token or shared tab commit here.
 */
internal class HelperProofClient(profile:SftpProfile,directory:File) {
    class Intent internal constructor(val original:HelperProofClient,val id:Long,val origin:InputOrigin) {
        var state="UNENCODED";var bytes:ByteArray?=null;var ack=false
    }
    class Cd internal constructor(val original:HelperProofClient,val id:Long,val observed:NativePosition,
        val logical:String,val physical:String,val target:String,val barrier:Long,val wire:String) {
        var state="WAITING_INPUT";var receipt:NativeFrame?=null;var finalBody:String?=null
        var ack=false;var consumed=false;val sent=CompletableDeferred<Unit>()
    }
    data class Cwd(val frame:NativeFrame,val logical:String?,val physical:String?)
    private val gate=Any()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val wire=Mutex();private var serial=0L
    private val journal=OwnerJournal(directory)
    private val journalIo=Mutex()
    private val transport=(SshHelperSubsystem.create(profile) as Outcome.Success).value
    private val decoder=H1.Decoder();private val native=NativeProtocol()
    private val nonce=ByteArray(32).also{SecureRandom().nextBytes(it)}
    @Volatile private var cap:ByteArray?=null
    private var nativeReady=false
    @Volatile var cwd:Cwd?=null;private set
    @Volatile var controlLive=true;private set
    @Volatile var readinessUnknown=false;private set
    @Volatile var transportLive=true;private set
    @Volatile var helperPid=0;private set
    @Volatile var shellPid=0;private set
    @Volatile var helperStart=0L;private set
    @Volatile var shellStart=0L;private set
    @Volatile var parentExit:Int?=null;private set
    private var nextIntent=0L;private var nextCd=0L
    private val intents=IdentityHashMap<Intent,Intent>()
    private val cd=IdentityHashMap<Cd,Cd>()
    private val originals=mutableMapOf<Long,Intent>()
    private val operations=mutableMapOf<Long,Cd>()
    private val order=ArrayDeque<Intent>()
    private var byteCount=0
    private val inputPump=Mutex()
    private val text=ByteArrayOutputStream()
    private var ingress=0
    private val history=mutableListOf<NativeFrame>()
    val nativeEvents:List<NativeFrame> get()=synchronized(gate){history.toList()}
    private var started=false
    private suspend fun record(key:String,kind:String,payload:String,stage:String,receipt:String="",consumed:Boolean=false)=journalIo.withLock {
        withContext(Dispatchers.IO){journal.put(OwnerJournal.Record(key,kind,cap?.hex()?:nonce.hex(),payload,stage,receipt,consumed))}
    }
    fun start(flags:Int=0) {
        check(!started);started=true
        scope.launch {
            try {
                record("open","H1_OPEN","fixed-subsystem", "ADMITTED_BEFORE_CONNECT")
                val result=transport.open{true};if(result!=SshHelperOpen.Accepted){lost(true);return@launch}
                scope.launch{while(isActive)when(val r=transport.read(true)){is SshReadResult.Bytes->check(r.bytes.size<=16384);else->break}} // bounded discard, never control
                scope.launch {
                    try {while(isActive)when(val r=transport.read()){
                        is SshReadResult.Bytes->decoder.accept(r.bytes){frame->runBlocking{accept(frame)}}
                        else->{lost(true);break}
                    }}catch(_:Exception){lost(true)}
                }
                send(H1.HELLO,nonce+ByteBuffer.allocate(4).putInt(flags).array())
            }catch(_:Exception){lost(true)}
        }
    }
    suspend fun awaitReady(){withTimeout(6000){while(!nativeReady||cwd?.logical==null){check(transportLive&&controlLive);delay(5)}}}
    suspend fun awaitStarted(){withTimeout(6000){while(shellPid==0){check(transportLive);delay(5)}}}
    private suspend fun send(type:Int,body:ByteArray):InputWriteOutcome=wire.withLock {
        check(serial<H1.LIMIT);val bytes=H1.encode(type,++serial,body)
        transport.write(bytes)
    }
    suspend fun rawFrameForTest(type:Int,body:ByteArray)=send(type,body)
    fun originalCapabilityForTest()=cap!!.copyOf()
    fun snapshot()=synchronized(gate){text.toString("UTF-8")}
    suspend fun expect(value:String){withTimeout(6000){while(!snapshot().contains(value)){check(transportLive);delay(5)}}}
    suspend fun pending(op:Cd){delay(100);check(synchronized(gate){cd[op]===op&&op.state in setOf("WAITING_INPUT","SENDING","SENT","QUEUED")})}
    fun status(op:Cd)=synchronized(gate){check(cd[op]===op);op.state}
    fun begin(origin:InputOrigin=InputOrigin.KEY):Intent=synchronized(gate){
        check(transportLive&&intents.size<64&&nextIntent<H1.LIMIT)
        Intent(this,++nextIntent,origin).also{intents[it]=it;originals[it.id]=it;order.addLast(it)}
    }
    fun abandon(intent:Intent)=synchronized(gate){
        check(intents[intent]===intent&&intent.state=="UNENCODED");intent.state="ABANDONED"
        scope.launch{pumpInputs()}
    }
    fun encode(intent:Intent,bytes:ByteArray) {
        synchronized(gate){
            check(intents[intent]===intent&&intent.original===this@HelperProofClient&&intent.state=="UNENCODED")
            require(bytes.size in 1..16384&&byteCount+bytes.size<=1024*1024)
            intent.bytes=bytes.copyOf();byteCount+=bytes.size;intent.state="ENCODED"
        }
        scope.launch{pumpInputs()}
    }
    private suspend fun pumpInputs()=inputPump.withLock {
        while(true){
            val intent=synchronized(gate){
                while(order.firstOrNull()?.state in setOf("ABANDONED","FULL","UNKNOWN","CONSUMED"))order.removeFirst()
                val next=order.firstOrNull()?:return@withLock
                if(next.state!="ENCODED")return@withLock
                next.state="SENDING";next
            }
            try {
                record("input:${intent.id}","H1_INPUT",intent.origin.name+":"+intent.id,"ADMITTED_BEFORE_SEND")
                val outcome=send(H1.INPUT,H1.payload(cap!!,intent.id,intent.bytes!!))
                synchronized(gate){if(intent.state=="SENDING")intent.state=if(outcome==InputWriteOutcome.Written)"SUBMITTED" else "UNKNOWN"}
                // The result reader completes actual PTY custody; no awaiting subscriber/actor freeze.
                val received=withTimeoutOrNull(1500){while(synchronized(gate){intent.state in setOf("SENDING","SUBMITTED")})delay(2);true}
                if(received==null){record("input:${intent.id}","H1_INPUT",intent.origin.name+":"+intent.id,"UNKNOWN_RECEIPT_LOST");synchronized(gate){if(intent.state in setOf("SENDING","SUBMITTED"))intent.state="UNKNOWN"}}
            }catch(_:Exception){synchronized(gate){if(intent.state!="FULL")intent.state="UNKNOWN"}}
        }
    }
    suspend fun awaitInput(intent:Intent):String {
        check(synchronized(gate){intents[intent]===intent&&intent.original===this@HelperProofClient})
        return withTimeout(6000){while(true){val state=synchronized(gate){intent.state};if(state in setOf("FULL","UNKNOWN","CONSUMED","ABANDONED"))return@withTimeout state;delay(2)};error("unreachable")}
    }
    suspend fun user(bytes:ByteArray,origin:InputOrigin=InputOrigin.KEY):Intent {
        val intent=begin(origin);encode(intent,bytes);check(awaitInput(intent)=="FULL");consumeInput(intent);return intent
    }
    suspend fun user(text:String,origin:InputOrigin=InputOrigin.KEY)=user(text.toByteArray(),origin)
    suspend fun consumeInput(intent:Intent){
        check(synchronized(gate){intents[intent]===intent&&intent.state=="FULL"})
        record("input:${intent.id}","H1_INPUT",intent.origin.name+":"+intent.id,"FINAL_BEFORE_ACK","FULL")
        synchronized(gate){intent.ack=true}
        send(H1.INPUT_ACK,H1.payload(cap!!,intent.id))
        withTimeout(6000){while(synchronized(gate){intent.state!="CONSUMED"})delay(2)}
        // Final knowledge transferred to a durable monotonic ledger tombstone; unknown cannot retire.
        journalIo.withLock{withContext(Dispatchers.IO){journal.retire("input:${intent.id}",OwnerJournal.Record("input-retired:${intent.id}","H1_INPUT",cap!!.hex(),intent.origin.name,"RETIRED","FULL",true))}}
        synchronized(gate){intents.remove(intent);originals.remove(intent.id)}
    }
    fun enqueueCd(target:String):Cd {
        val t=strictUtf8(target,2048);require(t.isNotEmpty()&&target.startsWith('/')&&'\u0000' !in target)
        val op=synchronized(gate){
            check(controlLive&&transportLive&&cd.size<16&&nextCd<H1.LIMIT)
            val current=cwd?:error("Actual cwd required");val logical=current.logical?:error("Unknown logical cwd");val physical=current.physical?:error("Unknown physical cwd")
            val at=current.frame.at;val id=++nextCd
            val body=listOf(at.owner.session.value,at.owner.context,at.owner.generation,at.epoch,at.sequence,NativeProtocol.hex(logical),NativeProtocol.hex(physical),NativeProtocol.hex(target)).joinToString(",")
            Cd(this,id,at,logical,physical,target,nextIntent,"CD_REQUEST|$id|$body").also{cd[it]=it;operations[id]=it}
        }
        scope.launch{dispatch(op)};return op
    }
    private suspend fun dispatch(op:Cd){
        try {
            journalIo.withLock { withContext(Dispatchers.IO){
                if(synchronized(gate){op.state!="LOCAL_REFUSED"})journal.put(OwnerJournal.Record("cd:${op.id}","H1_CD",cap!!.hex(),op.wire,"ADMITTED_WAITING_INPUT"))
            }}
            while(true){
                val state=synchronized(gate){
                    when {
                        op.state=="LOCAL_REFUSED"->-2
                        !controlLive||!transportLive->-3
                        intents.values.any{it.id<=op.barrier&&it.state=="UNKNOWN"}->-1
                        intents.values.any{it.id<=op.barrier&&it.state in setOf("UNENCODED","ENCODED","SENDING","SUBMITTED")}->0
                        else->1
                    }
                }
                if(state<0){
                    if(state==-1){record("cd:${op.id}","H1_CD",op.wire,"LOCAL_PRIOR_INPUT_UNKNOWN_NO_SEND");synchronized(gate){op.state="LOCAL_REFUSED"}}
                    else if(state==-3)synchronized(gate){op.state="UNKNOWN"}
                    op.sent.complete(Unit);return
                }
                if(state==1)break;delay(2)
            }
            // This local transition precedes REQUEST submission; cancel cannot get ahead of it.
            synchronized(gate){if(op.state=="LOCAL_REFUSED"){op.sent.complete(Unit);return};op.state="SENDING"}
            record("cd:${op.id}","H1_CD",op.wire,"SENDING_POSSIBLE_EFFECT")
            val result=send(H1.CONTROL,H1.payload(cap!!,op.barrier,op.wire.toByteArray()))
            synchronized(gate){if(op.state=="SENDING")op.state=if(result==InputWriteOutcome.Written)"SENT" else "UNKNOWN"}
        }catch(_:Exception){synchronized(gate){if(op.finalBody==null&&op.state!="LOCAL_REFUSED")op.state="UNKNOWN"}}
        finally{op.sent.complete(Unit)}
    }
    suspend fun cancel(op:Cd){
        val unsent=synchronized(gate){check(cd[op]===op&&op.original===this@HelperProofClient);if(op.state=="WAITING_INPUT"){op.state="LOCAL_REFUSED";true}else false}
        if(unsent){record("cd:${op.id}","H1_CD",op.wire,"LOCAL_CANCELLED_BEFORE_SEND");op.sent.complete(Unit);return}
        op.sent.await();if(!controlLive||!transportLive)return
        send(H1.CONTROL,H1.payload(cap!!,0,"CD_CANCEL|${op.id}|".toByteArray()))
    }
    suspend fun final(op:Cd):NativeFrame=withTimeout(6000){
        check(synchronized(gate){cd[op]===op&&op.original===this@HelperProofClient})
        while(true){val frame=synchronized(gate){op.receipt};if(frame!=null&&op.finalBody!=null)return@withTimeout frame;check(controlLive&&transportLive);delay(2)};error("unreachable")
    }
    suspend fun consume(op:Cd){
        val body=synchronized(gate){check(controlLive&&transportLive&&cd[op]===op&&op.finalBody!=null);op.ack=true;op.finalBody!!}
        record("cd:${op.id}","H1_CD",op.wire,"FINAL_BEFORE_CONSUME",body)
        send(H1.CONTROL,H1.payload(cap!!,0,"CD_ACK|${op.id}|$body".toByteArray()))
        withTimeout(6000){while(synchronized(gate){!op.consumed}){check(controlLive);delay(2)}}
    }
    suspend fun retire(op:Cd):String {
        val body=synchronized(gate){check(cd[op]===op&&op.consumed&&op.finalBody!=null);op.finalBody!!}
        journalIo.withLock{withContext(Dispatchers.IO){journal.retire("cd:${op.id}",OwnerJournal.Record("cd-retired:${op.id}","H1_CD",cap!!.hex(),op.wire,"RETIRED",body,true))}}
        synchronized(gate){cd.remove(op);operations.remove(op.id)};return body
    }
    suspend fun retireRefused(op:Cd):String {
        val state=synchronized(gate){check(cd[op]===op&&op.state in setOf("LOCAL_REFUSED","REJECTED")&&op.finalBody==null);op.state}
        op.sent.await();record("cd:${op.id}","H1_CD",op.wire,state,state,true)
        journalIo.withLock{withContext(Dispatchers.IO){journal.retire("cd:${op.id}",OwnerJournal.Record("cd-retired:${op.id}","H1_CD",cap!!.hex(),op.wire,"RETIRED",state,true))}}
        synchronized(gate){cd.remove(op);operations.remove(op.id)};return state
    }
    suspend fun resize(rows:Int,columns:Int){require(rows in 1..65535&&columns in 1..65535);send(H1.RESIZE,H1.payload(cap!!,tail=ByteBuffer.allocate(8).putShort(rows.toShort()).putShort(columns.toShort()).putShort(0).putShort(0).array()))}
    suspend fun testLoseControl(){send(H1.TEST_CONTROL_LOSS,H1.payload(cap!!))}
    fun mapping(anyGrant:Any?):Outcome<Nothing> = Outcome.Failed(Failure(if(anyGrant==null)FailureCode.UNSUPPORTED else FailureCode.DENIED,"PATH_UNMAPPED: no actual prepared issuer/namespace witness in H1"))
    private suspend fun accept(frame:HelperFrame){
        check(++ingress<=2048) // explicit proof resource bound, no silent authoritative eviction
        when(frame.type){
            H1.HELLO_REPLY->{check(cap==null&&frame.body.copyOfRange(0,32).contentEquals(nonce));cap=frame.body.copyOfRange(32,64);record("open","H1_OPEN","fixed-subsystem","START_BEFORE_SEND");send(H1.START,H1.payload(cap!!,tail=ByteBuffer.allocate(8).putShort(24).putShort(80).putShort(0).putShort(0).array()))}
            H1.START_RESULT->{checkCapability(frame.body);helperPid=ByteBuffer.wrap(frame.body,32,4).int;shellPid=ByteBuffer.wrap(frame.body,36,4).int;helperStart=H1.long(frame.body,40);shellStart=H1.long(frame.body,48);check(helperPid>0&&shellPid>0&&helperStart>0&&shellStart>0)}
            H1.DATA->synchronized(gate){check(text.size()+frame.body.size<=256*1024);text.write(frame.body)}
            H1.NATIVE->if(controlLive)try{acceptNative(frame.body)}catch(_:Exception){lost(false)}
            H1.INPUT_RESULT->{
                checkCapability(frame.body);val intent=synchronized(gate){originals[H1.long(frame.body,32)]?:error("Unknown input receipt")}
                val state=when(frame.body[40].toInt()){1->"FULL";2->"UNKNOWN";else->error("Input effect kind")}
                synchronized(gate){check(intent.state in setOf("SENDING","SUBMITTED","UNKNOWN",state))}
                record("input:${intent.id}","H1_INPUT",intent.origin.name+":"+intent.id,"FINAL",state)
                synchronized(gate){intent.state=state}
            }
            H1.INPUT_CONSUMED->{
                checkCapability(frame.body);val intent=synchronized(gate){originals[H1.long(frame.body,32)]?:error("Unknown input consume")}
                check(intent.ack&&intent.state=="FULL");record("input:${intent.id}","H1_INPUT",intent.origin.name+":"+intent.id,"CONSUMED","FULL",true)
                synchronized(gate){intent.bytes?.fill(0);byteCount-=intent.bytes!!.size;intent.bytes=null;intent.state="CONSUMED"}
            }
            H1.CONTROL_RESULT->{checkCapability(frame.body);val op=synchronized(gate){operations[H1.long(frame.body,32)]?:error("Unknown local control report")};val reason=frame.body.copyOfRange(40,frame.body.size).toString(Charsets.US_ASCII);check(reason in setOf("LOCAL_PRIOR_INPUT_UNKNOWN_NO_SEND","LOCAL_CANCELLED_BEFORE_SEND","LOCAL_CONTROL_UNAVAILABLE_NO_SEND","LOCAL_WRONG_NATIVE_CONTEXT_NO_SEND","LOCAL_CONTROL_CAPACITY_NO_SEND"));record("cd:${op.id}","H1_CD",op.wire,reason);synchronized(gate){if(op.finalBody==null)op.state="LOCAL_REFUSED"}}
            H1.CONTROL_LOST->lost(false)
            H1.EXIT->{checkCapability(frame.body);parentExit=ByteBuffer.wrap(frame.body,33,4).int} // observed parent only, not descendants
            H1.ERROR->throw IOException("Bounded H1 protocol refusal")
            H1.RESIZE_RESULT->{checkCapability(frame.body);check(frame.body[32].toInt() in 0..1)}
            else->error("Unexpected H1 frame")
        }
    }
    private fun checkCapability(body:ByteArray){check(body.size>=32&&body.copyOfRange(0,32).contentEquals(cap!!))}
    private suspend fun acceptNative(bytes:ByteArray){
        val frame=native.parse(bytes)
        when(frame.kind){
            "READY"->{check(!nativeReady&&frame.body=="5.9.2-native7");nativeReady=true}
            "CWD","CWD_QUERY"->{val f=frame.body.split(',');check(f.size==4);val l=NativeProtocol.path(f[2],f[1]!="KNOWN");val p=NativeProtocol.path(f[3],f[1]!="KNOWN");check(f[1] in setOf("KNOWN","PHYSICAL_ONLY","UNKNOWN","TOO_LONG","UNREPRESENTABLE"));check(f[1]=="KNOWN"||l==null);cwd=Cwd(frame,l,p)}
            "CD_QUEUED","CD_RESULT","CD_TOO_LATE","CD_CONSUMED"->{
                val op=synchronized(gate){operations[frame.id]?:error("Foreign native result")};val f=frame.body.split(',');check(f.size==16)
                check(f[2].toLong()==op.observed.owner.context&&f[3].toLong()==op.observed.owner.generation&&f[4].toLong()==op.observed.epoch&&f[5].toLong()==op.observed.sequence&&NativeProtocol.path(f[15])==op.target)
                val nums=(6..11).map{f[it].toLong()};check(nums.all{it in 0..H1.LIMIT})
                val effected=f[0] in setOf("APPLIED","FAILED")
                if(effected){check(nums[0]>=op.observed.epoch&&nums[1]>=op.observed.sequence&&nums[2]>=nums[0]&&nums[3]>nums[2]&&nums[4]>=nums[1]&&nums[4]<frame.at.sequence);check((f[0]=="APPLIED"&&f[1]=="CD_APPLIED"&&nums[5]==0L)||(f[0]=="FAILED"&&f[1]=="CD_FAILED"&&nums[5]>0));if(op.finalBody==null){check(frame.at.epoch==nums[3]&&frame.at.sequence==nums[4]+1)}}
                else{check(f[0] in setOf("QUEUED","CANCELLED","REJECTED"));check(nums.drop(2).all{it==0L});check(when(f[0]){"QUEUED"->f[1]=="NO_EFFECT";"CANCELLED"->f[1]=="CANCELLED_BEFORE_EFFECT";else->f[1] in setOf("STALE_OWNER","SOURCE_CWD_CHANGED")})}
                check(f[12] in setOf("KNOWN","PHYSICAL_ONLY","UNKNOWN","TOO_LONG","UNREPRESENTABLE"));val resultLogical=NativeProtocol.path(f[13],f[12]!="KNOWN");NativeProtocol.path(f[14],f[12]!="KNOWN");check(f[12]=="KNOWN"||resultLogical==null)
                if(op.finalBody!=null)check(op.finalBody==frame.body)
                if(frame.kind=="CD_CONSUMED"){check(op.ack&&op.finalBody==frame.body);record("cd:${op.id}","H1_CD",op.wire,"CONSUMED",frame.body,true);synchronized(gate){op.consumed=true}}
                else if(f[0]=="QUEUED"){check(op.finalBody==null);synchronized(gate){op.state="QUEUED"}}
                else{record("cd:${op.id}","H1_CD",op.wire,"FINAL",frame.body);synchronized(gate){op.receipt=frame;op.finalBody=frame.body;op.state="FINAL"}}
            }
            "UNKNOWN"->{
                val op=synchronized(gate){operations[frame.id]?:error("Unknown readiness request")}
                check(frame.body.isEmpty()&&op.finalBody==null&&frame.at.owner==op.observed.owner)
                readinessUnknown=true // still queued; neither a final outcome nor SAFE
            }
            "CD_STALE_ADMISSION","CD_MAPPING_CHANGED","CD_SLOT_BUSY","CD_BUSY","CD_INVALID","CD_STALE","CD_CONFLICT"->{val op=synchronized(gate){operations[frame.id]?:error("Unknown rejection")};check(frame.body.isEmpty());if(op.finalBody==null){record("cd:${op.id}","H1_CD",op.wire,"REJECTED_NO_EFFECT",frame.kind);synchronized(gate){op.state="REJECTED"}}}
            else->throw IOException("Unsupported native event")
        }
        native.commit(frame);synchronized(gate){check(history.size<512);history.add(frame)}
    }
    private suspend fun lost(full:Boolean){
        controlLive=false;if(full)transportLive=false
        val pending=synchronized(gate){cd.values.filter{it.finalBody==null&&it.state!="LOCAL_REFUSED"}.onEach{it.state="UNKNOWN"}}
        for(op in pending)runCatching{record("cd:${op.id}","H1_CD",op.wire,"UNKNOWN")}
        if(full){synchronized(gate){intents.values.filter{it.state !in setOf("FULL","CONSUMED","ABANDONED")}.forEach{it.state="UNKNOWN"}};transport.abortSocketFirst()}
    }
    fun journalMetadata()=journal.snapshot()
    /** Caller must explicitly terminate/reap its exact fixture processes FIRST. */
    suspend fun disposeTestAfterOwnedTermination(){transport.abortSocketFirst();withTimeout(4000){scope.coroutineContext[Job]!!.cancelAndJoin()};journalIo.withLock{journal.close()}}
    private fun ByteArray.hex()=joinToString(""){"%02x".format(it.toInt() and 255)}
}
