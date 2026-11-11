// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote.namespaceh2

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.*
import org.junit.Assert.*
import java.io.*
import java.nio.ByteBuffer
import java.util.concurrent.*

/** Opt-in actual SSH channels. All authority is PRIVATE TEST membership, never app mapping.
 * Each test owns its sockets. Explicit container teardown owns fixture descendants. */
internal class H2Fixture:AutoCloseable {
    val state=File(checkNotNull(System.getenv("FILEXPLORER_FIXTURE_STATE")))
    private val sockets=mutableListOf<Pair<OwnedSshSocket,SshPtySecurity>>()
    private val capabilities=java.util.IdentityHashMap<Session.Subsystem,ByteArray>()
    private val heldHelpers=mutableListOf<Pair<ProofIssuer,ProofIssuer.Helper>>()
    fun capability(sub:Session.Subsystem)=checkNotNull(capabilities[sub]).copyOf()
    val pool=Executors.newFixedThreadPool(4){r->Thread(r,"h2-owned-test").also{it.isDaemon=true}}
    fun connect(service:String="ssh",wrongPin:Boolean=false,user:String="fixture"):SshPtySecurity {
        val endpoint=RemoteEndpoint(EndpointId("h2-unmapped-$service"),RemoteProtocol.SFTP,"127.0.0.1",if(service=="ssh")22222 else 22223)
        val profile=SftpProfile(endpoint,user,listOf(SftpHostKey.fromOpenSshPublicKey(state.resolve("trust/${if(wrongPin)"sftp-only" else service}-host.pub").readText())),SftpCredentials{SftpCredential.Password(state.resolve("secrets/password").readText().trim().toCharArray())},3000)
        val socket=OwnedSshSocket();val security=SshPtySecurity(profile,socket);sockets+=socket to security
        security.client.connect(endpoint.host,endpoint.port);security.authenticate();return security
    }
    fun <T> bounded(block:()->T):T=pool.submit(Callable(block)).get(5,TimeUnit.SECONDS)
    fun helper(security:SshPtySecurity,issuer:ProofIssuer):Pair<ProofIssuer.Helper,Session.Subsystem> {
        val sub=security.client.startSession().startSubsystem("filexplorer-helper-h2")
        val nonce=Witness.nonce();val request=Witness.payload(nonce,Witness.nonce())
        sub.outputStream.write("FXW2".toByteArray()+ByteBuffer.allocate(4).putInt(96).array()+request);sub.outputStream.flush()
        val reply=bounded{DataInputStream(sub.inputStream).let{val magic=ByteArray(4);it.readFully(magic);check(magic.contentEquals("FXW2".toByteArray()));check(it.readInt()==208);ByteArray(208).also(it::readFully)}}
        val facts=Witness.decode(reply,request)
        // Actual unchanged H1 on THIS retained channel echoes a separately fresh HELLO.
        val h1Nonce=Witness.nonce();h1Send(sub,1,1,h1Nonce+ByteArray(4))
        val hello=bounded{h1Read(sub)};check(hello.first==101&&hello.second.copyOfRange(0,32).contentEquals(h1Nonce))
        capabilities[sub]=hello.second.copyOfRange(32,64)
        val helper=issuer.helper(sub,nonce,facts);heldHelpers+=issuer to helper
        return helper to sub
    }
    override fun close(){
        heldHelpers.forEach{(issuer,helper)->issuer.invalidateHelper(helper)}
        // Actual socket-first retirement; no close/flush retry on uncertain native close.
        sockets.forEach{(s,c)->s.revokeOutput();s.close();check(s.rawCloseConfirmed());try{c.client.close()}catch(_:Exception){}}
        pool.shutdownNow();check(pool.awaitTermination(5,TimeUnit.SECONDS))
    }
    companion object{
        fun h1Send(sub:Session.Subsystem,type:Int,serial:Long,body:ByteArray){
            sub.outputStream.write(ByteBuffer.allocate(20+body.size).put("FXH1".toByteArray()).putShort(1).putShort(type.toShort()).putInt(body.size).putLong(serial).put(body).array());sub.outputStream.flush()
        }
        fun h1Read(sub:Session.Subsystem):Pair<Int,ByteArray>{
            val d=DataInputStream(sub.inputStream);val h=ByteArray(20);d.readFully(h);val b=ByteBuffer.wrap(h);val magic=ByteArray(4);b.get(magic);check(magic.contentEquals("FXH1".toByteArray())&&b.short==1.toShort());val type=b.short.toInt();val n=b.int;check(n in 0..32768);b.long
            return type to ByteArray(n).also(d::readFully)
        }
        fun packet(body:ByteArray)=ByteBuffer.allocate(body.size+4).putInt(body.size).put(body).array()
        fun request(id:Int,payload:ByteArray)=packet(ByteBuffer.allocate(41+payload.size).put(200.toByte()).putInt(id).putInt(32).put(Witness.NAME.toByteArray()).put(payload).array())
        fun receive(sub:Session.Subsystem):ByteArray{val d=DataInputStream(sub.inputStream);val n=d.readInt();check(n in 1..(1024*1024));return ByteArray(n).also(d::readFully)}
        fun send(sub:Session.Subsystem,bytes:ByteArray){sub.outputStream.write(bytes);sub.outputStream.flush()}
        fun init(sub:Session.Subsystem):ByteArray{send(sub,packet(byteArrayOf(1,0,0,0,3)));return receive(sub)}
    }
}

