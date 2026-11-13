package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketAddress
import java.util.concurrent.atomic.AtomicInteger

/** Actual unconnected native sockets/client constructors/tasks; no SMB auth/protocol proof. */
class SmbClientOpeningTest {
    private val profile=SmbProfile(RemoteEndpoint(EndpointId("canonical-smb-constructor"),RemoteProtocol.SMB3,"example.invalid",445,"share"),SmbCredentials{error("No credentials")})
    private class Probe(private val fault:Int=0):OwnedSmbSocket("example.invalid",445,1000){
        val closes=AtomicInteger()
        override fun connect(address:SocketAddress,timeout:Int){error("Network forbidden")}
        override fun connect(address:SocketAddress)=connect(address,0)
        override fun closeNativeSocket(){closes.incrementAndGet();if(fault==1)throw IOException("Before native close");super.closeNativeSocket();if(fault==2)throw IOException("After native close")}
        fun teardown()=super.closeNativeSocket()
    }
    @Test fun capturesSameClientBeforeGettersAndRetiresOnlyActualOwnedGraph()=runBlocking {
        val raw=Probe();val held=SmbOwnedCustody(1){raw};val opening=SmbClientOpening();var captured:SmbConnection?=null
        try {
            val actual=SmbConnection.owned(profile,{},held,opening){c->assertSame(c,held.connections().single());captured=c}
            assertSame(actual,captured);assertEquals(0,raw.closes.get())
            withTimeout(3000){opening.retire()};assertEquals(1,raw.closes.get());assertTrue(held.connections().isEmpty())
            opening.retire();assertEquals(1,raw.closes.get())
        }finally{raw.teardown()}
    }
    @Test fun beforeAndAfterNativeCloseFailuresRetainSameClientAndDoNotRetry()=runBlocking {
        for(fault in 1..2){val raw=Probe(fault);val held=SmbOwnedCustody(1){raw};val opening=SmbClientOpening()
            val actual=SmbConnection.owned(profile,{},held,opening){}
            try{repeat(2){try{withTimeout(3000){opening.retire()};fail("Unknown cannot retire")}catch(_:IOException){}}
                assertSame(actual,held.connections().single());assertEquals(1,raw.closes.get())
            }finally{raw.teardown()}
        }
    }
    @Test fun typedCapacityRefusalAllocatesNothingAndUntouchedOpeningCanSettle()=runBlocking {
        val allocations=AtomicInteger();val raw=Probe();val held=SmbOwnedCustody(1){allocations.incrementAndGet();raw}
        val first=SmbClientOpening();SmbConnection.owned(profile,{},held,first){}
        val rejected=SmbClientOpening()
        try {
            try{SmbConnection.owned(profile,{},held,rejected){fail("No constructor")};fail("Capacity") }catch(_:IOException){}
            rejected.retire();assertEquals(1,allocations.get());assertEquals(0,raw.closes.get())
            first.retire();assertEquals(1,raw.closes.get())
        }finally{raw.teardown()}
    }
    @Test fun callbackFailureKeepsActualPartialClientAndOriginalFailure()=runBlocking {
        val raw=Probe();val held=SmbOwnedCustody(1){raw};val opening=SmbClientOpening();val original=IOException("Trusted capture failure")
        var captured:SmbConnection?=null
        try {
            try{SmbConnection.owned(profile,{},held,opening){captured=it;throw original};fail("Primary") }catch(e:IOException){assertSame(original,e)}
            assertSame(captured,held.connections().single())
            repeat(2){try{withTimeout(3000){opening.retire()};fail("Partial client held")}catch(_:IOException){}}
            assertSame(captured,held.connections().single());assertEquals(1,raw.closes.get())
        }finally{raw.teardown()}
    }
    @Test fun stoppedActualOpeningCannotAllocateSocketAndDoesNotLeakPureReservation()=runBlocking {
        val allocations=AtomicInteger();val held=SmbOwnedCustody(1){allocations.incrementAndGet();error("No socket allocation")}
        val opening=SmbClientOpening();opening.requestClose()
        try{SmbConnection.owned(profile,{},held,opening){fail("No constructor")};fail("Stopped") }catch(_:IOException){}
        withTimeout(3000){opening.retire()};assertEquals(0,allocations.get());assertEquals(0,held.size())
    }
    @Test fun canonicalDefaultGuardsDoNotAllocateLegacyObservedClients()=runBlocking {
        val backend=SmbStorageBackend.configuredCanonical(listOf(profile));val loc=Location.Remote(profile.endpoint,AbsolutePath("/input"))
        val source=ObservedPathSource(loc,PathObservation("input",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
        try{
            assertTrue(backend.observedPathCapabilities().isEmpty())
            assertEquals(FailureCode.UNSUPPORTED,(backend.openReadObserved(source,0) as Outcome.Failed).failure.code)
            assertEquals(FailureCode.UNSUPPORTED,(backend.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,10)){fail("No legacy holder")} as Outcome.Failed).failure.code)
            assertTrue((backend.inspectOwnedIo(10) as Outcome.Success).value.entries.isEmpty());assertEquals(0,backend.activeConnectionCount)
        }finally{backend.close()}
    }
}
