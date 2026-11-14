// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.InputOrigin
import java.nio.ByteBuffer

/** Exact owned wire VALUES ONLY. These are not controller/source membership,
 * actual ingress receipts, input completion, Native SAFE or namespace authority. */
internal class CustodianEnvelopeFacts private constructor(private val bytes:ByteArray) {
    val generation:Long=ByteBuffer.wrap(bytes,96,8).long
    val correlation:Long=ByteBuffer.wrap(bytes,104,8).long
    val cursor:Long=ByteBuffer.wrap(bytes,112,8).long
    fun serviceCopy()=bytes.copyOfRange(0,32)
    fun sourceCopy()=bytes.copyOfRange(32,64)
    fun attachmentCopy()=bytes.copyOfRange(64,96)
    fun encodedCopy()=bytes.copyOf()
    companion object {
        fun decode(bytes:ByteArray):CustodianEnvelopeFacts {
            require(bytes.size==120)
            val actual=CustodianEnvelopeFacts(bytes.copyOf()) // own BEFORE parsing
            require(actual.generation in 0..CustodianS8Wire.LIMIT&&actual.correlation in 0..CustodianS8Wire.LIMIT&&actual.cursor in 0..CustodianS8Wire.LIMIT)
            return actual
        }
        fun encode(service:ByteArray,source:ByteArray,attachment:ByteArray,generation:Long,correlation:Long,cursor:Long):CustodianEnvelopeFacts {
            require(service.size==32&&source.size==32&&attachment.size==32)
            return decode(ByteBuffer.allocate(120).put(service.copyOf()).put(source.copyOf()).put(attachment.copyOf()).putLong(generation).putLong(correlation).putLong(cursor).array())
        }
    }
}
internal enum class CustodianInputReportKind { FULL, UNKNOWN }
/** requestedBytes is the original request count even for UNKNOWN. It is NEVER
 * an actual short-write count; UNKNOWN does not establish zero or full delivery. */
internal data class CustodianInputReportFacts(val kind:CustodianInputReportKind,val requestedBytes:Int,val sourceGeneration:Long)
internal class CustodianOpenReportFacts(val envelope:CustodianEnvelopeFacts,val nativeSession:String)
internal data class CustodianControlSubmittedFacts(val nativeId:Long,val inputBarrier:Long)

/** PURE S8 body codecs. A real protocol owner must first resolve its SAME private
 * source/controller/request/ingress member and original bytes. These parsers and
 * encoders intentionally provide no path to InputWriteOutcome.Written or a token. */
