// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

/** Untrusted value codec tests; no actual SSH/helper/namespace/issuer acceptance proof. */
class HelperNamespaceFactsTest {
    private val endpoint=RemoteEndpoint(EndpointId("facts-only"),RemoteProtocol.SFTP,"example.invalid",22)
    private fun request()=ByteBuffer.allocate(96).putInt(1).put(ByteArray(64){1}).put(ByteArray(16){2}).putLong(3).putInt(1).array()
    private fun report(req:ByteArray)=ByteBuffer.allocate(208).putInt(1).putInt(0).putLong(255).putInt(1).putInt(0)
        .put(req,4,64).put(ByteArray(32){3}).put(req,68,24).put(ByteArray(56){4}).putLong(1).array()
    @Test fun ownedFactsStayStableAndNeverSupplyAReceipt(){
        val request=request();val report=report(request)
        val result=HelperNamespaceFacts.decode(endpoint,request,report) as Outcome.Success
        assertEquals(3L,result.value.namespace.policyGeneration)
        request.fill(0);report.fill(0)
        assertEquals(3L,result.value.namespace.policyGeneration)
        assertFalse((result.value as Any) is HelperIngressReceipt)
        assertEquals("PINNED_EXEC_FORK_INHERITANCE",result.value.namespace.method)
    }
    @Test fun exactBoundsContextRequestVersionMethodAndGenerationRefuse(){
        val r=request();val p=report(r)
        for(n in listOf(0,95,97,10000))assertTrue(HelperNamespaceFacts.decode(endpoint,ByteArray(n),p) is Outcome.Failed)
        for(n in listOf(0,207,209,10000))assertTrue(HelperNamespaceFacts.decode(endpoint,r,ByteArray(n)) is Outcome.Failed)
        assertTrue(HelperNamespaceFacts.decode(endpoint.copy(protocol=RemoteProtocol.SMB3,share="fixture"),r,p) is Outcome.Failed)
        for((at,value) in listOf(0 to 2,92 to 2)){
            val bad=r.copyOf();ByteBuffer.wrap(bad).putInt(at,value)
            assertTrue(HelperNamespaceFacts.decode(endpoint,bad,p) is Outcome.Failed)
        }
        for(generation in listOf(0L,-1L)){
            val bad=r.copyOf();ByteBuffer.wrap(bad).putLong(84,generation)
            assertTrue(HelperNamespaceFacts.decode(endpoint,bad,report(bad)) is Outcome.Failed)
        }
    }
    @Test fun existingFullReportCorrelationMaskAndMethodRemainRequired(){
        val r=request();val p=report(r)
        for(at in listOf(0,4,15,19,24,120,136,207)){
            val bad=p.copyOf();bad[at]=(bad[at].toInt() xor 1).toByte()
            assertTrue("field $at",HelperNamespaceFacts.decode(endpoint,r,bad) is Outcome.Failed)
        }
    }
}
