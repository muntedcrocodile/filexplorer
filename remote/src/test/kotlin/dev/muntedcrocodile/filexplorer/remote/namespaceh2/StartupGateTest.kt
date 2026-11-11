// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote.namespaceh2

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer

class StartupGateTest {
    private val request=Witness.payload(ByteArray(32){1},ByteArray(32){2})
    private fun body(req:ByteArray=request):ByteArray=ByteBuffer.allocate(208).putInt(1).putInt(0).putLong(255).putInt(1).putInt(0).put(req,4,64).put(ByteArray(32){3}).put(req,68,24).put(ByteArray(56){4}).putLong(1).array()
    private fun packet(b:ByteArray)=ByteBuffer.allocate(4+b.size).putInt(b.size).put(b).array()
    private fun version()=packet(byteArrayOf(2,0,0,0,3))
    private fun response(b:ByteArray=body())=packet(byteArrayOf(201.toByte(),0,0,0,1)+b)
    private fun refused(block:()->Unit){try{block();fail("Expected fail-closed refusal")}catch(_:IOException){}catch(_:IllegalArgumentException){}}
    @Test fun capIsBeforeAllocationUnsignedLengthZeroAndStickyFailure(){
        for(n in listOf(0,4097,0x40000000,Int.MAX_VALUE,-1)){
            val raw=object:ByteArrayInputStream(ByteBuffer.allocate(4).putInt(n).array()){
                override fun read(b:ByteArray,o:Int,l:Int):Int{check(pos<4){"No body read permitted"};return super.read(b,o,l)}
            }
            val gate=StartupGate(raw,request);refused{gate.read()};assertEquals(0,gate.maximumAllocated);refused{gate.read()}
        }
    }
    @Test fun versionTypeVersionNestedOverflowOddExtensionAndUnsolicitedDataRefuse(){
        val malformed=listOf(byteArrayOf(101,0,0,0,1),byteArrayOf(2,0,0,0,4),byteArrayOf(2,0,0,0,3,127,-1,-1,-1),byteArrayOf(2,0,0,0,3,0,0,0,0),"banner".toByteArray())
        for(b in malformed)refused{StartupGate(ByteArrayInputStream(packet(b)),request).read()}
    }
    @Test fun witnessTypeIdStatusWithoutReportAndUnsignedBodyOverflowRefuse(){
        val bad=listOf(byteArrayOf(101,0,0,0,1,0,0,0,0),byteArrayOf(201.toByte(),0,0,0,2)+body(),byteArrayOf(201.toByte(),0,0,0,1)+body().copyOf(207))
        for(b in bad){val gate=StartupGate(ByteArrayInputStream(version()+packet(b)),request);DataInputStream(gate).readFully(ByteArray(9));refused{gate.read()}}
        val gate=StartupGate(ByteArrayInputStream(version()+ByteBuffer.allocate(4).putInt(-1).array()),request)
        DataInputStream(gate).readFully(ByteArray(9));refused{gate.read()};assertEquals(5,gate.maximumAllocated)
    }
    @Test fun exactBytesSkipNoMarkAndUncappedLegacyAfterIssuerRelease(){
        val legacy=ByteArray(8192){(it%251).toByte()};val startup=version()+response()
        val gate=StartupGate(ByteArrayInputStream(startup+legacy),request)
        val actual=ByteArray(startup.size);DataInputStream(gate).readFully(actual);assertArrayEquals(startup,actual)
        assertNotNull(gate.facts);assertFalse(gate.markSupported());refused{gate.reset()}
        gate.releaseToLegacy();assertEquals(7,gate.skip(7));assertArrayEquals(legacy.copyOfRange(7,legacy.size),gate.readBytes())
        assertEquals(213,gate.maximumAllocated)
    }
    @Test fun noncesMaskMethodPolicySequenceAndTrailingBytesCannotAuthorize(){
        for(offset in listOf(0,7,8,15,19,23,24,56,120,143,207)){
            val bad=body();bad[offset]=(bad[offset].toInt() xor 1).toByte();refused{Witness.decode(bad,request)}
        }
        refused{Witness.decode(body()+byteArrayOf(0),request)}
    }
    @Test fun actualMembershipForeignIssuerSwappedClientBoundCapAndClosedToken(){
        val issuer=ProofIssuer();val helper=issuer.helper(Any(),request.copyOfRange(4,36),Witness.decode(body(),request))
        val client=issuer.reserve(helper,Any());issuer.bind(client,Any(),Any());val facts=Witness.decode(body(client.request),client.request)
        val report=issuer.admit(client,facts);assertSame(report.facts,issuer.resolve(report,client))
        refused{ProofIssuer().resolve(report,client)}
        val lookalike=ProofIssuer.Helper(issuer,helper.actual,helper.nonce,helper.facts)
        refused{issuer.reserve(lookalike,Any())}
        val other=issuer.reserve(helper,Any());issuer.bind(other,Any(),Any());refused{issuer.resolve(report,other)}
        refused{issuer.admit(other,facts)}
        issuer.invalidate(client);refused{issuer.resolve(report,client)}
        repeat(6){issuer.reserve(helper,Any())};refused{issuer.reserve(helper,Any())}
        issuer.invalidateHelper(helper);refused{issuer.resolve(report,other)}
    }
    @Test fun genuineDifferentNamespaceAndPolicyNeverMatchMissingMasks(){
        val issuer=ProofIssuer();val helper=issuer.helper(Any(),request.copyOfRange(4,36),Witness.decode(body(),request));val client=issuer.reserve(helper,Any());issuer.bind(client,Any(),Any())
        val altered=body(client.request);altered[144]=5
        refused{issuer.admit(client,Witness.decode(altered,client.request))}
        for(mask in listOf(0L,127L,254L,256L)){val bad=body(client.request);ByteBuffer.wrap(bad).putLong(8,mask);refused{Witness.decode(bad,client.request)}}
    }
}
