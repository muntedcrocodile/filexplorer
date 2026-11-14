// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.connection.channel.direct.SessionChannel
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

internal enum class CustodianIoStage { CAPTURED, ALLOCATING, CONNECT, AUTHENTICATE, CHANNEL, SUBSYSTEM, STREAM }
internal enum class CustodianIoSettlement { IO_AND_SSHJ_THREADS_CONFIRMED, HELD }
internal sealed interface CustodianSend {
    data class Submitted(val serial:Long):CustodianSend // transport submission ONLY
    data class Unknown(val serial:Long):CustodianSend
}
internal data class CustodianIoFacts(val stage:CustodianIoStage,val subsystemMayExist:Boolean,val stopped:Boolean,val receiverUnknown:Boolean,val resources:CustodianResourceFacts,val threads:CustodianThreadFacts)

private val custodianIoDependency=ThreadLocal<CustodianSshjIo?>()
/** Negative dependency only. Empty/false is never closure or admission proof. */
fun hasCustodianIoRetirementDependencyOnCurrentThread():Boolean=custodianIoDependency.get()!=null

/** NEW fixed-subsystem IO composition, selected by no App/old transport. It owns
 * actual socket/client/session/subsystem references before getters or callbacks.
 * The future upper actual opening owns and joins its coroutine workers separately.
 * This component never issues controller/source/namespace/route authority. */
