// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException

/** PURE stream/value tests. The vector is actual authored C codec output; no
 * SSH/auth/controller membership/namespace/deployment/application authority. */
class CustodianS8WireTest {
    private fun vector():ByteArray {
        val hex=javaClass.getResourceAsStream("/custodian-s8-hello.hex")!!.bufferedReader().use{it.readLines().single{line->!line.startsWith('#')&&line.isNotEmpty()}}
        return ByteArray(hex.length/2){hex.substring(it*2,it*2+2).toInt(16).toByte()}
    }
    private val challenge get()=ByteArray(32).also{it[0]=1}
    private val policy get()=ByteArray(16).also{it[0]=2}
    private fun frame(bytes:ByteArray=vector())=CustodianWireReader(ByteArrayInputStream(bytes)).read()!!
    private fun bad(action:()->Unit){try{action();fail("Invalid exact selection accepted")}catch(_:IllegalArgumentException){}}
    private class HeaderOnly(private val header:ByteArray):InputStream(){var reads=0;var at=0
        override fun read():Int=error("No single-byte read")
        override fun read(b:ByteArray,o:Int,n:Int):Int{reads++;if(at==header.size)throw AssertionError("Body attempted before valid header");val count=minOf(n,header.size-at);header.copyInto(b,o,at,at+count);at+=count;return count}
    }
    @Test fun actualCVectorMatchesOnlyExactProfileAndCopiesValues(){
        val original=vector();val input=ByteArrayInputStream(original);val decoded=CustodianWireReader(input).read()!!
        val facts=CustodianS8Wire.verifyHello(decoded,challenge,policy,1)
        assertEquals(101,decoded.type);assertEquals(1,decoded.serial);assertEquals(255,facts.capabilities)
        assertEquals(0,facts.capabilities and (CustodianS8Wire.RESERVED_ROOT_WITNESS or CustodianS8Wire.RESERVED_SOURCE_REFERENCE_RELEASE))
        original.fill(0);val service=facts.serviceCopy();service.fill(0);assertEquals(3,facts.serviceCopy()[0].toInt())
        decoded.bodyCopy().fill(0);CustodianS8Wire.verifyHello(decoded,challenge,policy,1)
    }
    @Test fun everyHelloValueByteForeignPolicyVersionNamespaceAndCapabilitiesRefuse(){
        val source=vector()
        for(at in 140 until source.size){val altered=source.copyOf();altered[at]=(altered[at].toInt() xor 1).toByte();bad{CustodianS8Wire.verifyHello(frame(altered),challenge,policy,1)}}
        for(cap in listOf(19L,51L,55L,119L,247L,503L,1015L,255L or CustodianS8Wire.RESERVED_ROOT_WITNESS,255L or CustodianS8Wire.RESERVED_SOURCE_REFERENCE_RELEASE,Long.MIN_VALUE)){
            val altered=source.copyOf();ByteBuffer.wrap(altered,altered.size-8,8).putLong(cap);bad{CustodianS8Wire.verifyHello(frame(altered),challenge,policy,1)}
        }
        val envelope=source.copyOf();envelope[20+32]=1;bad{CustodianS8Wire.verifyHello(frame(envelope),challenge,policy,1)}
        bad{CustodianS8Wire.verifyHello(frame(),challenge,policy,0)};bad{CustodianS8Wire.verifyHello(frame(),challenge,policy,2)}
        val foreignGeneration=source.copyOf();ByteBuffer.wrap(foreignGeneration,140+64,8).putLong(2)
        // Both sides agreeing on an unsupported generation cannot extend this fixed profile.
        bad{CustodianS8Wire.verifyHello(frame(foreignGeneration),challenge,policy,2)}
    }
    @Test fun oldOrOversizedWrongDirectionReservedAndSerialHeadersRefuseBeforeBody(){
        val h=vector().copyOfRange(0,20)
        val invalid=mutableListOf<ByteArray>()
        invalid+=h.copyOf().also{it[3]='2'.code.toByte()};invalid+=h.copyOf().also{ByteBuffer.wrap(it,4,2).putShort(2)}
        for(type in listOf(1,9,10,11,12,110,114,115,117,132,137))invalid+=h.copyOf().also{ByteBuffer.wrap(it,6,2).putShort(type.toShort())}
        for(n in listOf(0,184,199,201,32769,Int.MAX_VALUE,-1))invalid+=h.copyOf().also{ByteBuffer.wrap(it,8,4).putInt(n)}
        for(serial in listOf(0L,2L,-1L,Long.MAX_VALUE))invalid+=h.copyOf().also{ByteBuffer.wrap(it,12,8).putLong(serial)}
        for(header in invalid){val input=HeaderOnly(header);val reader=CustodianWireReader(input);try{reader.read();fail("Invalid header accepted")}catch(_:IOException){}
            assertEquals(1,input.reads);try{reader.read();fail("Lost reader reset")}catch(_:IOException){};assertEquals(1,input.reads)}
    }
    @Test fun fragmentedReadsTruncationCountsAndCancellationAreBoundedSticky(){
        val bytes=vector();val one=object:ByteArrayInputStream(bytes){override fun read(b:ByteArray,o:Int,n:Int)=super.read(b,o,minOf(1,n))}
        CustodianS8Wire.verifyHello(CustodianWireReader(one).read()!!,challenge,policy,1)
        for(body in listOf(false,true))for(count in listOf(0,-2,Int.MAX_VALUE)){
            var calls=0;val input=object:InputStream(){override fun read()=error("No single read");override fun read(b:ByteArray,o:Int,n:Int):Int{calls++;if(body&&calls==1){bytes.copyInto(b,o,0,20);return 20};return count}}
            val reader=CustodianWireReader(input);try{reader.read();fail("Invalid InputStream count accepted")}catch(_:IOException){}
            assertEquals(if(body)2 else 1,calls);try{reader.read();fail("Invalid count retried")}catch(_:IOException){};assertEquals(if(body)2 else 1,calls)
        }
        for(size in listOf(1,19,20,21,bytes.size-1)){try{CustodianWireReader(ByteArrayInputStream(bytes.copyOf(size))).read();fail("Truncated frame accepted")}catch(_:IOException){}}
        assertNull(CustodianWireReader(ByteArrayInputStream(byteArrayOf())).read()) // Only pipe EOF, no source/owner closure.
        val original=CancellationException("test-private-primary");val input=object:InputStream(){override fun read()=error("No single read");override fun read(b:ByteArray,o:Int,n:Int):Int=throw original}
        val reader=CustodianWireReader(input);try{reader.read();fail("Expected original cancellation")}catch(actual:CancellationException){assertSame(original,actual)}
        try{reader.read();fail("Cancelled decoder reset")}catch(_:IOException){}
    }
    @Test fun exactClientHelloEncodingOwnsValuesAndCannotAdvertiseLegacyOrReservedCaps(){
        val body=CustodianS8Wire.hello(challenge);val encoded=CustodianS8Wire.encodeClient(1,1,body);body.fill(0)
        val h=ByteBuffer.wrap(encoded);assertEquals(0x46584333,h.int);assertEquals(3,h.short.toInt());assertEquals(1,h.short.toInt());assertEquals(56,h.int);assertEquals(1,h.long)
        assertArrayEquals(challenge,encoded.copyOfRange(20,52));assertEquals("FXC3-S8-20261114",String(encoded.copyOfRange(52,68),Charsets.US_ASCII))
        for(cap in listOf(1015L,255L or CustodianS8Wire.RESERVED_ROOT_WITNESS,255L or CustodianS8Wire.RESERVED_SOURCE_REFERENCE_RELEASE)){
            val wrong=CustodianS8Wire.hello(challenge);ByteBuffer.wrap(wrong,48,8).putLong(cap);bad{CustodianS8Wire.encodeClient(1,1,wrong)}
        }
        bad{CustodianS8Wire.encodeClient(1,1,ByteArray(32))};bad{CustodianS8Wire.encodeClient(1,0,CustodianS8Wire.hello(challenge))}
    }
    @Test fun exactReservedTypeAndFrameBoundsRemainDistinctFromOriginalProposedTable(){
        for(type in listOf(110,114,115,117,132))for(size in listOf(120L,152L,224L))assertFalse(CustodianS8Wire.validLength(type,size,false))
        assertTrue(CustodianS8Wire.validLength(9,128,true));assertFalse(CustodianS8Wire.validLength(9,152,true))
        assertTrue(CustodianS8Wire.validLength(10,152,true));assertFalse(CustodianS8Wire.validLength(10,128,true))
        assertTrue(CustodianS8Wire.validLength(11,376,true));assertFalse(CustodianS8Wire.validLength(11,152,true))
        assertTrue(CustodianS8Wire.validLength(12,128,true));assertFalse(CustodianS8Wire.validLength(12,152,true))
        assertTrue(CustodianS8Wire.validLength(133,20216,false));assertFalse(CustodianS8Wire.validLength(133,20217,false))
        assertFalse(CustodianS8Wire.validLength(133,20216,true))
    }
}
