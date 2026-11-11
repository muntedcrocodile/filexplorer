// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.sshhelper

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.terminal.OwnerJournal
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class HelperProofTest {
    private fun raw(type:Int,serial:Long,payload:ByteArray)=ByteBuffer.allocate(20+payload.size).put("FXH1".toByteArray()).putShort(1).putShort(type.toShort()).putInt(payload.size).putLong(serial).put(payload).array()
    @Test fun fragmentedFramesAreOrderedAndChildFrameBytesRemainData(){
        val frames=mutableListOf<HelperFrame>();val decoder=H1.Decoder()
        val forged=raw(H1.NATIVE,1,"READY|forged-child".toByteArray());val bytes=raw(H1.HELLO_REPLY,1,ByteArray(64))+raw(H1.DATA,2,forged)
        for(b in bytes)decoder.accept(byteArrayOf(b)){frames.add(it)}
        assertEquals(listOf(H1.HELLO_REPLY,H1.DATA),frames.map{it.type});assertArrayEquals(forged,frames[1].body)
    }
    @Test fun malformedHeaderTypeUnsignedLengthAndSerialRefuseBeforeAllocationAndNeverResync(){
        for(mutator in listOf<(ByteArray)->Unit>({it[0]=0},{ByteBuffer.wrap(it).putShort(4,2)},{ByteBuffer.wrap(it).putShort(6,999)},{ByteBuffer.wrap(it).putInt(8,Int.MAX_VALUE)},{ByteBuffer.wrap(it).putInt(8,-1)},{ByteBuffer.wrap(it).putLong(12,2)})){
            val decoder=H1.Decoder();val bad=raw(H1.HELLO_REPLY,1,ByteArray(64)).copyOf(20);mutator(bad)
            try{decoder.accept(bad){fail("Malformed header cannot emit")};fail("Header must fail")}catch(_:IOException){}
            try{decoder.accept(raw(H1.HELLO_REPLY,1,ByteArray(64))){fail("No resync")};fail("Lost is sticky")}catch(_:IOException){}
        }
    }
    @Test fun journalCorruptionAndUnconsumedUnknownCannotResetOrRetire(){
        val root=Files.createTempDirectory("h1-journal-").toFile();val dir=File(root,"private")
        try{
            OwnerJournal(dir).use{j->j.put(OwnerJournal.Record("op","CD","incarnation","target metadata only","UNKNOWN"));try{j.retire("op",OwnerJournal.Record("retired","CD","incarnation","","DONE"));fail("UNKNOWN held")}catch(_:IOException){}}
            File(dir,"owner-v1.bin").appendBytes(byteArrayOf(0))
            try{OwnerJournal(dir).close();fail("Corruption cannot reset")}catch(_:IOException){}
        }finally{root.deleteRecursively()}
    }
    private fun profile():SftpProfile {
        val path=System.getenv("FILEXPLORER_FIXTURE_STATE");assumeTrue(!path.isNullOrEmpty());val state=File(path!!)
        return SftpProfile(RemoteEndpoint(EndpointId("h1-unmapped-fixture"),RemoteProtocol.SFTP,"127.0.0.1",22222),"fixture",
            listOf(SftpHostKey.fromOpenSshPublicKey(File(state,"trust/ssh-host.pub").readText())),SftpCredentials{SftpCredential.Password(File(state,"secrets/password").readText().trim().toCharArray())},3000)
    }
    /** Test-only identity-bounded owned fixture termination, never production lifecycle API.
     * No process-name search/kill outside this exact helper/session's kernel identities.
     */
    private suspend fun finish(c:HelperProofClient){
        check(c.helperPid>0&&c.shellPid>0&&c.helperStart>0&&c.shellStart>0){"Unknown fixture identities; refuse guessed cleanup"}
        val script="""
import os,signal,sys,time
hp,cp,hs,cs=map(int,sys.argv[1:]);uid=1000
def identity(pid):
 try:
  raw=open('/proc/%d/stat'%pid).read();a=raw[raw.rfind(')')+2:].split()
  return (int(a[19]),int(a[1]),int(a[3]),a[0])
 except FileNotFoundError:return None
for pid,start in [(hp,hs),(cp,cs)]:
 a=identity(pid)
 if a is not None:
  assert a[0]==start,'Refuse reused PID'
  assert os.stat('/proc/%d'%pid).st_uid==uid,'Refuse foreign UID'
a=identity(hp)
if a is not None:
 cmd=open('/proc/%d/cmdline'%hp,'rb').read().split(b'\0')
 assert cmd[0]==b'/opt/filexplorer-h1/bin/helper','Refuse unrelated helper'
# Explicit fixture owns its shell's session and fixed controlled descendants only.
owned={}
entries=[n for n in os.listdir('/proc') if n.isdigit()];assert len(entries)<4096
for name in entries:
 pid=int(name);a=identity(pid)
 if a is not None and (a[2]==cp or pid==hp):
  assert os.stat('/proc/%d'%pid).st_uid==uid,'Refuse unexpected session member'
  owned[pid]=a[0]
def remains(include_helper):
 result=[]
 for pid,start in owned.items():
  if not include_helper and pid==hp:continue
  a=identity(pid)
  if a is not None and a[0]==start:result.append((pid,a))
 return result
for sig in [signal.SIGTERM,signal.SIGKILL]:
 for pid,a in remains(False):
  if a[3]!='Z':
   try:os.kill(pid,sig)
   except ProcessLookupError:pass
 end=time.monotonic()+1
 while time.monotonic()<end and remains(False):time.sleep(.01)
assert not remains(False),'Uncertain child/session reap; hold helper'
# Let helper reap its direct shell and exit naturally before explicit fixture termination.
end=time.monotonic()+1
while time.monotonic()<end and remains(True):time.sleep(.01)
for pid,a in remains(True):
 assert pid==hp,'Uncertain survivor'
 try:os.kill(pid,signal.SIGTERM)
 except ProcessLookupError:pass
end=time.monotonic()+1
while time.monotonic()<end and remains(True):time.sleep(.01)
assert not remains(True),'Uncertain helper reap'
print('exact H1 fixture members terminated and absent after parent/init reap')
""".trimIndent()
        val proc=ProcessBuilder("docker","exec","fx-proto-c7fc00511cba-ssh-1","python3","-c",script,c.helperPid.toString(),c.shellPid.toString(),c.helperStart.toString(),c.shellStart.toString()).redirectErrorStream(true).start()
        check(proc.waitFor(5,TimeUnit.SECONDS)&&proc.exitValue()==0){"Exact fixture cleanup refused: "+proc.inputStream.readBytes().toString(Charsets.UTF_8).take(800)}
        c.disposeTestAfterOwnedTermination()
    }
    private suspend fun fixture(flags:Int=0,body:suspend(HelperProofClient)->Unit){
        val p=profile();val root=Files.createTempDirectory("h1-host-").toFile();val c=HelperProofClient(p,File(root,"journal"))
        try{c.start(flags);c.awaitStarted();if(flags and 32==0)c.awaitReady();body(c)}
        finally{finish(c);root.deleteRecursively()}
    }
    private fun q(text:String)="'"+text.replace("'","'\"'\"'")+"'"
    @Test fun actualNativeCdWaitsForBuiltinReadAndPreservesVariablesFunctionsJobsAndLiteralPaths()=runBlocking {
        fixture{c->
            val target="/data/h1 'quoted' 日本🙂\nline"
            c.user("mkdir -p -- ${q(target)}; FX_H1=alive; fx_h1(){ printf 'FUNC_OK\\n'; }; sleep 30 & FX_JOB=\$!; printf 'READ_READY\\n'; IFS= read -r value; printf 'READ:%s:%s\\n' \"\$value\" \"\$PWD\"\r")
            c.expect("READ_READY\r\n");val op=c.enqueueCd(target);c.pending(op)
            c.user("literal \$(not-executed) 'quotes' 日本🙂\r",InputOrigin.IME);c.expect("READ:literal \$(not-executed) 'quotes' 日本🙂:/data\r\n")
            val receipt=c.final(op);assertEquals("APPLIED",receipt.body.substringBefore(','));assertEquals(target,c.cwd!!.logical)
            c.user("fx_h1; kill -0 \$FX_JOB && printf 'JOB_ALIVE\\n'; kill \$FX_JOB; wait \$FX_JOB; printf 'KEEP:%s:%s\\n' \"\$FX_H1\" \"\$PWD\"\r")
            c.expect("FUNC_OK\r\n");c.expect("JOB_ALIVE\r\n");c.expect("KEEP:alive:"+target.replace("\n","\r\n")+"\r\n")
            c.consume(op);assertTrue(c.retire(op).startsWith("APPLIED,"))
            assertTrue(c.mapping(null) is Outcome.Failed);assertEquals(FailureCode.DENIED,(c.mapping(Any()) as Outcome.Failed).failure.code)
        }
    }
    @Test fun realInputResultBarrierHoldsUnencodedPriorIntentWhileLaterAllOriginsRemainOriginal()=runBlocking {
        fixture{c->
            val blocked=c.begin(InputOrigin.PASTE);val op=c.enqueueCd("/data/space dir");c.pending(op)
            for(origin in InputOrigin.entries){val later=c.begin(origin);c.encode(later,"printf 'ORIGIN_${origin.name}:%s\\n' \"\$PWD\"\r".toByteArray())}
            delay(80);assertEquals("WAITING_INPUT",c.status(op))
            c.encode(blocked,"printf 'PRIOR:%s\\n' \"\$PWD\"\r".toByteArray());assertEquals("FULL",c.awaitInput(blocked))
            c.expect("PRIOR:/data\r\n");c.final(op)
            // Later input can legitimately linearize before OR after cd, but stays this actual PTY.
            for(origin in InputOrigin.entries)c.expect("ORIGIN_${origin.name}:")
            c.consumeInput(blocked);c.consume(op)
        }
    }
    @Test fun localCancelCannotOvertakeUnsentRequestAndDefinitiveAbandonAllowsNextCd()=runBlocking {
        fixture{c->
            val blocked=c.begin();val op=c.enqueueCd("/data/space dir");c.pending(op);c.cancel(op)
            assertEquals("LOCAL_REFUSED",c.status(op));c.abandon(blocked);delay(80)
            assertTrue(c.nativeEvents.none{it.id==op.id&&it.kind.startsWith("CD_")});assertEquals("/data",c.cwd!!.logical)
            val next=c.enqueueCd("/data/space dir");c.final(next);c.consume(next)
            assertTrue(c.journalMetadata().any{it.key=="cd:${op.id}"&&it.stage=="LOCAL_CANCELLED_BEFORE_SEND"})
        }
    }
    @Test fun prefixViDeleteOperatorAndEmptySearchStayPendingUntilActualEditorStateCompletes()=runBlocking {
        for(mode in listOf("prefix","vi","search"))fixture{c->
            c.user(if(mode=="vi")"bindkey -v; printf 'MODE_READY\\n'\r" else "bindkey -e; bindkey '^Xa' self-insert; printf 'MODE_READY\\n'\r");c.expect("MODE_READY\r\n")
            c.user(when(mode){"prefix"->byteArrayOf(24);"vi"->byteArrayOf(27,100);else->byteArrayOf(18)})
            delay(30);val op=c.enqueueCd("/data/space dir");c.pending(op)
            c.user(when(mode){"prefix"->byteArrayOf(97,127);"vi"->byteArrayOf(119);else->byteArrayOf(7)})
            c.final(op);c.consume(op)
        }
    }
    @Test fun controlLossAfterActualCdKeepsUnknownReceiptAndActualRawForegroundInputLive()=runBlocking {
        fixture(16){c->
            val op=c.enqueueCd("/data/space dir");withTimeout(5000){while(c.controlLive)delay(5)}
            assertEquals("UNKNOWN",c.status(op));assertEquals("/data/space dir",c.cwd!!.logical)
            c.user("printf 'CONTROL_LOST_INPUT:%s\\n' \"\$PWD\"\r");c.expect("CONTROL_LOST_INPUT:/data/space dir\r\n")
            assertTrue(c.journalMetadata().any{it.key=="cd:${op.id}"&&it.stage=="UNKNOWN"})
            try{c.consume(op);fail("No fabricated receipt")}catch(_:IllegalStateException){}
        }
    }
    @Test fun lostInputReceiptAndActualPartialWriteNeverReleaseDirectoryBarrierOrReplayBytes()=runBlocking {
        fixture(1){c->
            val ticket=c.begin();c.encode(ticket,"printf 'INPUT_ONCE\\n'\r".toByteArray());assertEquals("UNKNOWN",c.awaitInput(ticket))
            val op=c.enqueueCd("/data/space dir");withTimeout(3000){while(c.status(op)=="WAITING_INPUT")delay(5)}
            assertEquals("LOCAL_REFUSED",c.status(op));assertEquals("/data",c.cwd!!.logical)
            c.user("printf 'LATER_INPUT_LIVE\\n'\r");c.expect("LATER_INPUT_LIVE\r\n")
        }
        fixture{c->
            c.user("printf 'SLEEP_READY\\n'; sleep 20\r");c.expect("SLEEP_READY\r\n")
            var uncertain:HelperProofClient.Intent?=null
            for(i in 0 until 16){val t=c.begin();c.encode(t,ByteArray(16384){88});if(c.awaitInput(t)=="UNKNOWN"){uncertain=t;break}}
            assertNotNull("Real nonblocking PTY pressure must become UNKNOWN",uncertain)
            val op=c.enqueueCd("/data/space dir");withTimeout(3000){while(c.status(op)=="WAITING_INPUT")delay(5)};assertEquals("LOCAL_REFUSED",c.status(op))
            assertTrue(c.nativeEvents.none{it.id==op.id&&it.kind.startsWith("CD_")})
        }
    }
    @Test fun wrongNativeSenderIsKernelRejectedAndItsForgedReadyNeverAuthorizesControl()=runBlocking {
        fixture(32){c->withTimeout(5000){while(c.controlLive)delay(5)};assertTrue(c.nativeEvents.isEmpty());c.user("printf 'FORGED_SENDER_RAW_LIVE\\n'\r");c.expect("FORGED_SENDER_RAW_LIVE\r\n");assertTrue(c.mapping(Any()) is Outcome.Failed)}
    }
    @Test fun originalSessionCapabilitiesCannotFlushThroughAnotherHandleAndFdChildrenCannotPublish()=runBlocking {
        fixture{a->fixture{b->
            val intent=a.begin();try{b.encode(intent,"wrong".toByteArray());fail("Original capability required")}catch(_:IllegalStateException){};a.abandon(intent)
            a.user("python3 -c 'import os,socket; print(\"CHILD_SOCKET_FDS:\"+str(sum(1 for n in os.listdir(\"/proc/self/fd\") if os.path.exists(\"/proc/self/fd/\"+n) and os.readlink(\"/proc/self/fd/\"+n).startswith(\"socket:\"))))'\r")
            a.expect("CHILD_SOCKET_FDS:0\r\n");b.user("printf 'OTHER_HANDLE_LIVE\\n'\r");b.expect("OTHER_HANDLE_LIVE\r\n")
        }}
    }
    @Test fun historicalDuplicateFailureSlotPressureAndLateCancelDoNotReplaceNewerCwd()=runBlocking {
        fixture{c->
            val missing=c.enqueueCd("/data/definitely-absent-h1");assertTrue(c.final(missing).body.startsWith("FAILED,CD_FAILED,"));assertEquals("/data",c.cwd!!.logical);c.consume(missing);c.retire(missing)
            val op=c.enqueueCd("/data/space dir");val original=c.final(op).body
            val pressure=c.enqueueCd("/data");withTimeout(3000){while(c.status(pressure)!="REJECTED")delay(5)};c.retireRefused(pressure)
            c.user("cd /data; printf 'NEWER_CWD:%s\\n' \"\$PWD\"\r");c.expect("NEWER_CWD:/data\r\n")
            c.rawFrameForTest(H1.CONTROL,H1.payload(c.originalCapabilityForTest(),op.barrier,op.wire.toByteArray()))
            c.cancel(op);delay(80);assertEquals(original,c.final(op).body);assertEquals("/data",c.cwd!!.logical)
            val conflict=op.wire+"00";c.rawFrameForTest(H1.CONTROL,H1.payload(c.originalCapabilityForTest(),op.barrier,conflict.toByteArray()));delay(50)
            assertEquals(original,c.final(op).body);c.consume(op);c.retire(op)
        }
    }
    @Test fun queuedNativeCancelAndUnknownReadinessRemainNoEffectWithOrdinaryInputLive()=runBlocking {
        for(flags in listOf(0,8))fixture(flags){c->
            if(flags==0)c.user("printf 'PARTIAL'")
            val op=c.enqueueCd("/data/space dir");c.pending(op);c.cancel(op)
            assertTrue(c.final(op).body.startsWith("CANCELLED,"));assertEquals("/data",c.cwd!!.logical)
            if(flags==0)c.user("\r")
            c.user("printf 'AFTER_CANCEL:%s\\n' \"\$PWD\"\r");c.expect("AFTER_CANCEL:/data\r\n");c.consume(op)
        }
    }
    @Test fun realInnerPtyRawBytesAndResizeContinueWhileDirectoryWaits()=runBlocking {
        fixture{c->
            val code="import os,tty,termios,signal; old=termios.tcgetattr(0); tty.setraw(0); signal.signal(signal.SIGWINCH,lambda *a:print('WINCH:'+str(termios.tcgetwinsize(0)),flush=True)); print('RAW_READY',flush=True); data=b''; exec(\"while len(data)<10: data+=os.read(0,10-len(data))\"); termios.tcsetattr(0,termios.TCSANOW,old); print('RAW:'+data.hex()+':'+os.getcwd(),flush=True)"
            c.user("python3 -c "+q(code)+"; printf 'TRAILING:%s\\n' \"\$PWD\"\r");c.expect("RAW_READY\n")
            val op=c.enqueueCd("/data/space dir");c.pending(op);c.resize(31,101);c.expect("WINCH:(31, 101)\n")
            c.user(byteArrayOf(65,3,0,27,90)+"🙂".toByteArray()+byteArrayOf(66),InputOrigin.TERMINAL_RESPONSE)
            c.expect("RAW:4103001b5af09f998242:/data\r\n");c.expect("TRAILING:/data\r\n");c.final(op);c.consume(op)
        }
    }
    @Test fun lostConsumeKeepsKnownFinalButRefusesRetirementAndDoesNotReplayCd()=runBlocking {
        fixture(64){c->
            val op=c.enqueueCd("/data/space dir");val final=c.final(op).body
            val waiter=async{runCatching{c.consume(op)}};delay(100);c.testLoseControl();waiter.await()
            assertFalse(op.consumed);assertEquals(final,c.final(op).body);assertEquals("FINAL",c.status(op))
            try{c.retire(op);fail("Lost consume must hold")}catch(_:IllegalStateException){}
            c.user("printf 'LOST_ACK_INPUT:%s\\n' \"\$PWD\"\r");c.expect("LOST_ACK_INPUT:/data/space dir\r\n")
            assertTrue(c.journalMetadata().any{it.key=="cd:${op.id}"&&!it.consumed&&it.receipt==final})
        }
    }
    @Test fun actualInputDuplicateDoesNotWriteAgainAndCrossContextFrameQuarantinesAuthority()=runBlocking {
        fixture{c->
            val bytes="printf 'DUP_ONCE\\n'\r".toByteArray();val t=c.begin();c.encode(t,bytes);assertEquals("FULL",c.awaitInput(t))
            c.rawFrameForTest(H1.INPUT,H1.payload(c.originalCapabilityForTest(),t.id,bytes));c.expect("DUP_ONCE\r\n");delay(80)
            assertEquals(1,Regex("DUP_ONCE\\r\\n").findAll(c.snapshot()).count());c.consumeInput(t)
            val wrong=c.originalCapabilityForTest().also{it[0]=(it[0].toInt() xor 1).toByte()}
            c.rawFrameForTest(H1.RESIZE,H1.payload(wrong,tail=ByteBuffer.allocate(8).putShort(24).putShort(80).putShort(0).putShort(0).array()))
            withTimeout(4000){while(c.transportLive)delay(5)};assertFalse(c.controlLive)
            assertTrue(c.mapping(Any()) is Outcome.Failed)
        }
    }

}
