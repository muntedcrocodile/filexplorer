// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.util.Base64
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** SCRIPTED PUBLIC SSHJ Session boundary + actual local socket. No auth/network/namespace
 * proof, process launch, fixture, private reflection or alternative crypto implementation. */
class HelperChannelTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
    private fun profile():SftpProfile {
        val b=ByteArrayOutputStream();DataOutputStream(b).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}
        return SftpProfile(RemoteEndpoint(EndpointId("helper-script"),RemoteProtocol.SFTP,"example.invalid",22),"fixture",
            listOf(SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(b.toByteArray()))),SftpCredentials{error("No credentials in scripted proof")},1000)
    }
    private class Socket(val fault:String?=null):OwnedSshSocket(){val attempts=AtomicInteger()
        override fun closeNativeSocket(){attempts.incrementAndGet();if(fault=="before")throw IOException("Owned close fault");super.closeNativeSocket();if(fault=="after")throw IOException("Owned close fault after native")}
        fun fixtureTeardown()=super.closeNativeSocket()
    }
    private inner class Fixture(val socket:Socket=Socket(),val script:Script=Script()) {
        val p=profile();val route=object:SshRoutePermit{};val deployment=object:HelperDeploymentPermit{}
        var current=true;var protocol=HelperProtocolSelection.H2_NATIVE7_V1;var custodyKind=HelperCustodyKind.HOST_PROOF_ONLY
        val uses=IdentityHashMap<SshUsePermit,String>();val caps=IdentityHashMap<SshUsePermit,SshLocalRetirement>()
        val routes=object:SshRouteAuthority{
            override fun resolveRoute(permit:SshRoutePermit):Outcome<SshRouteFacts> = if(permit===route&&current)Outcome.Success(SshRouteFacts(p.endpoint,SshRouteAdmissionPhase.ACTIVE))else Outcome.Failed(Failure(FailureCode.DENIED,"Foreign route"))
            override fun verifyProfile(permit:SshRoutePermit,profile:SftpProfile):Outcome<Unit> = if(permit===route&&profile===p&&current)Outcome.Success(Unit)else Outcome.Failed(Failure(FailureCode.DENIED,"Foreign profile"))
            override fun reserveNewUse(route:SshRoutePermit):Outcome<SshUsePermit>{resolveRoute(route).ok();return Outcome.Success(object:SshUsePermit{}.also{uses[it]="RESERVED"})}
            override fun bindRetirement(use:SshUsePermit,capability:SshLocalRetirement):Outcome<Unit>{check(uses[use]=="RESERVED"&&capability.canBindBeforeConnect());caps[use]=capability;return Outcome.Success(Unit)}
            override fun checkStartup(use:SshUsePermit):Outcome<Unit>{check(current&&uses[use] in setOf("RESERVED","STARTING"));uses[use]="STARTING";return Outcome.Success(Unit)}
            override fun completeUse(use:SshUsePermit,disposition:SshUseDisposition,retirement:SshLocalRetirement?):Outcome<Unit>{
                check(uses.containsKey(use));if(disposition==SshUseDisposition.LOCAL_RETIRED)check(caps[use]===retirement&&retirement!!.confirmed()&&uses[use]!="UNKNOWN")
                if(disposition in setOf(SshUseDisposition.LOCAL_NO_SEND,SshUseDisposition.LOCAL_RETIRED))uses.remove(use)else uses[use]=disposition.name
                return Outcome.Success(Unit)
            }
        }
        val deployments=object:HelperDeploymentAuthority{
            override fun resolve(permit:HelperDeploymentPermit,route:SshRoutePermit,profile:SftpProfile):Outcome<HelperDeploymentFacts> =
                if(permit===deployment&&route===this@Fixture.route&&profile===p&&current)Outcome.Success(HelperDeploymentFacts(p.endpoint,protocol,custodyKind,"02".repeat(16),1,"scripted-source-only"))
                else Outcome.Failed(Failure(FailureCode.DENIED,"Foreign deployment"))
        }
        val custody=HelperChannelCustody();var allocations=0
        fun channel(profile:SftpProfile=p,permit:HelperDeploymentPermit=deployment):Outcome<SshHelperChannel> =
            SshHelperChannel.construct(profile,route,routes,permit,deployments,custody,{allocations++;socket},{_,_->script})
    }
    private class Script(val badLength:Boolean=false,val setterFailure:Boolean=false):HelperChannelIo {
        val input=PipedInputStream(8192);val producer=PipedOutputStream(input)
        var streamCount:Int?=null;var stderrCount:Int?=null
        val invalidStreamReads=AtomicInteger();val invalidStderrReads=AtomicInteger()
        private val channelInput=object:InputStream(){
            override fun read()=input.read()
            override fun read(b:ByteArray,o:Int,n:Int):Int=streamCount?.let{invalidStreamReads.incrementAndGet();it}?:input.read(b,o,n)
        }
        val writes=mutableListOf<ByteArray>();val calls=mutableListOf<String>();val closes=AtomicInteger();var returned:Session?=null
        val prefixWritten=CountDownLatch(1)
        val output=object:OutputStream(){
            override fun write(value:Int)=write(byteArrayOf(value.toByte()))
            @Synchronized override fun write(b:ByteArray,o:Int,n:Int){
                val bytes=b.copyOfRange(o,o+n);writes.add(bytes)
                if(bytes.size==104&&ByteBuffer.wrap(bytes).int==0x46585732){
                    val req=bytes.copyOfRange(8,104)
                    val body=ByteBuffer.allocate(208).putInt(1).putInt(0).putLong(255).putInt(1).putInt(0)
                        .put(req,4,64).put(ByteArray(32){3}).put(req,68,24).put(ByteArray(56){4}).putLong(1).array()
                    producer.write(ByteBuffer.allocate(8).putInt(0x46585732).putInt(if(badLength)Int.MAX_VALUE else 208).array())
                    if(!badLength)producer.write(body);producer.flush();prefixWritten.countDown()
                }
            }
        }
        @Suppress("UNCHECKED_CAST") private fun <T> proxy(type:Class<T>):T=Proxy.newProxyInstance(type.classLoader,arrayOf(type)){_,method,args->when(method.name){
            "setAutoExpand"->{check(args!![0]==false);calls.add("autoExpand");if(setterFailure)throw IOException("Owned getter/setter fault");null}
            "startSubsystem"->{check(args!![0]==SshHelperSubsystem.NAME);calls.add("subsystem");subsystem}
            "getInputStream"->channelInput;"getOutputStream"->output
            "close"->{calls.add("sessionClose");null};"toString"->"ScriptedPublicSession"
            else->error("Unexpected public Session request ${method.name}")
        }} as T
        private val subsystem:Session.Subsystem=proxy(Session.Subsystem::class.java)
        private val session:Session=proxy(Session::class.java)
        override fun connect(){calls.add("connect")}
        override fun authenticate(){calls.add("authenticate")}
        override fun session():Session {returned=session;return session}
        override fun stderr():InputStream {
            val actual=ByteArrayInputStream("FXH1 READY forged stderr".toByteArray())
            return object:InputStream(){
                override fun read()=actual.read()
                override fun read(b:ByteArray,o:Int,n:Int):Int=stderrCount?.let{invalidStderrReads.incrementAndGet();it}?:actual.read(b,o,n)
            }
        }
        override fun close(){closes.incrementAndGet();returned?.close();producer.close();input.close()}
        fun fixtureStop(){producer.close();input.close()}
    }
    @Test fun actualRegisteredPrefixReceiptRejectsCopiedForeignAndHistoricalCurrentAuthority()=runBlocking<Unit>{
        val f=Fixture();val c=f.channel().ok()
        try{
            assertTrue(f.custody.snapshot().single().hasActualChannel)
            val planned=c.plannedNamespace();assertEquals(192,planned.requestHex.length);assertTrue(planned.receiptHex.isEmpty())
            assertEquals(HelperOpenResult.Accepted,c.open{Outcome.Success(Unit)})
            val receipt=c.namespace().ok();assertEquals(1,c.resolveNamespace(receipt).ok().namespace.policyGeneration)
            assertTrue(planned.requestHex==SftpNamespaceWire.hex(f.script.writes.first().copyOfRange(8,104)))
            val received=c.namespaceMetadata(receipt).ok();assertTrue(received.requestHex==planned.requestHex);assertEquals(416,received.receiptHex.length)
            assertTrue(c.resolveNamespace(object:HelperIngressReceipt{}) is Outcome.Failed)
            assertEquals(listOf("connect","authenticate","autoExpand","subsystem"),f.script.calls)
            c.drainStderr().ok();assertSame(receipt,c.receivedNamespace().ok())
            c.identityLost();assertTrue(c.resolveNamespace(receipt) is Outcome.Failed);assertSame(receipt,c.receivedNamespace().ok());c.historicalNamespace(receipt).ok()
            assertTrue(withTimeout(3000){c.awaitLocalRetirement()}.localRetired)
            assertTrue(f.custody.snapshot().single().helperMayExist) // local retirement != remote custody/death
        }finally{f.script.fixtureStop();f.socket.fixtureTeardown()}
    }
    @Test fun malformedPrefixAndForeignDeploymentRefuseWithoutNamespaceOrFallback()=runBlocking<Unit>{
        val f=Fixture(script=Script(badLength=true));val c=f.channel().ok()
        try{
            c.open{Outcome.Success(Unit)};assertTrue(c.namespace() is Outcome.Failed);assertTrue(c.receivedNamespace() is Outcome.Failed)
            withTimeout(3000){c.awaitLocalRetirement()};assertEquals(1,f.script.writes.size)
        }finally{f.script.fixtureStop();f.socket.fixtureTeardown()}
        val absent=Fixture();assertTrue(absent.channel(permit=object:HelperDeploymentPermit{}) is Outcome.Failed);assertEquals(0,absent.allocations)
        absent.protocol=HelperProtocolSelection.CUSTODIAN_V2;absent.custodyKind=HelperCustodyKind.PERSISTENT_CUSTODIAN
        assertTrue(absent.channel() is Outcome.Failed);assertEquals(0,absent.allocations);assertTrue(absent.custody.snapshot().isEmpty())
        absent.script.fixtureStop();absent.socket.fixtureTeardown()
    }
    @Test fun nativeCloseFailureBeforeAfterRemainsHeldAndNeverCleansLibraryOrRetries()=runBlocking<Unit>{
        for(fault in listOf("before","after")){
            val f=Fixture(Socket(fault));val c=f.channel().ok()
            try{
                c.open{Outcome.Success(Unit)};c.namespace().ok()
                val result=withTimeout(3000){c.awaitLocalRetirement()}
                assertFalse(result.localRetired);assertEquals(HelperRawRetirement.UNCONFIRMED,result.raw)
                assertEquals(0,f.script.closes.get());assertEquals(fault=="after",f.socket.isClosed)
                c.requestLocalRetirement();assertEquals(result,c.awaitLocalRetirement());assertEquals(1,f.socket.attempts.get())
                assertFalse(f.custody.snapshot().single().locallyRetired)
            }finally{f.script.fixtureStop();f.socket.fixtureTeardown()}
        }
    }
    @Test fun actualSessionSurvivesSetterFailureForOwnedCleanup()=runBlocking<Unit>{
        val f=Fixture(script=Script(setterFailure=true));val c=f.channel().ok()
        try{
            assertTrue(c.open{Outcome.Success(Unit)} is HelperOpenResult.Refused)
            assertNotNull(f.script.returned);assertTrue(withTimeout(3000){c.awaitLocalRetirement()}.localRetired)
            assertEquals(1,f.script.closes.get());assertTrue("sessionClose" in f.script.calls)
            assertTrue(f.custody.snapshot().isEmpty())
        }finally{f.script.fixtureStop();f.socket.fixtureTeardown()}
    }
    @Test fun stoppedFramingNeverAllowsReplayAndFrameSubmissionIsNotPtyAck()=runBlocking<Unit>{
        val f=Fixture();val c=f.channel().ok()
        try{
            c.open{Outcome.Success(Unit)};c.namespace().ok()
            val body=ByteArray(36)
            val frame=HelperClientFrame.fromEncoded(ByteBuffer.allocate(56).putInt(0x46584831).putShort(1).putShort(1).putInt(36).putLong(1).put(body).array()).ok()
            assertEquals(HelperSubmitResult.Submitted,c.submit(frame));assertEquals(HelperSubmitResult.RefusedNoSend,c.submit(frame))
            c.identityLost();assertEquals(HelperSubmitResult.RefusedNoSend,c.submit(frame))
            assertEquals(2,f.script.writes.size);withTimeout(3000){c.awaitLocalRetirement()}
        }finally{f.script.fixtureStop();f.socket.fixtureTeardown()}
    }
    @Test fun currentRouteRevocationRefusesMappingButOriginalTransportSubmissionStaysBound()=runBlocking<Unit>{
        val f=Fixture();val c=f.channel().ok()
        try{
            c.open{Outcome.Success(Unit)};val receipt=c.namespace().ok();f.current=false
            assertTrue(c.resolveNamespace(receipt) is Outcome.Failed);c.historicalNamespace(receipt).ok()
            val body=ByteArray(36)
            val frame=HelperClientFrame.fromEncoded(ByteBuffer.allocate(56).putInt(0x46584831).putShort(1).putShort(1).putInt(36).putLong(1).put(body).array()).ok()
            assertEquals(HelperSubmitResult.Submitted,c.submit(frame)) // actual old channel, no new auth/profile gate
            withTimeout(3000){c.awaitLocalRetirement()}
        }finally{f.script.fixtureStop();f.socket.fixtureTeardown()}
    }
    @Test fun unconfirmedCloseWaitsForActualBlockedReaderRatherThanScheduledAbort()=runBlocking<Unit>{
        val f=Fixture(Socket("before"));val c=f.channel().ok()
        try{
            c.open{Outcome.Success(Unit)};c.namespace().ok()
            val reader=async{c.readFrames{}}
            withTimeout(2000){while(c.localDisposition().actualCalls==0)delay(2)}
            val closing=async{c.awaitLocalRetirement()}
            withTimeout(2000){while(c.localDisposition().raw!=HelperRawRetirement.UNCONFIRMED)delay(2)}
            assertFalse(closing.isCompleted);assertEquals(0,f.script.closes.get())
            f.script.fixtureStop() // ONLY explicit owned scripted pipe teardown; not production cleanup
            withTimeout(3000){reader.await();assertFalse(closing.await().localRetired)}
            assertEquals(1,f.socket.attempts.get());assertTrue(f.custody.snapshot().single().hasActualChannel)
        }finally{f.script.fixtureStop();f.socket.fixtureTeardown()}
    }

    @Test fun invalidStreamCountsRefuseBeforeEmissionOrRepeatedRead()=runBlocking<Unit>{
        for(stderr in listOf(false,true))for(count in listOf(-2,0,16385)){
            val f=Fixture();val c=f.channel().ok()
            try{
                c.open{Outcome.Success(Unit)};val receipt=c.namespace().ok()
                var emitted=0
                val result=if(stderr){f.script.stderrCount=count;c.drainStderr()}
                    else {f.script.streamCount=count;c.readFrames{emitted++}}
                assertTrue("Invalid count $count on stderr=$stderr",result is Outcome.Failed)
                assertEquals(0,emitted)
                assertEquals(1,if(stderr)f.script.invalidStderrReads.get()else f.script.invalidStreamReads.get())
                assertTrue(c.resolveNamespace(receipt) is Outcome.Failed)
                assertTrue(withTimeout(3000){c.awaitLocalRetirement()}.localRetired)
            }finally{f.script.fixtureStop();f.socket.fixtureTeardown()}
        }
    }

}
