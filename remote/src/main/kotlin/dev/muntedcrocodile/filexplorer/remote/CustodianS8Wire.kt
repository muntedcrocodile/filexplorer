// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/** Exact NEW wire namespace, unrelated to historical FXC2 feature allocations.
 * These constants and decoded values grant NO authenticated receipt, source/route
 * membership, namespace witness, mapped lease, reference release or App authority. */
internal object CustodianS8Wire {
    const val MAGIC=0x46584333
    const val VERSION=3
    const val POLICY_GENERATION=1L
    const val HEADER_BYTES=20
    const val ENVELOPE_BYTES=120
    const val MAX_BODY_BYTES=32768
    const val LIMIT=999999999L
    const val NEW_SOURCE=1L shl 0
    const val INPUT_RESULT=1L shl 1
    const val NATIVE_CD=1L shl 2
    const val CONTROLLER_TRANSFER=1L shl 3
    const val SOURCE_QUERY=1L shl 4
    const val BOUNDED_OUTPUT=1L shl 5
    const val METADATA_RETIREMENT=1L shl 6
    const val NATIVE_QUERY=1L shl 7
    const val RESERVED_ROOT_WITNESS=1L shl 8
    const val RESERVED_SOURCE_REFERENCE_RELEASE=1L shl 9
    const val CAPABILITIES=NEW_SOURCE or INPUT_RESULT or NATIVE_CD or CONTROLLER_TRANSFER or SOURCE_QUERY or BOUNDED_OUTPUT or METADATA_RETIREMENT or NATIVE_QUERY
    private val selection="FXC3-S8-20261114".toByteArray(StandardCharsets.US_ASCII)

    fun hello(challenge:ByteArray):ByteArray {
        require(challenge.size==32)
        return ByteBuffer.allocate(56).put(challenge.copyOf()).put(selection).putLong(CAPABILITIES).array()
    }
    private fun validHelloRequest(body:ByteArray):Boolean=body.size==56&&
        body.copyOfRange(32,48).contentEquals(selection)&&ByteBuffer.wrap(body,48,8).long==CAPABILITIES

    /** All server lengths include the envelope, except the client HELLO. The S8
     * allocation explicitly uses9 QUERY,10 ATTACH,11 CONSUME,12 ATTACH_QUERY.
     * Reserved110/114/115/117 and unknown types refuse before body allocation. */
    fun validLength(type:Int,n:Long,fromClient:Boolean):Boolean {
        if(n !in 0..MAX_BODY_BYTES.toLong())return false
        if(fromClient)return when(type){
            1->n==56L
            2->n==144L
            3->n in 130L..16513L
            4->n==133L
            5->n==128L
            6->n==121L
            7->n in 129L..14128L
            8->n in 121L..14120L
            9->n==128L
            10->n==152L
            11->n==376L
            12->n==128L
            13->n==132L
            14->n==160L
            15->n==184L
            16->n==128L
            17->n in 129L..14128L
            18->n==376L
            19->n==129L
            20->n==120L
            21->n==160L
            22->n==128L
            else->false
        }
        return when(type){
            101->n==200L
            102->n==137L
            103->n==133L
            104->n==132L
            105->n==121L
            106->n==128L
            107,135->n in 121L..20120L
            108->n in 129L..14128L
            109->n in 129L..16512L
            111->n==125L
            112,113->n==124L
            116->n in 171L..14170L
            118->n==136L
            119->n in 220L..668L
            120->n in 184L..14184L
            121,122,123->n==377L
            124->n in 169L..20168L
            125->n==181L
            126->n in 212L..16596L
            127->n==184L
            128->n==128L
            129->n==212L
            130,131->n==156L
            133,134->n in 216L..20216L
            136->n==144L
            else->false
        }
    }
    fun encodeClient(type:Int,serial:Long,payload:ByteArray):ByteArray {
        require(serial in 1..LIMIT&&validLength(type,payload.size.toLong(),true))
        // Own before parsing: caller mutation after return cannot alter queued bytes.
        val owned=payload.copyOf()
        require(type!=1||validHelloRequest(owned))
        return ByteBuffer.allocate(HEADER_BYTES+owned.size).putInt(MAGIC).putShort(VERSION.toShort())
            .putShort(type.toShort()).putInt(owned.size).putLong(serial).put(owned).array()
    }
    /** Pure challenge/policy/profile matching only. A real channel must independently
     * bind the actual returned frame to its original authenticated ingress/owner. */
    fun verifyHello(frame:CustodianWireFrame,challenge:ByteArray,policy:ByteArray,generation:Long):CustodianHelloFacts {
        require(frame.type==101&&challenge.size==32&&policy.size==16&&generation==POLICY_GENERATION)
        val expectedChallenge=challenge.copyOf();val expectedPolicy=policy.copyOf()
        val envelope=frame.envelopeCopy();val body=frame.bodyCopy()
        require(envelope.take(32).any{it!=0.toByte()}&&(32 until ENVELOPE_BYTES).all{envelope[it]==0.toByte()})
        require(body.size==80&&body.copyOfRange(0,32).contentEquals(expectedChallenge)&&body.copyOfRange(32,48).contentEquals(expectedPolicy))
        require(body.copyOfRange(48,64).contentEquals(selection)&&ByteBuffer.wrap(body,64,8).long==generation&&ByteBuffer.wrap(body,72,8).long==CAPABILITIES)
        return CustodianHelloFacts(envelope.copyOfRange(0,32),generation,CAPABILITIES)
    }
}