internal object CustodianS8Messages {
    const val OPEN_NEW=2
    const val INPUT=3
    const val INPUT_ACK=4
    const val OPEN_RESULT=102
    const val INPUT_RESULT=103
    const val CONTROL_ID=106
    const val CONTROL_SUBMITTED=118
    const val OLD_INPUT=125
    private fun nonzero(bytes:ByteArray)=bytes.any{it!=0.toByte()}
    private fun assigned(value:CustodianEnvelopeFacts){
        require(nonzero(value.serviceCopy())&&nonzero(value.sourceCopy())&&nonzero(value.attachmentCopy()))
        require(value.generation in 1..CustodianS8Wire.LIMIT&&value.correlation in 1..CustodianS8Wire.LIMIT)
    }
    private fun report(frame:CustodianWireFrame,type:Int):ByteArray {
        require(frame.type==type)
        // The actual wire reader already checked this type's exact body size
        // before allocation; this owns that bounded value once, not twice.
        val body=frame.bodyCopy()
        require(CustodianS8Wire.validLength(type,(body.size+120).toLong(),false))
        val envelope=CustodianEnvelopeFacts.decode(frame.envelopeCopy());assigned(envelope)
        require(envelope.cursor in 1..CustodianS8Wire.LIMIT)
        return body
    }
    fun open(envelope:CustodianEnvelopeFacts,rows:Int,columns:Int,pixelWidth:Int,pixelHeight:Int,openNonce:ByteArray):ByteArray {
        require(nonzero(envelope.serviceCopy())&&!nonzero(envelope.sourceCopy())&&!nonzero(envelope.attachmentCopy()))
        require(envelope.generation==0L&&envelope.correlation in 1..CustodianS8Wire.LIMIT&&envelope.cursor==0L)
        require(rows in 1..65535&&columns in 1..65535&&pixelWidth in 0..65535&&pixelHeight in 0..65535)
        require(openNonce.size==16);val nonce=openNonce.copyOf();require(nonzero(nonce))
        return ByteBuffer.allocate(144).put(envelope.encodedCopy()).putShort(rows.toShort()).putShort(columns.toShort())
            .putShort(pixelWidth.toShort()).putShort(pixelHeight.toShort()).put(nonce).array()
    }
    fun openResult(frame:CustodianWireFrame):CustodianOpenReportFacts {
        val body=report(frame,OPEN_RESULT)
        require(body.size==17&&body[0]==1.toByte()&&(1..16).all{body[it].toInt().toChar() in "0123456789abcdef"})
        return CustodianOpenReportFacts(CustodianEnvelopeFacts.decode(frame.envelopeCopy()),String(body,1,16,Charsets.US_ASCII))
    }
    /** Explicit names, never InputOrigin.ordinal as an implicit protocol ABI. */
    fun originCode(origin:InputOrigin):Int=when(origin){
        InputOrigin.KEY->0;InputOrigin.HARDWARE_KEY->1;InputOrigin.IME->2
        InputOrigin.PASTE->3;InputOrigin.EXTRA_KEY->4;InputOrigin.TERMINAL_RESPONSE->5
    }
    fun input(envelope:CustodianEnvelopeFacts,origin:InputOrigin,intent:Long,bytes:ByteArray):ByteArray {
        assigned(envelope);require(intent in 1..CustodianS8Wire.LIMIT&&bytes.size in 1..16384)
        val owned=bytes.copyOf()
        return ByteBuffer.allocate(129+owned.size).put(envelope.encodedCopy()).put(originCode(origin).toByte()).putLong(intent).put(owned).array()
    }
    fun inputResult(frame:CustodianWireFrame):CustodianInputReportFacts {
        val body=report(frame,INPUT_RESULT)
        require(body.size==13)
        val kind=when(body[0].toInt()){1->CustodianInputReportKind.FULL;2->CustodianInputReportKind.UNKNOWN;else->throw IllegalArgumentException("Invalid input report")}
        val n=ByteBuffer.wrap(body,1,4).int.toLong() and 0xffffffffL
        val generation=ByteBuffer.wrap(body,5,8).long
        require(n in 1..16384&&generation in 1..CustodianS8Wire.LIMIT)
        return CustodianInputReportFacts(kind,n.toInt(),generation)
    }
    fun inputAcknowledgementBody(report:CustodianInputReportFacts):ByteArray {
        require(report.kind==CustodianInputReportKind.FULL&&report.requestedBytes in 1..16384&&report.sourceGeneration in 1..CustodianS8Wire.LIMIT)
        return ByteBuffer.allocate(13).put(1).putInt(report.requestedBytes).putLong(report.sourceGeneration).array()
    }
    fun controlId(frame:CustodianWireFrame):Long {
        val body=report(frame,CONTROL_ID);require(body.size==8)
        return ByteBuffer.wrap(body).long.also{require(it in 1..CustodianS8Wire.LIMIT)}
    }
    fun controlSubmitted(frame:CustodianWireFrame):CustodianControlSubmittedFacts {
        val body=report(frame,CONTROL_SUBMITTED);require(body.size==16)
        val b=ByteBuffer.wrap(body);val native=b.long;val barrier=b.long
        require(native in 1..CustodianS8Wire.LIMIT&&barrier in 0..CustodianS8Wire.LIMIT)
        return CustodianControlSubmittedFacts(native,barrier)
    }
}