internal class CustodianSshjIo private constructor(profile:SftpProfile,private val hooks:Hooks) {
    internal class Hooks(val sockets:()->OwnedSshSocket={CustodianSshjSocket()},val afterClientCaptured:(SSHClient)->Unit={})
    companion object {
        const val SUBSYSTEM="filexplorer-custodian-s8"
        fun capture(profile:SftpProfile,retain:(CustodianSshjIo)->Unit):CustodianSshjIo=capture(profile,Hooks(),retain)
        internal fun captureForHostProof(profile:SftpProfile,hooks:Hooks,retain:(CustodianSshjIo)->Unit)=capture(profile,hooks,retain)
        private fun capture(profile:SftpProfile,hooks:Hooks,retain:(CustodianSshjIo)->Unit):CustodianSshjIo {
            val actual=CustodianSshjIo(profile,hooks) // pure bounded field copies only
            val old=custodianIoDependency.get();custodianIoDependency.set(actual)
            try{retain(actual)}catch(primary:Throwable){actual.firstFailure.compareAndSet(null,primary);actual.receiverUnknown.set(true);actual.requestClose();throw primary}
            finally{custodianIoDependency.set(old)}
            return actual
        }
    }
    private val endpoint=profile.endpoint
    private val username=profile.username
    private val timeout=profile.timeoutMillis
    private var credentials:SftpCredentials?=profile.credentials
    private val pins=profile.hostKeys.also{require(it.size in 1..16)}.map{it.algorithm to it.wire.copyOf()}
    private val resources=CustodianOwnedResources()
    private val threads=CustodianSshjThreads()
    private val started=AtomicBoolean();private val stopped=AtomicBoolean();private val receiverUnknown=AtomicBoolean()
    private val stderrStarted=AtomicBoolean()
    private val firstFailure=AtomicReference<Throwable?>()
    @Volatile private var stage=CustodianIoStage.CAPTURED
    @Volatile private var subsystemMayExist=false
    @Volatile private var actualSocket:OwnedSshSocket?=null
    @Volatile private var input:CustodianWireReader?=null
    @Volatile private var output:OutputStream?=null
    @Volatile private var stderr:InputStream?=null
    private val sending=Any();private var serial=0L
    init {
        require(endpoint.host.length in 1..253&&endpoint.host.none{it.isISOControl()||it in "\\%@?#/"})
        require(username.length in 1..1024)
    }
    fun inspect()=CustodianIoFacts(stage,subsystemMayExist,stopped.get(),receiverUnknown.get(),resources.inspect(),threads.inspect())
    internal fun originalFailure():Throwable?=firstFailure.get()
    /** Negative liveness gate only, never proof of authenticated membership. */
    internal fun framingLost():Boolean {
        val socket=actualSocket
        return stopped.get()||stage!=CustodianIoStage.STREAM||socket==null||socket.outputRevoked()||socket.rawCloseState()!=OwnedSshSocket.RawClose.UNATTEMPTED
    }
    private fun <T> actual(action:()->T):T=resources.call {
        val old=custodianIoDependency.get();custodianIoDependency.set(this)
        try{action()}finally{custodianIoDependency.set(old)}
    }
    /** Only pure revocation/signalling; safe inside the SAME SSHJ output monitor. */
    fun requestClose(){stopped.set(true);resources.requestClose()}
    private fun phase(next:CustodianIoStage,before:(CustodianIoStage)->Unit){
        if(stopped.get())throw IOException("Custodian opening stopped")
        stage=next
        before(next) // issuer/journal work belongs outside every registry/stream monitor
        if(stopped.get())throw IOException("Custodian opening stopped")
    }
    /** Blocking original producer. Upper owner captures its actual task before
     * starting this call. Exactly one connection; no retry/reconnect/fallback. */
    fun open(before:(CustodianIoStage)->Unit={}) {
        if(hasCustodianIoRetirementDependencyOnCurrentThread())throw IOException("Custodian producer reentry refused")
        if(!started.compareAndSet(false,true))throw IOException("Custodian opening already started")
        try{actual {
            phase(CustodianIoStage.ALLOCATING,before)
            val socket=resources.socket(hooks.sockets)
            actualSocket=socket
            val client=resources.client{threads.allocateClient()}
            hooks.afterClientCaptured(client) // actual references retained by BOTH ledgers first
            configure(client,socket)
            phase(CustodianIoStage.CONNECT,before)
            // Includes all SSHClient.onConnect starts, auth and channel producers.
            // Neither the client, Config nor KeepAlive escapes the production API.
            threads.connecting(client){
                client.connect(endpoint.host,endpoint.port)
                phase(CustodianIoStage.AUTHENTICATE,before);authenticate(client)
                phase(CustodianIoStage.CHANNEL,before)
                val session=resources.session{client.startSession()}
                val actualSession=session as? SessionChannel?:throw IOException("Unexpected custodian SSHJ session")
                session.autoExpand=false
                phase(CustodianIoStage.SUBSYSTEM,before)
                subsystemMayExist=true // BEFORE potentially effective subsystem request
                val subsystem=resources.subsystem{session.startSubsystem(SUBSYSTEM)}
                // Actual returned channel references precede ALL stream getters.
                val actualInput=subsystem.inputStream
                val actualOutput=subsystem.outputStream
                val actualError=actualSession.errorStream // no empty stderr substitution
                input=CustodianWireReader(actualInput);output=actualOutput;stderr=actualError
                phase(CustodianIoStage.STREAM,before)
            }
        }}catch(primary:Throwable){firstFailure.compareAndSet(null,primary);requestClose();throw primary}
        finally{credentials=null}
    }
    private fun configure(client:SSHClient,socket:OwnedSshSocket) {
        val config=client.transport.config
        config.keyExchangeFactories=config.keyExchangeFactories.filter{it.name in SshPtySecurity.KEX}
        config.cipherFactories=config.cipherFactories.filter{it.name in SshPtySecurity.CIPHERS}
        config.macFactories=config.macFactories.filter{it.name in SshPtySecurity.MACS}
        config.keyAlgorithms=config.keyAlgorithms.filter{it.name in SshPtySecurity.KEYS}
        config.compressionFactories=config.compressionFactories.filter{it.name=="none"}
        require(config.keyExchangeFactories.isNotEmpty()&&config.cipherFactories.isNotEmpty()&&config.macFactories.isNotEmpty()&&config.keyAlgorithms.isNotEmpty()&&config.compressionFactories.isNotEmpty())
        config.timeoutMs=timeout;config.maxCircularBufferSize=256*1024
        config.channelReadTimeoutMs=0;config.channelErrorReadTimeoutMs=0
        client.connectTimeout=timeout;client.timeout=0
        client.connection.windowSize=128*1024L;client.connection.maxPacketSize=16384
        // Configured before connecting, and never exported. Keepalive is disabled
        // for this selection; its actual original Thread is nevertheless retained.
        client.connection.keepAlive.keepAliveInterval=0
        val handedOut=AtomicBoolean()
        client.socketFactory=object:SocketFactory(){
            override fun createSocket():Socket {if(!handedOut.compareAndSet(false,true))throw IOException("Custodian socket already issued");return socket}
            override fun createSocket(host:String,port:Int):Socket=throw IOException("Alternate custodian allocator refused")
            override fun createSocket(host:String,port:Int,local:InetAddress,localPort:Int):Socket=throw IOException("Alternate custodian allocator refused")
            override fun createSocket(host:InetAddress,port:Int):Socket=throw IOException("Alternate custodian allocator refused")
            override fun createSocket(host:InetAddress,port:Int,local:InetAddress,localPort:Int):Socket=throw IOException("Alternate custodian allocator refused")
        }
        client.addHostKeyVerifier(object:HostKeyVerifier {
            override fun verify(hostname:String,port:Int,key:PublicKey):Boolean {
                val wire=Buffer.PlainBuffer().putPublicKey(key).compactData
                return hostname==endpoint.host&&port==endpoint.port&&pins.any{MessageDigest.isEqual(it.second,wire)}
            }
            override fun findExistingAlgorithms(hostname:String,port:Int)=pins.map{it.first}
        })
    }
    private fun authenticate(client:SSHClient) {
        val provider=credentials?:throw IOException("Custodian credentials unavailable")
        credentials=null
        provider.acquire().use{credential->when(credential){
            is SftpCredential.Password->{
                require(credential.chars.size<=16384)
                client.auth(username,net.schmizz.sshj.userauth.method.AuthPassword(object:net.schmizz.sshj.userauth.password.PasswordFinder {
                    override fun reqPassword(resource:net.schmizz.sshj.userauth.password.Resource<*>?)=credential.chars.copyOf()
                    override fun shouldRetry(resource:net.schmizz.sshj.userauth.password.Resource<*>?)=false
                }))
            }
            is SftpCredential.PrivateKey->{
                require(credential.pem.size in 1..1048576&&(credential.passphrase?.size?:0)<=16384)
                val pass=credential.passphrase
                val finder=if(pass==null)null else object:net.schmizz.sshj.userauth.password.PasswordFinder {
                    override fun reqPassword(resource:net.schmizz.sshj.userauth.password.Resource<*>?)=pass.copyOf()
                    override fun shouldRetry(resource:net.schmizz.sshj.userauth.password.Resource<*>?)=false
                }
                client.authPublickey(username,client.loadKeys(credential.pem.toString(Charsets.UTF_8),null,finder))
            }
        }}
    }
    /** Exact S8 framing only. Receipt/controller membership belongs to the upper
     * private ingress. EOF/malformed data irrevocably stops this IO selection. */
    fun read():CustodianWireFrame?=actual {
        try{checkNotNull(input).read().also{if(it==null)requestClose()}}
        catch(primary:Throwable){firstFailure.compareAndSet(null,primary);requestClose();throw primary}
    }
    fun send(type:Int,payload:ByteArray):CustodianSend=actual {synchronized(sending){
        if(stopped.get()||serial>=CustodianS8Wire.LIMIT)throw IOException("Custodian send stopped")
        val next=serial+1
        val frame=CustodianS8Wire.encodeClient(type,next,payload)
        val out=output?:throw IOException("Custodian stream unavailable")
        serial=next
        synchronized(out) output@{
            if(stopped.get())return@output CustodianSend.Unknown(next)
            try{out.write(frame);out.flush();CustodianSend.Submitted(next)}
            catch(primary:Throwable){firstFailure.compareAndSet(null,primary);requestClose();if(primary is java.util.concurrent.CancellationException)throw primary;CustodianSend.Unknown(next)}
        }
    }}
    /** Separate bounded-buffer drain; bytes never enter control/DATA/Native state. */
    fun drainStderr()=actual {
        if(!stderrStarted.compareAndSet(false,true))throw IOException("Custodian stderr already started")
        try{val stream=stderr?:throw IOException("Custodian stderr unavailable");val buffer=ByteArray(16384)
            while(!stopped.get()){
                val n=stream.read(buffer)
                if(n==-1)break
                if(n !in 1..buffer.size)throw IOException("Invalid custodian stderr count")
            }
        }catch(primary:Throwable){firstFailure.compareAndSet(null,primary);requestClose();throw primary}
    }
    /** LOCAL IO+SSHJ-thread facets only; upper coroutine task/scope joins and route
     * publication must still acknowledge before any application owner can retire. */
    suspend fun settleIo(timeoutMillis:Long=1000):CustodianIoSettlement {
        if(hasCustodianIoRetirementDependencyOnCurrentThread())return CustodianIoSettlement.HELD
        requestClose();threads.fenceFutureStarts()
        val resourcesKnown=resources.settleResources()
        if(resourcesKnown!=CustodianResourceSettlement.RESOURCES_CONFIRMED)return CustodianIoSettlement.HELD
        val threadsKnown=withContext(Dispatchers.IO){threads.joinThreads(timeoutMillis)}
        return if(!receiverUnknown.get()&&threadsKnown==CustodianThreadSettlement.THREADS_JOINED)CustodianIoSettlement.IO_AND_SSHJ_THREADS_CONFIRMED else CustodianIoSettlement.HELD
    }
}
