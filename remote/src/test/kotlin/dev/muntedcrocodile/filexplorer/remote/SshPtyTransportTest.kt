// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.security.Security
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Actual owned OpenSSH fixture, opt-in. No remote helper/init/cd injected by factory.
 * User commands below are explicit test actions, never production initialization. */
class SshPtyTransportTest {
    private lateinit var state:File
    @Before fun fixture() {
        val path=System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue(!path.isNullOrEmpty());state=File(path!!);check(state.resolve("initialized").isFile)
    }
    private fun profile(user:String="fixture",service:String="ssh",key:Boolean=false,wrongPin:Boolean=false,wrongPassword:Boolean=false,wrongPassphrase:Boolean=false,acquired:(()->Unit)?=null):SftpProfile {
        val pin=state.resolve("trust/${if(wrongPin)"sftp-only" else service}-host.pub").readText()
        return SftpProfile(RemoteEndpoint(EndpointId("ssh-test-$service-$user"),RemoteProtocol.SFTP,"127.0.0.1",if(service=="ssh")22222 else 22223),user,
            listOf(SftpHostKey.fromOpenSshPublicKey(pin)),SftpCredentials {
                acquired?.invoke()
                if(key)SftpCredential.PrivateKey(state.resolve("secrets/client_key_encrypted").readBytes(),if(wrongPassphrase)"deliberately-wrong".toCharArray() else state.resolve("secrets/key-passphrase").readText().trim().toCharArray())
                else SftpCredential.Password(if(wrongPassword)"deliberately-wrong".toCharArray() else state.resolve("secrets/password").readText().trim().toCharArray())
            },3000)
    }
    private val request=SshPtyRequest(TerminalSize(80,24,0,0),"xterm-256color")
    private fun <T> Outcome<T>.ok()=(this as? Outcome.Success)?.value ?: error("Safe SSH refusal: ${(this as? Outcome.Failed)?.failure?.code}")
    private class Running(val transport:SshPtyTransport):AutoCloseable {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        private val lock=Any();private val text=ByteArrayOutputStream()
        init {for(error in listOf(false,true))scope.launch{while(isActive)when(val r=transport.read(error)) {
            is SshReadResult.Bytes -> synchronized(lock){check(text.size()+r.bytes.size<=256*1024);text.write(r.bytes)}
            else -> break
        }}}
        fun snapshot()=synchronized(lock){text.toString("UTF-8")}
        suspend fun expect(value:String)=withTimeout(6000){while(!snapshot().contains(value))delay(5)}
        suspend fun send(value:String){assertEquals(InputWriteOutcome.Written,transport.write(value.toByteArray()))}
        override fun close(){transport.abortSocketFirst();scope.cancel()}
    }
    @Test fun genuineOneShellStateBuiltinReadRawEchoAndResize()=runBlocking {
        val before=Security.getProviders().map{it.name}
        for(key in listOf(false,true)) {
            val transport=SshPtyTransport.create(profile(key=key),request).ok()
            assertTrue(transport.open{true} is SshOpenResult.Accepted)
            Running(transport).use {r->
                r.send("FX_KEEP=alive; fx_keep(){ printf 'FUNCTION_ALIVE\\n'; }; printf 'READ_READY\\n'; IFS= read -r value; printf 'READ:%s:%s:%s\\n' \"\$value\" \"\$FX_KEEP\" \"\$PWD\"\r")
                r.expect("READ_READY\r\n");r.send("literal \$(not-executed) 'quotes' 日本🙂\r")
                r.expect("READ:literal \$(not-executed) 'quotes' 日本🙂:alive:/data")
                r.send("fx_keep; printf 'KEEP:%s\\n' \"\$FX_KEEP\"\r");r.expect("FUNCTION_ALIVE\r\n");r.expect("KEEP:alive\r\n")
                r.send("stty -echo; printf 'ECHO_OFF_READY\\n'; IFS= read -r hidden; stty echo; printf 'HIDDEN_COUNT:%s\\n' \"\${#hidden}\"\r")
                r.expect("ECHO_OFF_READY\r\n");r.send("owned-private-canary\r");r.expect("HIDDEN_COUNT:20\r\n")
                assertFalse(r.snapshot().contains("owned-private-canary"))
                // All raw bytes reach the actual foreground process, including NUL/CtrlC/ESC/non-BMP.
                val code="import os,tty,termios;old=termios.tcgetattr(0);tty.setraw(0);print('RAW_READY',flush=True);data=b'';"+
                    "exec(\"while len(data)<10: data+=os.read(0,10-len(data))\");termios.tcsetattr(0,termios.TCSANOW,old);print('RAW:'+data.hex(),flush=True)"
                r.send("/usr/bin/python3 -c "+quote(code)+"\r");r.expect("RAW_READY\n")
                val raw=byteArrayOf(65,3,0,27,90)+"🙂".toByteArray()+byteArrayOf(66)
                assertEquals(10,raw.size);assertEquals(InputWriteOutcome.Written,transport.write(raw));r.expect("RAW:4103001b5af09f998242")
                val winch="import os,signal,termios;signal.signal(signal.SIGWINCH,lambda *a:print('WINCH:'+str(termios.tcgetwinsize(0)),flush=True));print('WINCH_READY',flush=True);os.read(0,1)"
                r.send("/usr/bin/python3 -c "+quote(winch)+"\r");r.expect("WINCH_READY\r\n")
                assertEquals(SshResizeResult.Submitted,transport.resize(TerminalSize(101,31,808,620)))
                r.expect("WINCH:(31, 101)\r\n");r.send("x\r")
                r.send("stty size; printf 'RESIZE_OBSERVED\\n'\r");r.expect("31 101\r\n");r.expect("RESIZE_OBSERVED\r\n")
                r.send("exit 7\r");val peer=withTimeout(6000){transport.awaitPeerClose()}
                assertEquals(7,(peer as SshPeerClose.Closed).exitStatus)
            }
        }
        assertEquals(before,Security.getProviders().map{it.name})
    }
    @Test fun hostKeyPasswordPtyAndSftpOnlyProbeFailIndependently()=runBlocking {
        var acquisitions=0
        val badPin=SshPtyTransport.create(profile(wrongPin=true,acquired={acquisitions++}),request).ok()
        assertEquals(SshOpenResult.Refused(SshRefusal.HOST_KEY),badPin.open{true});assertEquals(0,acquisitions)
        val badPassword=SshPtyTransport.create(profile(wrongPassword=true),request).ok()
        assertEquals(SshOpenResult.Refused(SshRefusal.AUTHENTICATION),badPassword.open{true})
        val badKey=SshPtyTransport.create(profile(key=true,wrongPassphrase=true),request).ok()
        assertEquals(SshOpenResult.Refused(SshRefusal.AUTHENTICATION),badKey.open{true})
        SftpStorageBackend(listOf(profile(service="sftp-only"))).use{backend->
            val files=dev.muntedcrocodile.filexplorer.storage.BackendFileWorkspace(dev.muntedcrocodile.filexplorer.storage.BackendRegistry(listOf(backend)))
            assertTrue(files.inspect(Location.Remote(profile(service="sftp-only").endpoint,AbsolutePath("/data/hello.txt"))) is Outcome.Success)
        }
        for(p in listOf(profile(user="nopty"),profile(service="sftp-only"))) {
            val connection=SshPtyTransport.create(p,request).ok();assertEquals(SshOpenResult.Refused(SshRefusal.PTY_REJECTED),connection.open{true})
        }
    }
    /** Real server packet refusal without new server/config/dependency: OpenSSH refuses
     * a SECOND shell request on an already running session. This is NOT an initial-shell
     * rejection policy test. Reflection is confined to this exact test-owned channel. */
    @Test fun actualSecondShellRequestReceivesChannelFailureAndFirstShellStaysLive()=runBlocking {
        val transport=SshPtyTransport.create(profile(),request).ok();assertTrue(transport.open{true} is SshOpenResult.Accepted)
        Running(transport).use{r->
            val field=transport.javaClass.getDeclaredField("channel").apply{isAccessible=true}
            val channel=field.get(transport) as net.schmizz.sshj.connection.channel.direct.Session
            val method=net.schmizz.sshj.connection.channel.AbstractChannel::class.java.getDeclaredMethod("sendChannelRequest",String::class.java,Boolean::class.javaPrimitiveType,net.schmizz.sshj.common.Buffer.PlainBuffer::class.java).apply{isAccessible=true}
            @Suppress("UNCHECKED_CAST")
            val event=method.invoke(channel,"shell",true,null) as net.schmizz.concurrent.Event<net.schmizz.sshj.connection.ConnectionException>
            try {event.await(3000,TimeUnit.MILLISECONDS);fail("Server must reject second shell request")}
            catch(failure:net.schmizz.sshj.connection.ConnectionException){assertEquals("Request failed",failure.message);assertNull(failure.cause);assertEquals(SshRefusal.SHELL_REJECTED,SshPtyTransport.requestFailure(SshStage.SHELL,failure))}
            r.send("printf 'FIRST_SHELL_STILL_LIVE\\n'\r");r.expect("FIRST_SHELL_STILL_LIVE\r\n")
        }
    }
    @Test fun cancelledOutputReadersDoNotCloseSharedChannelOrStarveFreshInput()=runBlocking {
        val transport=SshPtyTransport.create(profile(),request).ok();assertTrue(transport.open{true} is SshOpenResult.Accepted)
        val first=Running(transport)
        try {
            first.send("printf 'READER_STARTED\\n'\r");first.expect("READER_STARTED\r\n")
            first.scope.cancel();withTimeout(2000){first.scope.coroutineContext[Job]!!.join()}
            assertFalse(transport.localCloseStatus().socketClosed)
            Running(transport).use{second->second.send("printf 'AFTER_READER_CANCEL\\n'\r");second.expect("AFTER_READER_CANCEL\r\n")}
        } finally {first.close()}
    }
    private open class FailOnceSocket:OwnedSshSocket() {
        val armed=AtomicBoolean();val successfulBytes=AtomicLong();val closedAt=AtomicLong()
        private var wrapped:OutputStream?=null
        override fun nativeOutputStream():OutputStream {
            if(wrapped==null){val delegate=super.nativeOutputStream();wrapped=object:OutputStream(){
                override fun write(value:Int)=write(byteArrayOf(value.toByte()))
                override fun write(bytes:ByteArray,off:Int,len:Int){
                    if(armed.compareAndSet(true,false))throw IOException("owned deterministic transient write failure")
                    delegate.write(bytes,off,len);successfulBytes.addAndGet(len.toLong())
                }
                override fun flush()=delegate.flush()
            }}
            return wrapped!!
        }
        override fun closeNativeSocket(){super.closeNativeSocket();closedAt.compareAndSet(0,System.nanoTime())}
    }
    @Test fun failedFlushBufferedUnknownCannotBeReplayedByPeerOrClientCleanup()=runBlocking {
        val socket=FailOnceSocket();val transport=SshPtyTransport(profile(),request,socket)
        assertTrue(transport.open{true} is SshOpenResult.Accepted)
        Running(transport).use{r->
            r.send("printf 'FAULT_READY\\n'\r");r.expect("FAULT_READY\r\n")
            val before=socket.successfulBytes.get();socket.armed.set(true)
            assertTrue(transport.write("never-replay-known-fixture-bytes".toByteArray()) is InputWriteOutcome.Unknown)
            assertTrue(socket.isClosed);assertTrue(socket.closedAt.get()>0);assertTrue(transport.inputIsUnknown())
            assertEquals(before,socket.successfulBytes.get())
            transport.abortSocketFirst();delay(100)
            assertEquals(before,socket.successfulBytes.get()) // even later SSHJ close/disconnect cannot flush leftovers
            assertTrue(transport.write("SECOND".toByteArray()) is InputWriteOutcome.Refused)
        }
    }
    private class CloseFaultSocket(private val afterNative:Boolean):FailOnceSocket() {
        var failClose=false;var rawCloseAttempts=0
        override fun closeNativeSocket(){
            rawCloseAttempts++
            if(failClose){
                if(afterNative)super.closeNativeSocket()
                throw IOException("owned deterministic native close failure")
            }
            super.closeNativeSocket()
        }
        // Exact owned test socket only. This does NOT change its FAILED retirement record.
        fun fixtureForceNativeClose(){super.closeNativeSocket()}
    }
    @Test fun unknownBufferedWriteAndFailedRawCloseStayHeldAcrossActualPeerCleanup()=runBlocking {
        for(afterNative in listOf(false,true)) {
            val socket=CloseFaultSocket(afterNative);val transport=SshPtyTransport(profile(),request,socket)
            try {
                // Start readers only after acceptance; no inferred prompt/cwd authority.
                assertTrue(transport.open{true} is SshOpenResult.Accepted)
                val reader=Running(transport)
                try {
                    reader.send("printf 'CLOSE_FAULT_READY\\n'; sleep 1; exit\r");reader.expect("CLOSE_FAULT_READY\r\n")
                    val before=socket.successfulBytes.get();socket.failClose=true;socket.armed.set(true)
                    assertTrue(transport.write("unknown-known-fixture-bytes".toByteArray()) is InputWriteOutcome.Unknown)
                    assertTrue(socket.outputRevoked());assertEquals(OwnedSshSocket.RawClose.FAILED,socket.rawCloseState())
                    assertEquals(afterNative,socket.isClosed)
                    assertFalse(transport.localCloseStatus().socketClosed);assertFalse(transport.localCloseStatus().libraryCleanupComplete)
                    transport.abortSocketFirst();assertEquals(1,socket.rawCloseAttempts)
                    withTimeout(4000){transport.awaitPeerClose()} // server actually exits; SSHJ peer cleanup runs
                    assertEquals(before,socket.successfulBytes.get())
                    assertFalse(transport.abortSocketFirst().socketClosed);assertEquals(1,socket.rawCloseAttempts)
                } finally {reader.close()}
            } finally {
                socket.fixtureForceNativeClose();transport.abortSocketFirst()
                assertFalse(transport.localCloseStatus().socketClosed) // fixture teardown is NOT a production confirmation
            }
        }
    }
    @Test fun revokedRawGateBlocksDirectSshjOutputAndClientCleanupEvenWhenNativeCloseFails()=runBlocking {
        val socket=CloseFaultSocket(false);val policy=SshPtySecurity(profile(),socket);val client=policy.client
        try {
            client.connect("127.0.0.1",22222);policy.authenticate()
            val session=client.startSession();session.allocatePTY("xterm-256color",80,24,0,0,emptyMap());val shell=session.startShell()
            val bytes="fixed-buffered-cleanup-proof".toByteArray();val output=shell.outputStream
            assertTrue(bytes.size<shell.remoteMaxPacketSize)
            val before=socket.successfulBytes.get();socket.armed.set(true);socket.failClose=true
            synchronized(output) {
                output.write(bytes);assertEquals(before,socket.successfulBytes.get()) // actual SSHJ buffered, not written
                try {output.flush();fail("Transient real socket write must fail")}
                catch(_:IOException){
                    assertTrue(socket.outputRevoked())
                    try{socket.close();fail("Native close must fail")}catch(_:IOException){}
                }
            }
            assertFalse(socket.isClosed);assertFalse(socket.rawCloseConfirmed());assertEquals(1,socket.rawCloseAttempts)
            // Deliberate TEST ONLY invocation of exact upstream cleanup paths. Production
            // refuses to start library cleanup while raw retirement remains unconfirmed.
            runCatching{output.close()}
            withTimeout(5000){runInterruptible(Dispatchers.IO){runCatching{client.close()}}}
            assertEquals(before,socket.successfulBytes.get());assertEquals(1,socket.rawCloseAttempts)
            assertEquals(OwnedSshSocket.RawClose.FAILED,socket.rawCloseState())
        } finally {socket.fixtureForceNativeClose();runCatching{client.close()}}
    }
    private fun quote(value:String)="'"+value.replace("'","'\"'\"'")+"'"
}
