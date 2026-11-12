// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.HelperAdmission

interface HelperOpenToken
interface HelperSourceLease
sealed interface HelperAdmissionStatus {
    data object Admitted:HelperAdmissionStatus
    data class Pending(val stage:String):HelperAdmissionStatus
    data class RawReady(val session:SessionId):HelperAdmissionStatus // not core Live/Available
    data class Refused(val reason:FailureCode):HelperAdmissionStatus
    data class Unknown(val reason:String):HelperAdmissionStatus
}
enum class HelperInputKnowledge { DURABLE, MEMORY_ONLY, UNCERTAIN }
data class HelperInputStatus(val outcome:InputWriteOutcome?,val knowledge:HelperInputKnowledge,val consumePending:Boolean)
sealed interface HelperSourceDisposition {
    data object ReleasedReference:HelperSourceDisposition
    data class HeldLive(val source:SessionId):HelperSourceDisposition
    data class HeldUnknown(val source:SessionId?):HelperSourceDisposition
    data object LocalRetirementUnconfirmed:HelperSourceDisposition
}
sealed interface HelperShutdownDisposition {
    data object ReleasedLocalReferences:HelperShutdownDisposition
    data object HeldLive:HelperShutdownDisposition
    data object HeldUnknown:HelperShutdownDisposition
    data object LocalRetirementUnconfirmed:HelperShutdownDisposition
}
data class HelperOwnerCustody(val source:SessionId?,val status:HelperAdmissionStatus,val references:Int,
    val inputItems:Int,val inputBytes:Int,val rawOnlyHeld:Boolean,val framingUsable:Boolean,val innerPtyKnown:Boolean,val parentExited:Boolean)

/** Internal actual source port. Production owner constructs the only session instance;
 * no caller-supplied lease/path or arbitrary latest-tab routing enters this adapter. */
internal interface HelperSessionPort {
    val sessionId:SessionId
    fun begin(origin:InputOrigin):Outcome<InputIntent>
    fun abandon(intent:InputIntent):Outcome<Unit>
    fun encode(intent:InputIntent,bytes:ByteArray):Outcome<InputTicket>
    suspend fun flush(ticket:InputTicket):InputWriteOutcome
    suspend fun resize(size:TerminalSize):Outcome<Unit>
    suspend fun output(emit:suspend(ByteArray)->Unit):Outcome<Unit>
    suspend fun events(emit:suspend(ShellEvent)->Unit):Outcome<Unit>
}
internal class HelperSession(private val source:HelperSessionPort):TerminalSession,RegisteredTerminalInput {
    override val id get()=source.sessionId
    override fun beginInput(origin:InputOrigin)=source.begin(origin)
    override fun abandonInput(intent:InputIntent)=source.abandon(intent)
    override fun encodeInput(intent:InputIntent,encodedBytes:ByteArray)=source.encode(intent,encodedBytes)
    override suspend fun flushInput(ticket:InputTicket)=source.flush(ticket)
    override suspend fun writeInput(encodedBytes:ByteArray):Outcome<Unit> {
        val intent=when(val r=beginInput(InputOrigin.KEY)){is Outcome.Success->r.value;is Outcome.Failed->return r}
        val ticket=when(val r=encodeInput(intent,encodedBytes)){is Outcome.Success->r.value;is Outcome.Failed->{abandonInput(intent);return r}}
        return when(val r=flushInput(ticket)){
            InputWriteOutcome.Written->Outcome.Success(Unit)
            is InputWriteOutcome.Refused->Outcome.Failed(r.failure)
            is InputWriteOutcome.Unknown->Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,r.reason))
        }
    }
    override suspend fun resize(size:TerminalSize)=source.resize(size)
    override suspend fun observeOutput(emit:suspend(ByteArray)->Unit)=source.output(emit)
    override suspend fun observeEvents(emit:suspend(ShellEvent)->Unit)=source.events(emit)
    override suspend fun requestDirectory(requestId:NavigationRequestId,location:Location)=unmapped<Unit>()
    override suspend fun requestSafeBoundary(requestId:NavigationRequestId)=unmapped<Unit>()
    @Deprecated("Release the actual original source reference; never terminate remote work")
    override suspend fun close():Outcome<Unit> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Actual helper owner reference release required"))
    private fun <T> unmapped():Outcome<T> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Current mapping/custodian admission required; raw source grants no navigation authority"))
}