/** Powerless owned wire values. No public facts-to-receipt/admission conversion. */
internal class CustodianWireFrame internal constructor(val type:Int,val serial:Long,payload:ByteArray) {
    private val owned=payload.copyOf()
    fun envelopeCopy():ByteArray=owned.copyOfRange(0,CustodianS8Wire.ENVELOPE_BYTES)
    fun bodyCopy():ByteArray=owned.copyOfRange(CustodianS8Wire.ENVELOPE_BYTES,owned.size)
}
internal class CustodianHelloFacts internal constructor(service:ByteArray,val policyGeneration:Long,val capabilities:Long) {
    private val actualValues=service.copyOf()
    fun serviceCopy():ByteArray=actualValues.copyOf()
}

/** Stream framing only. Caller retains its actual stream/channel opening BEFORE
 * calling. Never closes shared streams. EOF is pipe knowledge, NOT source/SSH close
 * or Native retirement. Invalid reads/header/body permanently latch this decoder;
 * no resynchronization or allocation using an unchecked advertised length. */
internal class CustodianWireReader(private val input:InputStream) {
    private var serial=0L
    @Volatile private var lost=false
    private val reading=AtomicBoolean()
    fun read():CustodianWireFrame? {
        if(!reading.compareAndSet(false,true))throw IOException("Custodian reader already active")
        try {
            if(lost)throw IOException("Custodian framing lost")
            val header=ByteArray(CustodianS8Wire.HEADER_BYTES)
            if(!exact(header,true)){lost=true;return null}
            val h=ByteBuffer.wrap(header)
            if(h.int!=CustodianS8Wire.MAGIC||h.short.toInt()!=CustodianS8Wire.VERSION)throw IOException("Custodian selection/version refused")
            val type=h.short.toInt() and 65535;val n=h.int.toLong() and 0xffffffffL;val next=h.long
            if(serial>=CustodianS8Wire.LIMIT||next!=serial+1||!CustodianS8Wire.validLength(type,n,false))throw IOException("Custodian header refused")
            val body=ByteArray(n.toInt()) // ONLY after exact type/direction/serial/length cap.
            exact(body,false);serial=next
            return CustodianWireFrame(type,next,body)
        }catch(failure:Throwable){lost=true;throw failure}
        finally{reading.set(false)}
    }
    private fun exact(bytes:ByteArray,allowEmptyEof:Boolean):Boolean {
        var at=0
        while(at<bytes.size){
            val wanted=bytes.size-at;val n=input.read(bytes,at,wanted)
            if(n==-1&&at==0&&allowEmptyEof)return false
            if(n !in 1..wanted)throw IOException("Custodian stream count/EOF refused")
            at+=n
        }
        return true
    }
}