/** Native7 is unchanged; this verifies new wrapper transparency through genuine read/CD. */
class H2NativeEnvelopeFixtureTest {
    @Test fun actualBuiltinReadInputResultAndSameShellCdSurviveEnvelope(){
        Assume.assumeTrue(!System.getenv("FILEXPLORER_FIXTURE_STATE").isNullOrEmpty())
        H2Fixture().use{f->val ssh=f.connect();val issuer=ProofIssuer();val pair=f.helper(ssh,issuer);val sub=pair.second;val cap=f.capability(sub)
            var serial=1L;var nativeSequence=0L;val text=StringBuilder();val results=mutableSetOf<Long>();val nativeKinds=mutableListOf<String>();var count=0;var exiting=false
            fun send(type:Int,body:ByteArray)=H2Fixture.h1Send(sub,type,++serial,body)
            fun read():Pair<Int,ByteArray> {
                check(++count<=256){"Bounded H1 frame count"};val frame=f.bounded{H2Fixture.h1Read(sub)}
                when(frame.first){
                    102->{check(text.length+frame.second.size<=65536);text.append(frame.second.toString(Charsets.UTF_8))}
                    103->{val fields=frame.second.toString(Charsets.US_ASCII).split('|');check(fields.size==4){"Native format"};val at=fields[2].split(',');check(at.size==6&&at[0].matches(Regex("[0-9a-f]{16}"))){"Native owner"};check(at[2].toLong()==++nativeSequence){"Native sequence: ${fields[0]} expected $nativeSequence actual ${at[2]}"};nativeKinds+=fields[0]}
                    104->{check(frame.second.size==41&&frame.second.copyOfRange(0,32).contentEquals(cap)){"Input result capability"};check(frame.second[40]==1.toByte()){"Input result UNKNOWN"};results+=ByteBuffer.wrap(frame.second,32,8).long}
                }
                check(frame.first!=105&&(frame.first!=111||exiting)){"H1 loss ${frame.first}: ${frame.second.toString(Charsets.US_ASCII)}"};return frame
            }
            fun nativeUntil(kind:String):List<String>{repeat(128){val frame=read();if(frame.first==103){val fields=frame.second.toString(Charsets.US_ASCII).split('|');if(fields[0]==kind)return fields}};error("No native event")}
            fun input(id:Long,s:String)=send(3,cap+ByteBuffer.allocate(8).putLong(id).array()+s.toByteArray())
            fun control(id:Long,s:String)=send(4,cap+ByteBuffer.allocate(8).putLong(id).array()+s.toByteArray())
            send(2,cap+ByteBuffer.allocate(8).putShort(24).putShort(80).putInt(0).array())
            val cwd=nativeUntil("CWD");val at=cwd[2].split(',');val mapping=cwd[3].split(',');assertEquals("KNOWN",mapping[1])
            input(1,"typeset FX_H2_KEEP=kept; print -r -- H2_READING; read FX_H2_VALUE; print -r -- H2_VALUE:\$FX_H2_VALUE:\$PWD\n")
            while(!text.contains("\r\nH2_READING\r\n")||!results.contains(1))read()
            val target="/data/space dir";val targetHex=target.toByteArray().joinToString(""){"%02x".format(it.toInt() and 255)}
            val request=listOf(at[0],at[3],at[4],at[1],at[2],mapping[2],mapping[3],targetHex).joinToString(",")
            control(1,"CD_REQUEST|41|$request")
            // Native control can remain unread while builtin read owns the shell.
            // Submission is pending, NOT a fabricated immediate native QUEUED/SAFE.
            assertFalse(nativeKinds.contains("CD_RESULT"));assertTrue(results.contains(1))
            // Genuine ordinary input stays live while navigation waits on builtin read.
            input(2,"old-cwd-value\n")
            val applied=nativeUntil("CD_RESULT");assertEquals("41",applied[1]);assertTrue(applied[3].startsWith("APPLIED,CD_APPLIED,"));assertTrue(results.containsAll(listOf(1,2)))
            assertTrue(nativeKinds.contains("CD_QUEUED"));assertTrue(text.contains("H2_VALUE:old-cwd-value:/data\r\n"))
            val fields=applied[3].split(',');assertEquals(targetHex,fields[13]);assertEquals(targetHex,fields[15])
            control(0,"CD_ACK|41|${applied[3]}");assertEquals(applied[3],nativeUntil("CD_CONSUMED")[3])
            exiting=true;input(3,"print -r -- H2_STATE:\$FX_H2_KEEP:\$FX_H2_VALUE:\$PWD; exit\n")
            repeat(128){if(read().first==106){assertTrue(text.contains("H2_STATE:kept:old-cwd-value:/data/space dir"));return@use}}
            fail("Owned shell must exit/reap before success")
        }
    }
}

