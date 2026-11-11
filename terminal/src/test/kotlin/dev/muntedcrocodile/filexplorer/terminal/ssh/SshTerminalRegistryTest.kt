// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.terminal.TerminalEngine
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/** Actual registered production adapter -> SSHJ -> pinned owned OpenSSH PTY. Host only. */
class SshTerminalRegistryTest {
    private lateinit var state:File
    @Before fun fixture(){val path=System.getenv("FILEXPLORER_FIXTURE_STATE");Assume.assumeTrue(!path.isNullOrEmpty());state=File(path!!);check(state.resolve("initialized").isFile)}
    private fun profile(provider: SftpCredentials?=null)=SftpProfile(RemoteEndpoint(EndpointId("owned-ssh-registry"),RemoteProtocol.SFTP,"127.0.0.1",22222),"fixture",
        listOf(SftpHostKey.fromOpenSshPublicKey(state.resolve("trust/ssh-host.pub").readText())),provider ?: SftpCredentials{SftpCredential.Password(state.resolve("secrets/password").readText().trim().toCharArray())},1000)
    private fun <T> Outcome<T>.ok():T=(this as? Outcome.Success)?.value ?: error("Safe refusal: ${(this as? Outcome.Failed)?.failure?.code}")
    private class Fixture:AutoCloseable {
        val ui=Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope=CoroutineScope(SupervisorJob()+ui)
        val registry=SshTerminalRegistry(ui,scope)
        val leases=mutableListOf<SshLease>()
        override fun close(){runBlocking{for(lease in leases){registry.disconnect(lease,ExplicitDisconnect.USER_CONFIRMED_DISCONNECT);registry.release(lease)}};scope.cancel();ui.close()}
    }
    private suspend fun until(test:suspend()->Boolean)=withTimeout(8000){while(!test())delay(5)}
    private suspend fun Fixture.open(profile:SftpProfile):Triple<SshOpenToken,SshLease,TerminalEngine> {
        val token=registry.admitOpen(profile,TerminalSize(80,24,0,0)).ok();val lease=registry.awaitOpen(token).ok();leases.add(lease)
        return Triple(token,lease,registry.engine(lease).ok())
    }
    private suspend fun Fixture.send(engine:TerminalEngine,text:String){withContext(ui){assertTrue(engine.send(TerminalInput.CommitText(text)))}}
    private suspend fun Fixture.line(engine:TerminalEngine,line:String) {
        try {until{withContext(ui){engine.emulator.screen.let{vt->(0 until vt.mRows).any{row->vt.screen.getSelectedText(0,row,vt.mColumns-1,row).trimEnd()==line}}}}}
        catch(failure:TimeoutCancellationException) {throw AssertionError("Known fixture marker $line missing; screen="+withContext(ui){engine.emulator.screen.screen.transcriptText.takeLast(6000)})}
    }
    @Test fun actualRegistryEngineStateReadFifoTwoSessionsAndHeldOriginalRoute()=runBlocking {
        Fixture().use{f->
            val (sourceToken,a,first)=f.open(profile());val(_,b,second)=f.open(profile())
            assertNotEquals(first.session.id,second.session.id)
            f.send(first,"FX_A=kept; printf 'ENGINE_READ_READY\\n'; IFS= read -r answer; printf 'ANSWER:%s:%s\\n' \"\$answer\" \"\$FX_A\"\r")
            f.line(first,"ENGINE_READ_READY")
            withContext(f.ui){assertTrue(first.send(TerminalInput.Paste("literal \$(unexecuted) 日本🙂")));assertTrue(first.send(TerminalInput.Key(TerminalKey.ENTER)))}
            f.line(first,"ANSWER:literal \$(unexecuted) 日本🙂:kept")
            val cpr="import os,tty,termios;old=termios.tcgetattr(0);tty.setraw(0);os.write(1,b'\\x1b[5;6H\\x1b[6n');r=b'';"+
                "exec(\"while not r.endswith(b'R'): r+=os.read(0,32)\");termios.tcsetattr(0,termios.TCSANOW,old);print('\\x1b[H\\x1b[2JSSH_CPR:'+r.hex(),flush=True)"
            f.send(first,"/usr/bin/python3 -c "+quote(cpr)+"\r");f.line(first,"SSH_CPR:1b5b353b3652")
            val writer=f.registry.registerWriter(a,InputOrigin.IME).ok();val withheld=f.registry.beginInput(writer).ok()
            f.send(first,"printf 'SECOND_FIFO\\n'\r")
            delay(50);assertFalse(withContext(f.ui){first.emulator.screen.screen.transcriptText.lineSequence().any{it=="SECOND_FIFO"}})
            f.send(second,"printf 'OTHER_SESSION_LIVE\\n'\r");f.line(second,"OTHER_SESSION_LIVE")
            val ticket=f.registry.enqueueInput(withheld,"printf 'FIRST_FIFO\\n'\r".toByteArray()).ok()
            assertEquals(InputWriteOutcome.Written,f.registry.flush(ticket));f.line(first,"SECOND_FIFO")
            withContext(f.ui){
                val vt=first.emulator.screen
                val rows=(0 until vt.mRows).map{row->vt.screen.getSelectedText(0,row,vt.mColumns-1,row).trimEnd()}
                assertTrue(rows.indexOf("FIRST_FIFO")>=0);assertTrue(rows.indexOf("FIRST_FIFO")<rows.indexOf("SECOND_FIFO"))
            }
            assertEquals(SshInputStatus.Final(InputWriteOutcome.Written),f.registry.inputStatus(ticket).ok())
            assertTrue(f.registry.flush(ticket) is InputWriteOutcome.Refused)
            assertTrue(f.registry.enqueueInput(object:InputIntent{},byteArrayOf(1)) is Outcome.Failed)
            f.registry.releaseWriter(writer).ok()
            // Source endpoint equality does not authorize another registry/lease.
            val foreign=SshTerminalRegistry(f.ui,f.scope);assertTrue(foreign.session(a) is Outcome.Failed)
            assertTrue((f.registry as Any) !is TerminalOwner)
            assertTrue(first.session.requestDirectory(NavigationRequestId("no-fake-cd"),Location.Remote(profile().endpoint,AbsolutePath("/data"))) is Outcome.Failed)
            until{withContext(f.ui){first.state is ShellSessionState.Live}}
            withContext(f.ui){val live=first.state as ShellSessionState.Live;assertNull(live.owner);assertEquals(ShellBoundary.UNKNOWN,live.boundary)}
            assertTrue(f.registry.release(a).ok() is SshReleaseDisposition.Held)
            assertTrue(f.registry.awaitOpen(sourceToken) is Outcome.Failed)
            val held=f.registry.retainAdmitted(sourceToken).ok();f.leases.add(held)
            assertSame(first,f.registry.engine(held).ok())
            assertEquals(first.session.id,f.registry.session(held).ok().id)
            assertTrue(foreign.retainAdmitted(sourceToken) is Outcome.Failed)
            f.send(first,"printf 'HELD_ORIGINAL_LIVE\\n'\r");f.line(first,"HELD_ORIGINAL_LIVE")
            assertFalse(withContext(f.ui){second.emulator.screen.screen.transcriptText.contains("HELD_ORIGINAL_LIVE")})
            // Existing engine-owned origin writers survive release; keep another explicit lease for fixture teardown.
            f.send(first,"exit\r");until{f.registry.custody().any{it.session==first.session.id && it.remoteWork is SshRemoteWork.PeerChannelClosed}}
            f.send(second,"exit\r");until{f.registry.custody().any{it.session==second.session.id && it.remoteWork is SshRemoteWork.PeerChannelClosed}}
        }
    }
    @Test fun cancelWaitDoesNotHideOpenAndCancelBeforeShellRemainsDefinite()=runBlocking {
        Fixture().use{f->
            val token=f.registry.admitOpen(profile(),TerminalSize(80,24,0,0)).ok()
            val waiter=async{f.registry.awaitOpen(token)};waiter.cancelAndJoin()
            val lease=f.registry.awaitOpen(token).ok();f.leases.add(lease)
            assertSame(lease,f.registry.awaitOpen(token).ok())
            val engine=f.registry.engine(lease).ok();f.send(engine,"printf 'WAIT_CANCEL_SURVIVED\\n'\r");f.line(engine,"WAIT_CANCEL_SURVIVED")
            val observer=f.scope.launch{engine.session.observeEvents{delay(5)}};delay(10);observer.cancelAndJoin()
            f.send(engine,"printf 'OBSERVER_CANCEL_SURVIVED\\n'\r");f.line(engine,"OBSERVER_CANCEL_SURVIVED")
            val entered=CountDownLatch(1);val allow=CountDownLatch(1)
            val blocked=profile(SftpCredentials{entered.countDown();check(allow.await(3,TimeUnit.SECONDS));SftpCredential.Password(state.resolve("secrets/password").readText().trim().toCharArray())})
            val cancelled=f.registry.admitOpen(blocked,TerminalSize(80,24,0,0)).ok()
            until{entered.count==0L};f.registry.cancelOpen(cancelled).ok();allow.countDown()
            until{f.registry.openState(cancelled).ok() is SshOpenState.Refused}
            assertEquals(SshOpenState.Refused(SshRefusal.CANCELLED_BEFORE_SHELL),f.registry.openState(cancelled).ok())
            assertTrue(f.registry.awaitOpen(cancelled) is Outcome.Failed)
            var final:SshOpenState?=null
            until{when(val retired=f.registry.retireOpen(cancelled)){is Outcome.Success->{final=retired.value;true};else->false}}
            assertEquals(SshOpenState.Refused(SshRefusal.CANCELLED_BEFORE_SHELL),final)
            delay(1200) // beyond the request timeout: no idle TCP read timeout is permitted
            f.send(engine,"printf 'IDLE_CONNECTION_LIVE\\n'\r");f.line(engine,"IDLE_CONNECTION_LIVE")
            f.send(engine,"exit\r");until{f.registry.custody().any{it.session==engine.session.id && it.remoteWork is SshRemoteWork.PeerChannelClosed}}
        }
    }
    @Test fun exactInputByteCapacityRefusalAbandonAndDrainKeepFreshInputWorking()=runBlocking {
        Fixture().use{f->
            val(_,lease,engine)=f.open(profile())
            val code="import os,tty,termios;old=termios.tcgetattr(0);tty.setraw(0);print('CAP_RAW_READY',flush=True);n=0;"+
                "exec(\"while n<1048576: n+=len(os.read(0,min(16384,1048576-n)))\");termios.tcsetattr(0,termios.TCSANOW,old);print('\\rCAP_BYTES:'+str(n),flush=True)"
            f.send(engine,"/usr/bin/python3 -c "+quote(code)+"\r");f.line(engine,"CAP_RAW_READY")
            val writer=f.registry.registerWriter(lease,InputOrigin.KEY).ok();val hold=f.registry.beginInput(writer).ok()
            val tickets=(1..64).map{f.registry.enqueueInput(f.registry.beginInput(writer).ok(),ByteArray(16384)).ok()}
            val refused=f.registry.beginInput(writer).ok();assertTrue(f.registry.enqueueInput(refused,byteArrayOf(1)) is Outcome.Failed)
            f.registry.abandonInput(refused).ok()
            val release=f.registry.enqueueInput(hold,byteArrayOf()).ok();assertEquals(InputWriteOutcome.Written,f.registry.flush(release))
            for(ticket in tickets)assertEquals(InputWriteOutcome.Written,f.registry.flush(ticket))
            f.line(engine,"CAP_BYTES:1048576")
            f.send(engine,"printf 'FRESH_AFTER_CAPACITY\\n'\r");f.line(engine,"FRESH_AFTER_CAPACITY")
            f.registry.releaseWriter(writer).ok();f.send(engine,"exit\r")
            until{f.registry.custody().any{it.session==engine.session.id && it.remoteWork is SshRemoteWork.PeerChannelClosed}}
        }
    }
    @Test fun windowBackpressureUnknownIsHeldAndOtherSessionInputRemainsLive()=runBlocking {
        Fixture().use{f->
            val(token,lease,blocked)=f.open(profile());val(_,_,other)=f.open(profile())
            val code="import tty,time;tty.setraw(0);print('BLOCK_READY',flush=True);time.sleep(30)"
            f.send(blocked,"/usr/bin/python3 -c "+quote(code)+"\r");f.line(blocked,"BLOCK_READY")
            val writer=f.registry.registerWriter(lease,InputOrigin.PASTE).ok()
            val producer=async(Dispatchers.IO){
                var unknown:InputTicket?=null
                for(i in 1..512) {
                    val ticket=f.registry.enqueueInput(f.registry.beginInput(writer).ok(),ByteArray(16384){65}).ok()
                    when(f.registry.flush(ticket)) {
                        is InputWriteOutcome.Unknown -> {unknown=ticket;break}
                        InputWriteOutcome.Written -> Unit
                        else -> error("Expected actual remote window backpressure")
                    }
                }
                unknown ?: error("Remote window unexpectedly unbounded")
            }
            until{f.registry.custody().any{it.session==blocked.session.id && it.inputInFlight}}
            f.send(other,"printf 'OTHER_DURING_BLOCK\\n'\r");f.line(other,"OTHER_DURING_BLOCK")
            val ticket=withTimeout(8000){producer.await()}
            assertTrue((f.registry.inputStatus(ticket).ok() as SshInputStatus.Final).outcome is InputWriteOutcome.Unknown)
            assertTrue(f.registry.releaseWriter(writer) is Outcome.Failed)
            assertTrue(f.registry.retireOpen(token) is Outcome.Failed)
            assertTrue(f.registry.release(lease).ok() is SshReleaseDisposition.Held)
            val custody=f.registry.custody().single{it.session==blocked.session.id}
            assertEquals(1,custody.unknownInput);assertTrue(custody.localIoClosed)
            assertEquals(SshRemoteWork.Unknown,custody.remoteWork)
            f.send(other,"exit\r");until{f.registry.custody().any{it.session==other.session.id && it.remoteWork is SshRemoteWork.PeerChannelClosed}}
        }
    }
    @Test fun naturalPeerCloseStillHoldsAliasesAndWritersUntilExplicitRetirement()=runBlocking {
        Fixture().use{f->
            val(token,lease,engine)=f.open(profile());val alias=f.registry.retain(lease).ok();f.leases.add(alias)
            val writer=f.registry.registerWriter(alias,InputOrigin.KEY).ok()
            f.send(engine,"exit 9\r")
            until{f.registry.custody().single().remoteWork is SshRemoteWork.PeerChannelClosed}
            val known=f.registry.custody().single().remoteWork as SshRemoteWork.PeerChannelClosed
            assertEquals(9,known.exitStatus)
            until{withContext(f.ui){engine.state is ShellSessionState.Exited}}
            f.registry.disconnect(alias,ExplicitDisconnect.USER_CONFIRMED_DISCONNECT).ok()
            delay(10);assertEquals(9,withContext(f.ui){(engine.state as ShellSessionState.Exited).exitCode})
            assertTrue(f.registry.release(lease).ok() is SshReleaseDisposition.Held)
            assertTrue(f.registry.release(alias).ok() is SshReleaseDisposition.Held)
            assertTrue(f.registry.retireOpen(token) is Outcome.Failed) // registered external writer is a reference
            f.registry.releaseWriter(writer).ok()
            var final:SshOpenState?=null
            until{when(val retired=f.registry.retireOpen(token)){is Outcome.Success->{final=retired.value;true};else->false}}
            assertTrue(final is SshOpenState.Accepted);assertTrue(f.registry.openState(token) is Outcome.Failed)
            assertEquals(0,f.registry.custody().size)
        }
    }
    private fun quote(value:String)="'"+value.replace("'","'\"'\"'")+"'"
}
