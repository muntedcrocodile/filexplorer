// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/** New actual channel, no changes to raw/H1 transport or security configuration. Authority
 * comes from actual injected route/deployment membership and this channel's ingress only.
 * All producer calls survive cancellation of awaiters and remain discoverable in custody. */
class SshHelperChannel private constructor(private val profile:SftpProfile,private val route:SshRoutePermit,
    private val routes:SshRouteAuthority,private val deployment:HelperDeploymentPermit,
    private val deployments:HelperDeploymentAuthority,private val expected:HelperDeploymentFacts,
    private val use:SshUsePermit,private val socket:OwnedSshSocket,private val io:HelperChannelIo,
    private val custody:HelperChannelCustody,private val entry:HelperChannelCustody.Entry) {
    private class Receipt(val facts:HelperNamespaceObservation):HelperIngressReceipt
    private val lock=Any();private val writer=Mutex();private val reading=AtomicBoolean()
    private val calls=MutableStateFlow(0);private val stopped=AtomicBoolean();private val closing=AtomicBoolean()
    private val closeFinished=CompletableDeferred<HelperLocalDisposition>()
    private val rawSettled=CompletableDeferred<Unit>()
    private val retirement=SshLocalRetirement(socket)
    private var opened=false;private var accepted=false
    private var useStarted=false;private var loss=false
    private var serial=0L;private var session:Session?=null;private var subsystem:Session.Subsystem?=null
    private var stage=HelperStartStage.CONNECT
    private var helperMayExist=false;private var cleanup=false
    private var permit:(suspend(HelperStartStage)->Outcome<Unit>)?=null
    private val nonce=ByteArray(32).also{SecureRandom().nextBytes(it)}
    private val request=HelperPrefix.request(nonce,expected)
    private var prefixStarted=false;private var receipt:Receipt?=null
    init {custody.attach(entry,this)}
    companion object {
        fun admit(profile:SftpProfile,route:SshRoutePermit,routes:SshRouteAuthority,
            deployment:HelperDeploymentPermit,deployments:HelperDeploymentAuthority,custody:HelperChannelCustody):Outcome<SshHelperChannel> =
            construct(profile,route,routes,deployment,deployments,custody,::OwnedSshSocket){p,s->SshjHelperChannelIo(p,s)}
        internal fun construct(profile:SftpProfile,route:SshRoutePermit,routes:SshRouteAuthority,
            deployment:HelperDeploymentPermit,deployments:HelperDeploymentAuthority,custody:HelperChannelCustody,
            sockets:()->OwnedSshSocket,ios:(SftpProfile,OwnedSshSocket)->HelperChannelIo):Outcome<SshHelperChannel> {
            var entry:HelperChannelCustody.Entry?=null;var socket:OwnedSshSocket?=null;var use:SshUsePermit?=null
            return try {
                // Capacity BEFORE authority-use/socket/SSHJ allocation. No registry lock spans callbacks.
                entry=custody.reserve();routes.verifyProfile(route,profile).value()
                val facts=deployments.resolve(deployment,route,profile).value()
                require(facts.endpoint==profile.endpoint)
                if(facts.protocol!=HelperProtocolSelection.H2_NATIVE7_V1||facts.custody!=HelperCustodyKind.HOST_PROOF_ONLY)throw IOException("Custodian protocol not implemented")
                use=routes.reserveNewUse(route).value();socket=sockets();custody.socket(entry,socket)
                val actual=SshHelperChannel(profile,route,routes,deployment,deployments,facts,use,socket,ios(profile,socket),custody,entry)
                routes.bindRetirement(use,actual.retirement).value();Outcome.Success(actual)
            }catch(_:Exception){
                val registered=entry?.actual
                if(registered!=null)registered.requestLocalRetirement()
                else if(socket!=null){socket.revokeOutput();try{socket.close();use?.let{routes.completeUse(it,SshUseDisposition.LOCAL_NO_SEND).value()};entry?.let{custody.retireNoRemote(it)}}catch(_:Exception){use?.let{routes.completeUse(it,SshUseDisposition.UNKNOWN)}}}
                else {use?.let{routes.completeUse(it,SshUseDisposition.LOCAL_NO_SEND)};entry?.let{custody.retireNoRemote(it)}}
                Outcome.Failed(Failure(FailureCode.DENIED,"Helper channel admission refused; any uncertain actual resource remains held"))
            }
        }
        private fun <T> Outcome<T>.value():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw SftpIoException(failure)}
    }
    private suspend fun <T> actual(action:suspend()->T):T {
        calls.update{if(it>=32)throw IOException("Helper actual-call capacity");it+1}
        try {return withContext(NonCancellable+Dispatchers.IO){if(stopped.get())throw IOException("Helper output retired");action()}}
        finally {calls.update{it-1}}
    }
    private suspend fun phase(next:HelperStartStage){
        if(stopped.get())throw IOException("Helper stopped")
        routes.verifyProfile(route,profile).value()
        val current=deployments.resolve(deployment,route,profile).value()
        if(current.endpoint!=expected.endpoint||current.policyHex!=expected.policyHex||current.policyGeneration!=expected.policyGeneration||current.protocol!=expected.protocol||current.custody!=expected.custody||current.sourceSelection!=expected.sourceSelection)throw IOException("Helper deployment changed")
        checkNotNull(permit)(next).value()
        routes.checkStartup(use).value();synchronized(lock){useStarted=true;stage=next}
    }
    suspend fun open(stagePermit:suspend(HelperStartStage)->Outcome<Unit>):HelperOpenResult=actual {
        synchronized(lock){if(opened)throw IOException("Helper already opened");opened=true;permit=stagePermit}
        try {
            phase(HelperStartStage.CONNECT);io.connect()
            phase(HelperStartStage.AUTHENTICATE);io.authenticate()
            phase(HelperStartStage.CHANNEL);session=io.session().also{it.autoExpand=false}
            phase(HelperStartStage.SUBSYSTEM);synchronized(lock){helperMayExist=true}
            subsystem=checkNotNull(session).startSubsystem(SshHelperSubsystem.NAME)
            synchronized(lock){accepted=true};HelperOpenResult.Accepted
        }catch(_:Exception){
            val result=synchronized(lock){loss=true;if(helperMayExist)HelperOpenResult.Unknown(stage,true) else HelperOpenResult.Refused(FailureCode.DISCONNECTED)}
            requestLocalRetirement()
            if(synchronized(lock){helperMayExist})runCatching{routes.completeUse(use,SshUseDisposition.UNKNOWN)}
            result
        }
    }
    suspend fun namespace():Outcome<HelperIngressReceipt> = try { actual {
        synchronized(lock){if(!accepted||prefixStarted||loss)throw IOException("Helper prefix unavailable");prefixStarted=true}
        phase(HelperStartStage.NAMESPACE)
        val sub=checkNotNull(subsystem)
        val bytes=HelperPrefix.wire(request)
        val finished=AtomicBoolean()
        val deadline=CoroutineScope(Dispatchers.IO).launch { delay(profile.timeoutMillis.toLong());if(!finished.get())identityLost() }
        val namespace=try { writeOriginal(sub,bytes);HelperPrefix.read(sub.inputStream,request) }
            finally { finished.set(true);deadline.cancel() }
        val token=Receipt(HelperNamespaceObservation(profile.endpoint,namespace,nonce))
        synchronized(lock){if(loss||stopped.get())throw IOException("Helper namespace lost");receipt=token}
        routes.completeUse(use,SshUseDisposition.HELD_AUTHENTICATED).value()
        Outcome.Success(token)
    }}catch(cancel:CancellationException){throw cancel}
    catch(_:Exception){identityLost();Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Helper prefix admission unknown; original resource held"))}
    /** Exact original write-ahead metadata only; no receipt or namespace authority. */
    fun plannedNamespace():HelperPrefixMetadata=HelperPrefixMetadata(SftpNamespaceWire.hex(request),"")
    /** Received knowledge survives loss. Resolve separately for current authority. */
    fun receivedNamespace():Outcome<HelperIngressReceipt> = synchronized(lock){
        receipt?.let{Outcome.Success(it)}?:Outcome.Failed(Failure(FailureCode.DENIED,"No actual helper prefix received"))
    }
    fun resolveNamespace(token:HelperIngressReceipt):Outcome<HelperNamespaceObservation> {
        val original=synchronized(lock){receipt?.takeIf{it===token&&!loss&&!stopped.get()}}
            ?:return Outcome.Failed(Failure(FailureCode.DENIED,"Foreign/stale helper ingress receipt"))
        try {
            routes.verifyProfile(route,profile).value()
            val current=deployments.resolve(deployment,route,profile).value()
            if(current.endpoint!=expected.endpoint||current.policyHex!=expected.policyHex||current.policyGeneration!=expected.policyGeneration||current.protocol!=expected.protocol||current.custody!=expected.custody||current.sourceSelection!=expected.sourceSelection)throw IOException("Helper deployment changed")
        }catch(_:Exception){return Outcome.Failed(Failure(FailureCode.CHANGED,"Helper current route/deployment unavailable"))}
        return synchronized(lock){if(receipt!==original||loss||stopped.get())Outcome.Failed(Failure(FailureCode.DENIED,"Helper ingress lost"))else Outcome.Success(original.facts)}
    }
    fun namespaceMetadata(token:HelperIngressReceipt):Outcome<HelperPrefixMetadata> = synchronized(lock){
        receipt?.takeIf{it===token}?.let{Outcome.Success(HelperPrefixMetadata(SftpNamespaceWire.hex(request),SftpNamespaceWire.hex(it.facts.namespace.encoded())))}
            ?:Outcome.Failed(Failure(FailureCode.DENIED,"Foreign helper prefix metadata"))
    }
    fun historicalNamespace(token:HelperIngressReceipt):Outcome<HelperNamespaceObservation> = synchronized(lock){
        receipt?.takeIf{it===token}?.let{Outcome.Success(it.facts)}?:Outcome.Failed(Failure(FailureCode.DENIED,"Foreign helper receipt"))
    }
    private fun writeOriginal(sub:Session.Subsystem,bytes:ByteArray){
        val out=sub.outputStream
        synchronized(out){
            if(stopped.get()||socket.outputRevoked())throw IOException("Helper output revoked")
            try{out.write(bytes);out.flush()}catch(e:Throwable){socket.revokeOutput();throw e}
        }
    }
    suspend fun submit(frame:HelperClientFrame):HelperSubmitResult=try { actual {writer.withLock{
        val sub=synchronized(lock){if(loss||receipt==null||frame.serial!=serial+1||serial>=999999999L)return@withLock HelperSubmitResult.RefusedNoSend
            serial=frame.serial;checkNotNull(subsystem)}
        val finished=AtomicBoolean()
        val deadline=CoroutineScope(Dispatchers.IO).launch{delay(profile.timeoutMillis.toLong());if(!finished.get())identityLost()}
        try{writeOriginal(sub,frame.bytes);if(stopped.get())HelperSubmitResult.Unknown else HelperSubmitResult.Submitted}
        catch(_:Exception){identityLost();HelperSubmitResult.Unknown}
        finally{finished.set(true);deadline.cancel()}
    }}}catch(cancel:CancellationException){throw cancel}
    catch(_:Exception){HelperSubmitResult.RefusedNoSend}
    /** Prefix must finish before this one actual stream reader; no unrelated reads/consumers. */
    suspend fun readFrames(emit:suspend(HelperChannelEvent)->Unit):Outcome<Unit> = try { actual {
        if(!reading.compareAndSet(false,true))throw IOException("One helper stream reader")
        try {
            val sub=synchronized(lock){if(receipt==null||loss)throw IOException("Helper stream unadmitted");checkNotNull(subsystem)}
            val bytes=ByteArray(16384)
            while(!stopped.get()){
                val n=sub.inputStream.read(bytes)
                if(n==-1){identityLost();emit(HelperChannelEvent.Eof);break}
                if(n !in 1..bytes.size)throw IOException("Invalid helper stream read count")
                emit(HelperChannelEvent.Bytes(bytes.copyOf(n)))
            }
            Outcome.Success(Unit)
        }finally{reading.set(false)}
    }}catch(_:Exception){identityLost();Outcome.Failed(Failure(FailureCode.DISCONNECTED,"Helper authenticated stream lost"))}
    /** Fair independent bounded stderr discard. NEVER decoded as control or joined to DATA. */
    suspend fun drainStderr():Outcome<Unit> = try {actual {
        val stream=io.stderr();val bytes=ByteArray(16384)
        while(!stopped.get()){
            val n=stream.read(bytes)
            if(n==-1)break
            if(n !in 1..bytes.size)throw IOException("Invalid helper stderr read count")
        };Outcome.Success(Unit)
    }}catch(_:Exception){identityLost();Outcome.Failed(Failure(FailureCode.DISCONNECTED,"Helper stderr unavailable"))}
    fun identityLost(){
        synchronized(lock){loss=true};requestLocalRetirement() // revoke/close before any external callback
        runCatching{routes.completeUse(use,SshUseDisposition.UNKNOWN)}
    }
    fun localDisposition():HelperLocalDisposition=synchronized(lock){HelperLocalDisposition(
        when(socket.rawCloseState()){OwnedSshSocket.RawClose.UNATTEMPTED->if(closing.get())HelperRawRetirement.REQUESTED else HelperRawRetirement.OPEN
            OwnedSshSocket.RawClose.IN_PROGRESS->HelperRawRetirement.REQUESTED;OwnedSshSocket.RawClose.CONFIRMED->HelperRawRetirement.CONFIRMED;OwnedSshSocket.RawClose.FAILED->HelperRawRetirement.UNCONFIRMED},calls.value,socket.nativeOutputCalls(),cleanup,helperMayExist)}
    fun requestLocalRetirement(){
        socket.revokeOutput();stopped.set(true)
        if(!closing.compareAndSet(false,true))return
        CoroutineScope(Dispatchers.IO).launch {
            try{if(socket.rawCloseState()==OwnedSshSocket.RawClose.UNATTEMPTED)socket.close()}catch(_:Throwable){}finally{rawSettled.complete(Unit)}
            calls.first{it==0};socket.awaitNativeOutputSettlement()
            if(socket.rawCloseConfirmed()){
                try{io.close();synchronized(lock){cleanup=true}}catch(_:Exception){}
                val knownNoHelper=synchronized(lock){!helperMayExist}
                if(knownNoHelper&&localDisposition().localRetired){
                    runCatching {
                        val result=routes.completeUse(use,if(useStarted)SshUseDisposition.LOCAL_RETIRED else SshUseDisposition.LOCAL_NO_SEND,retirement)
                        if(result is Outcome.Success)custody.retireNoRemote(entry)
                    } // a failed actual route retirement leaves the canonical custody entry held
                }
            }
            closeFinished.complete(localDisposition())
        }
    }
    suspend fun awaitLocalRetirement():HelperLocalDisposition{requestLocalRetirement();return closeFinished.await()}
}

internal interface HelperChannelIo:AutoCloseable {
    fun connect();fun authenticate();fun session():Session;fun stderr():java.io.InputStream
}
private class SshjHelperChannelIo(private val profile:SftpProfile,socket:OwnedSshSocket):HelperChannelIo {
    private val security=SshPtySecurity(profile,socket)
    override fun connect()=security.client.connect(profile.endpoint.host,profile.endpoint.port)
    override fun authenticate()=security.authenticate()
    private var returned:Session?=null
    private var live:net.schmizz.sshj.connection.channel.direct.SessionChannel?=null
    override fun session():Session {
        val actual=security.client.startSession();returned=actual // BEFORE cast/getter/autoExpand
        live=actual as? net.schmizz.sshj.connection.channel.direct.SessionChannel ?:throw IOException("Unexpected SSHJ session implementation")
        return actual
    }
    override fun stderr():java.io.InputStream=checkNotNull(live).errorStream
    override fun close(){security.forgetPendingCredentials();returned?.close();security.client.close()}
}