class H2FixtureTest {
    @Before fun requireFixture(){Assume.assumeTrue(!System.getenv("FILEXPLORER_FIXTURE_STATE").isNullOrEmpty())}
    private fun refused(block:()->Unit){try{block();fail("Required witness cannot silently fall back")}catch(_:Exception){}}
    @Test fun sameRootActualPublicDelegationBoundIssuerUtf8ReadOffsetAndLegacyAfterWitness(){
        H2Fixture().use{f->val ssh=f.connect();val issuer=ProofIssuer();val helper=f.helper(ssh,issuer).first
            val guarded=f.bounded{GuardedClient.open(ssh.client,issuer,helper)}
            assertSame(guarded.report.facts,issuer.resolve(guarded.report,guarded.membership))
            val path="/data/space dir/café 雪 🦎.txt";val expected=f.state.resolve("data/ssh/space dir/café 雪 🦎.txt").readBytes()
            assertTrue(guarded.client.ls("/data").any{it.name=="space dir"})
            guarded.client.open(path).use{file->val bytes=ByteArray(32768);val n=file.read(2,bytes,0,bytes.size);assertArrayEquals(expected.copyOfRange(2,expected.size),bytes.copyOf(n))}
            assertEquals(expected.size.toLong(),guarded.client.stat(path).size)
            guarded.client.open("/data/transfers/payload.bin").use{file->
                val large=ByteArray(300000);assertEquals(261120,file.read(0,large,0,large.size))
            }
            issuer.invalidate(guarded.membership);refused{issuer.resolve(guarded.report,guarded.membership)}
        }
    }
    @Test fun duplicateHistoricalSlotConflictingRequestAndOrdinaryTrafficRefusal(){
        H2Fixture().use{f->val ssh=f.connect();val issuer=ProofIssuer();val helper=f.helper(ssh,issuer).first;val sub=ssh.client.startSession().startSubsystem("sftp")
            assertEquals(2,H2Fixture.init(sub)[0].toInt())
            val payload=Witness.payload(helper.nonce,Witness.nonce());val request=H2Fixture.request(1,payload)
            H2Fixture.send(sub,request);val first=f.bounded{H2Fixture.receive(sub)};Witness.decode(first.copyOfRange(5,first.size),payload)
            H2Fixture.send(sub,request);assertArrayEquals(first,f.bounded{H2Fixture.receive(sub)})
            H2Fixture.send(sub,H2Fixture.request(2,payload));val conflict=f.bounded{H2Fixture.receive(sub)};assertEquals(3,ByteBuffer.wrap(conflict,9,4).int)
            val ordinary=ByteBuffer.allocate(9+5).put(200.toByte()).putInt(3).putInt(5).put("other".toByteArray()).array()
            H2Fixture.send(sub,H2Fixture.packet(ordinary));assertEquals(101.toByte(),f.bounded{H2Fixture.receive(sub)}[0])
            val second=ssh.client.startSession().startSubsystem("sftp");H2Fixture.init(second)
            H2Fixture.send(second,H2Fixture.packet(ordinary));f.bounded{H2Fixture.receive(second)}
            H2Fixture.send(second,request);val late=f.bounded{H2Fixture.receive(second)};assertEquals(3,ByteBuffer.wrap(late,9,4).int);assertEquals(4,ByteBuffer.wrap(late,25,4).int)
        }
    }
    @Test fun stockSftpOnlyUnsupportedHasNoFallbackAndPinFailureStaysStrict(){
        H2Fixture().use{f->val ssh=f.connect();val issuer=ProofIssuer();val helper=f.helper(ssh,issuer).first;val stock=f.connect("sftp-only")
            refused{f.bounded{GuardedClient.open(stock.client,issuer,helper)}}
            refused{f.connect(wrongPin=true)}
        }
    }
    @Test fun newActualClientMustProbeAndCrossClientReportCannotAuthorize(){
        H2Fixture().use{f->val ssh=f.connect();val issuer=ProofIssuer();val helper=f.helper(ssh,issuer).first
            val a=f.bounded{GuardedClient.open(ssh.client,issuer,helper)};val b=f.bounded{GuardedClient.open(ssh.client,issuer,helper)}
            assertFalse(a.report.facts.incarnation.contentEquals(b.report.facts.incarnation))
            refused{issuer.resolve(a.report,b.membership)};refused{ProofIssuer().resolve(a.report,a.membership)}
            issuer.invalidate(a.membership);assertNotNull(issuer.resolve(b.report,b.membership))
        }
    }
    @Test fun lostWitnessDoesNotBecomeAReusableAdmission(){
        H2Fixture().use{f->val ssh=f.connect();val issuer=ProofIssuer();val helper=f.helper(ssh,issuer).first
            val membership=issuer.reserve(helper,Any());val sub=ssh.client.startSession().startSubsystem("sftp");issuer.bind(membership,Any(),sub);H2Fixture.init(sub)
            H2Fixture.send(sub,H2Fixture.request(1,membership.request))
            // Deliberately discard unread response by invalidating custody before socket teardown.
            issuer.invalidate(membership);refused{issuer.admit(membership,helper.facts)}
        }
    }
    @Test fun outerNoPtyAccountCannotBypassExplicitInnerHelperPolicy(){
        H2Fixture().use{f->val ssh=f.connect(user="nopty");val sub=ssh.client.startSession().startSubsystem("filexplorer-helper-h2")
            assertEquals(-1,f.bounded{sub.inputStream.read()}) // explicit UID policy refuses before prefix/fork
        }
    }
}

/** Separate overlay invocation only: genuine different endpoint/container root/NS. */
class H2ForeignFixtureTest {
    @Test fun validForeignEndpointKernelReportStillRefusesMapping(){
        Assume.assumeTrue(!System.getenv("FILEXPLORER_FIXTURE_STATE").isNullOrEmpty())
        H2Fixture().use{f->val ssh=f.connect();val issuer=ProofIssuer();val helper=f.helper(ssh,issuer).first;val foreign=f.connect("sftp-only")
            val sub=foreign.client.startSession().startSubsystem("sftp");H2Fixture.init(sub)
            val membership=issuer.reserve(helper,Any());issuer.bind(membership,Any(),sub);H2Fixture.send(sub,H2Fixture.request(1,membership.request))
            val bytes=f.bounded{H2Fixture.receive(sub)};val facts=Witness.decode(bytes.copyOfRange(5,bytes.size),membership.request)
            assertFalse(helper.facts.namespace.contentEquals(facts.namespace))
            try{issuer.admit(membership,facts);fail("Foreign root and endpoint cannot map")}catch(_:IllegalArgumentException){}
        }
    }
}
