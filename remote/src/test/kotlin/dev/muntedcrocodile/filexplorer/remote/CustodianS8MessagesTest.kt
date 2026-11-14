// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.InputOrigin
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

/** PURE scripted wire/value tests, not actual SSH/PTY INPUT_RESULT, current
 * source/controller/Native barrier, namespace or Application authority. */
class CustodianS8MessagesTest {
    private fun denied(action:()->Unit){try{action();fail("Invalid value accepted") }catch(_:IllegalArgumentException){}}
    private fun assigned()=CustodianEnvelopeFacts.encode(ByteArray(32){1},ByteArray(32){2},ByteArray(32){3},1,4,5)
    private fun unassigned()=CustodianEnvelopeFacts.encode(ByteArray(32){1},ByteArray(32),ByteArray(32),0,4,0)
    private fun frame(type:Int,body:ByteArray,envelope:CustodianEnvelopeFacts=assigned()):CustodianWireFrame {
        val bytes=ByteBuffer.allocate(140+body.size).putInt(CustodianS8Wire.MAGIC).putShort(3).putShort(type.toShort())
            .putInt(120+body.size).putLong(1).put(envelope.encodedCopy()).put(body).array()
        return checkNotNull(CustodianWireReader(ByteArrayInputStream(bytes)).read())
    }
    private fun inputReport(status:Int,n:Int,generation:Long)=ByteBuffer.allocate(13).put(status.toByte()).putInt(n).putLong(generation).array()
    @Test fun exactEnvelopeOwnsCopiesAndRejectsUnsignedOverflowWithoutAuthority(){
        val service=ByteArray(32){1};val source=ByteArray(32){2};val attachment=ByteArray(32){3}
        val actual=CustodianEnvelopeFacts.encode(service,source,attachment,CustodianS8Wire.LIMIT,1,CustodianS8Wire.LIMIT)
        service.fill(0);source.fill(0);attachment.fill(0)
        assertEquals(1,actual.serviceCopy()[0].toInt());assertEquals(2,actual.sourceCopy()[0].toInt());assertEquals(3,actual.attachmentCopy()[0].toInt())
        actual.encodedCopy().fill(0);assertEquals(CustodianS8Wire.LIMIT,actual.generation)
        assertEquals(CustodianS8Wire.LIMIT,actual.cursor)
        for(offset in listOf(96,104,112))for(n in listOf(-1L,CustodianS8Wire.LIMIT+1,Long.MAX_VALUE)){
            val bad=actual.encodedCopy();ByteBuffer.wrap(bad,offset,8).putLong(n);denied{CustodianEnvelopeFacts.decode(bad)}
        }
        for(n in listOf(0,119,121))denied{CustodianEnvelopeFacts.decode(ByteArray(n))}
    }
    @Test fun sixOriginsUseExplicitCodesAndOriginalUtf8ByteCountNotCharacters(){
        val expected=listOf(InputOrigin.KEY to 0,InputOrigin.HARDWARE_KEY to 1,InputOrigin.IME to 2,
            InputOrigin.PASTE to 3,InputOrigin.EXTRA_KEY to 4,InputOrigin.TERMINAL_RESPONSE to 5)
        assertEquals(InputOrigin.entries.toSet(),expected.map{it.first}.toSet())
        for((origin,code)in expected){
            val bytes="界\r".toByteArray(Charsets.UTF_8);assertEquals(4,bytes.size)
            val body=CustodianS8Messages.input(assigned(),origin,CustodianS8Wire.LIMIT,bytes)
            assertEquals(133,body.size);assertEquals(code,body[120].toInt());assertEquals(CustodianS8Wire.LIMIT,ByteBuffer.wrap(body,121,8).long)
            bytes.fill(0);assertArrayEquals("界\r".toByteArray(Charsets.UTF_8),body.copyOfRange(129,body.size))
        }
        for(n in listOf(0,16385))denied{CustodianS8Messages.input(assigned(),InputOrigin.KEY,1,ByteArray(n))}
        for(intent in listOf(0L,CustodianS8Wire.LIMIT+1))denied{CustodianS8Messages.input(assigned(),InputOrigin.KEY,intent,byteArrayOf(1))}
        denied{CustodianS8Messages.input(unassigned(),InputOrigin.KEY,1,byteArrayOf(1))}
    }
    @Test fun fullAndUnknownReportsRemainValuesAndUnknownRequestedCountCannotBeAckedAsWritten(){
        val full=CustodianS8Messages.inputResult(frame(103,inputReport(1,4,17)))
        assertEquals(CustodianInputReportKind.FULL,full.kind);assertEquals(4,full.requestedBytes);assertEquals(17,full.sourceGeneration)
        assertArrayEquals(inputReport(1,4,17),CustodianS8Messages.inputAcknowledgementBody(full))
        val unknown=CustodianS8Messages.inputResult(frame(103,inputReport(2,4,18)))
        assertEquals(CustodianInputReportKind.UNKNOWN,unknown.kind);assertEquals(4,unknown.requestedBytes)
        denied{CustodianS8Messages.inputAcknowledgementBody(unknown)}
        for(state in listOf(0,3,255))denied{CustodianS8Messages.inputResult(frame(103,inputReport(state,4,1)))}
        for(n in listOf(0,16385,Int.MAX_VALUE,-1))denied{CustodianS8Messages.inputResult(frame(103,inputReport(1,n,1)))}
        for(g in listOf(0L,-1L,CustodianS8Wire.LIMIT+1))denied{CustodianS8Messages.inputResult(frame(103,inputReport(1,4,g)))}
        // OLD_INPUT carries another original controller's result. Its current
        // envelope cannot turn it into this controller's positive input barrier.
        denied{CustodianS8Messages.inputResult(frame(125,ByteArray(61)))}
    }
    @Test fun openRequestNonceAndReportedNativeSessionAreDistinctOwnedValues(){
        val nonce=ByteArray(16){7};val body=CustodianS8Messages.open(unassigned(),24,80,0,0,nonce)
        nonce.fill(0);assertEquals(144,body.size);assertEquals(24,ByteBuffer.wrap(body,120,2).short.toInt())
        assertEquals(80,ByteBuffer.wrap(body,122,2).short.toInt());assertEquals(7,body[128].toInt())
        val reply=byteArrayOf(1)+"0123456789abcdef".toByteArray(Charsets.US_ASCII)
        assertEquals("0123456789abcdef",CustodianS8Messages.openResult(frame(102,reply)).nativeSession)
        denied{CustodianS8Messages.openResult(frame(102,reply.copyOf().also{it[0]=0}))}
        denied{CustodianS8Messages.openResult(frame(102,reply.copyOf().also{it[16]='G'.code.toByte()}))}
        denied{CustodianS8Messages.open(assigned(),24,80,0,0,ByteArray(16){1})}
        denied{CustodianS8Messages.open(unassigned(),0,80,0,0,ByteArray(16){1})}
        denied{CustodianS8Messages.open(unassigned(),24,80,0,0,ByteArray(16))}
    }
    @Test fun controlReservationAndSubmittedBarrierDoNotImplySafeOrFinalOutcome(){
        assertEquals(17,CustodianS8Messages.controlId(frame(106,ByteBuffer.allocate(8).putLong(17).array())))
        val submitted=CustodianS8Messages.controlSubmitted(frame(118,ByteBuffer.allocate(16).putLong(17).putLong(0).array()))
        assertEquals(17,submitted.nativeId);assertEquals(0,submitted.inputBarrier)
        for(id in listOf(0L,CustodianS8Wire.LIMIT+1))denied{CustodianS8Messages.controlId(frame(106,ByteBuffer.allocate(8).putLong(id).array()))}
        denied{CustodianS8Messages.controlSubmitted(frame(118,ByteBuffer.allocate(16).putLong(17).putLong(-1).array()))}
        denied{CustodianS8Messages.controlId(frame(103,inputReport(1,1,1)))}
    }
}