/** Internal test-source substitution point. Public Application construction always installs
 * the actual remote channel; callers cannot inject an untrusted facts-admission port. */
internal interface HelperOwnerChannel {
    suspend fun open(permit:suspend(dev.muntedcrocodile.filexplorer.remote.HelperStartStage)->Outcome<Unit>):dev.muntedcrocodile.filexplorer.remote.HelperOpenResult
    fun planned():dev.muntedcrocodile.filexplorer.remote.HelperPrefixMetadata
    suspend fun namespace():Outcome<dev.muntedcrocodile.filexplorer.remote.HelperIngressReceipt>
    fun resolve(receipt:dev.muntedcrocodile.filexplorer.remote.HelperIngressReceipt):Outcome<dev.muntedcrocodile.filexplorer.remote.HelperNamespaceObservation>
    fun metadata(receipt:dev.muntedcrocodile.filexplorer.remote.HelperIngressReceipt):Outcome<dev.muntedcrocodile.filexplorer.remote.HelperPrefixMetadata>
    suspend fun read(emit:suspend(ByteArray)->Unit):Outcome<Unit>
    suspend fun stderr():Outcome<Unit>
    suspend fun submit(bytes:ByteArray):dev.muntedcrocodile.filexplorer.remote.HelperSubmitResult
    fun identityLost()
    fun local():dev.muntedcrocodile.filexplorer.remote.HelperLocalDisposition
}
internal fun interface HelperOwnerChannelFactory {
    fun create(profile:dev.muntedcrocodile.filexplorer.remote.SftpProfile,route:dev.muntedcrocodile.filexplorer.remote.SshRoutePermit,
        routes:dev.muntedcrocodile.filexplorer.remote.SshRouteAuthority,permit:dev.muntedcrocodile.filexplorer.remote.HelperDeploymentPermit,
        deployments:dev.muntedcrocodile.filexplorer.remote.HelperDeploymentAuthority,custody:dev.muntedcrocodile.filexplorer.remote.HelperChannelCustody):Outcome<HelperOwnerChannel>
    companion object {
        fun production()=HelperOwnerChannelFactory{profile,route,routes,permit,deployments,custody->
            when(val r=dev.muntedcrocodile.filexplorer.remote.SshHelperChannel.admit(profile,route,routes,permit,deployments,custody)){
                is Outcome.Failed->r
                is Outcome.Success->Outcome.Success(object:HelperOwnerChannel{
                    val actual=r.value
                    override suspend fun open(permit:suspend(dev.muntedcrocodile.filexplorer.remote.HelperStartStage)->Outcome<Unit>)=actual.open(permit)
                    override fun planned()=actual.plannedNamespace()
                    override suspend fun namespace()=actual.namespace()
                    override fun resolve(receipt:dev.muntedcrocodile.filexplorer.remote.HelperIngressReceipt)=actual.resolveNamespace(receipt)
                    override fun metadata(receipt:dev.muntedcrocodile.filexplorer.remote.HelperIngressReceipt)=actual.namespaceMetadata(receipt)
                    override suspend fun read(emit:suspend(ByteArray)->Unit)=actual.readFrames{event->when(event){
                        is dev.muntedcrocodile.filexplorer.remote.HelperChannelEvent.Bytes->emit(event.bytes)
                        dev.muntedcrocodile.filexplorer.remote.HelperChannelEvent.Eof,dev.muntedcrocodile.filexplorer.remote.HelperChannelEvent.Lost->throw java.io.IOException("Actual helper stream ended")
                    }}
                    override suspend fun stderr()=actual.drainStderr()
                    override suspend fun submit(bytes:ByteArray)=when(val encoded=dev.muntedcrocodile.filexplorer.remote.HelperClientFrame.fromEncoded(bytes)){
                        is Outcome.Failed->dev.muntedcrocodile.filexplorer.remote.HelperSubmitResult.RefusedNoSend
                        is Outcome.Success->actual.submit(encoded.value)
                    }
                    override fun identityLost()=actual.identityLost()
                    override fun local()=actual.localDisposition()
                })
            }
        }
    }
}
