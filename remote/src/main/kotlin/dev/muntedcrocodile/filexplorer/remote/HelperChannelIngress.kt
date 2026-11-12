// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import java.io.IOException
import java.nio.ByteBuffer

interface HelperDeploymentPermit
enum class HelperProtocolSelection { H2_NATIVE7_V1, CUSTODIAN_V2 }
enum class HelperCustodyKind { HOST_PROOF_ONLY, PERSISTENT_CUSTODIAN }
/** Expected admin/deployment facts, not binary attestation or a permit. */
class HelperDeploymentFacts(val endpoint:RemoteEndpoint,val protocol:HelperProtocolSelection,
    val custody:HelperCustodyKind,val policyHex:String,val policyGeneration:Long,val sourceSelection:String) {
    init { require(policyHex.length==32&&policyHex.all{it in "0123456789abcdef"}&&policyGeneration>0)
        require(sourceSelection.length in 1..128&&sourceSelection.all{it.code in 33..126}) }
    internal fun policy()=ByteArray(16){policyHex.substring(it*2,it*2+2).toInt(16).toByte()}
}
interface HelperDeploymentAuthority {
    fun resolve(permit:HelperDeploymentPermit,route:SshRoutePermit,profile:SftpProfile):Outcome<HelperDeploymentFacts>
}
interface HelperIngressReceipt
/** Immutable UNTRUSTED private-journal values, never an ingress receipt/admission. */
class HelperPrefixMetadata(val requestHex:String,val receiptHex:String) {
    init {require(requestHex.length==192&&requestHex.all{it in "0123456789abcdef"})
        require((receiptHex.isEmpty()||receiptHex.length==416)&&receiptHex.all{it in "0123456789abcdef"})}
}
enum class HelperStartStage { CONNECT, AUTHENTICATE, CHANNEL, SUBSYSTEM, NAMESPACE }
sealed interface HelperOpenResult {
    data object Accepted:HelperOpenResult // subsystem only; no READY/mapped capability
    data class Refused(val code:FailureCode):HelperOpenResult
    data class Unknown(val stage:HelperStartStage,val helperMayExist:Boolean):HelperOpenResult
}
sealed interface HelperSubmitResult {
    data object Submitted:HelperSubmitResult // never INPUT_RESULT or native CD acknowledgment
    data object RefusedNoSend:HelperSubmitResult
    data object Unknown:HelperSubmitResult
}
sealed interface HelperChannelEvent {
    /** Fixed bounded authenticated stream chunks; terminal codec validates H1 header/body
     * BEFORE variable body allocation. Child DATA cannot bypass that codec as control. */
    class Bytes internal constructor(val bytes:ByteArray):HelperChannelEvent
    data object Eof:HelperChannelEvent
    data object Lost:HelperChannelEvent
}
class HelperClientFrame private constructor(internal val bytes:ByteArray,internal val serial:Long,internal val type:Int) {
    companion object {
        fun fromEncoded(bytes:ByteArray):Outcome<HelperClientFrame> = try {
            require(bytes.size in 20..32788)
            val b=ByteBuffer.wrap(bytes);require(b.int==0x46584831&&b.short.toInt()==1)
            val type=b.short.toInt() and 65535;val n=b.int.toLong() and 0xffffffffL;val serial=b.long
            require(n==bytes.size-20L&&serial in 1..999999999)
            require(when(type){1->n==36L;2,5,6->n==40L;3->n in 41..16424;4->n in 41..14040;else->false})
            if(type==1)require((52..55).all{bytes[it]==0.toByte()}) // no fixture flags
            Outcome.Success(HelperClientFrame(bytes.copyOf(),serial,type))
        }catch(_:Exception){Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Bounded helper frame refused"))}
    }
}
/** Bound prefix parser; only the actual channel wraps its result in an issuer receipt. */
internal object HelperPrefix {
    fun request(helperNonce:ByteArray,policy:HelperDeploymentFacts)=SftpNamespaceWire.request(helperNonce,policy.policy(),policy.policyGeneration)
    fun wire(request:ByteArray):ByteArray { require(request.size==96);return ByteBuffer.allocate(104).putInt(0x46585732).putInt(96).put(request).array() }
    fun read(input:java.io.InputStream,request:ByteArray):NamespaceObservation {
        fun exact(n:Int):ByteArray {val b=ByteArray(n);var at=0;while(at<n){val count=input.read(b,at,n-at);if(count<=0)throw IOException("Helper prefix lost");at+=count};return b}
        val header=ByteBuffer.wrap(exact(8))
        if(header.int!=0x46585732||header.int!=208)throw IOException("Helper prefix version/length")
        // Variable advertised lengths never enter allocation. Exactly208 after header check.
        return SftpNamespaceWire.decode(byteArrayOf(201.toByte(),0,0,0,1)+exact(208),request)
    }
}

/** PURE UNTRUSTED FACTS. Decoding never creates a HelperIngressReceipt, HelperAdmission,
 * mapped capability, current observation or route membership. Production positive paths
 * still resolve the actual channel's private receipt. Useful for bounded value inspection
 * and explicitly scripted cross-module boundary tests without visibility-based authority. */
object HelperNamespaceFacts {
    fun decode(endpoint:RemoteEndpoint,request96:ByteArray,report208:ByteArray):Outcome<HelperNamespaceObservation> = try {
        require(endpoint.protocol==RemoteProtocol.SFTP&&request96.size==96&&report208.size==208)
        val request=request96.copyOf();val report=report208.copyOf() // own BEFORE parsing
        require(ByteBuffer.wrap(request,0,4).int==1&&ByteBuffer.wrap(request,92,4).int==1&&ByteBuffer.wrap(request,84,8).long>0)
        val value=SftpNamespaceWire.decode(byteArrayOf(201.toByte(),0,0,0,1)+report,request)
        Outcome.Success(HelperNamespaceObservation(endpoint,value,request.copyOfRange(4,36)))
    }catch(_:Exception){Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid bounded helper namespace facts"))}
}
