package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.FileJobJournal
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import javax.crypto.SecretKey

/** Actual private store/root ownership; no fake raw-close failure or Android provider claim. */
class RuntimeConnectionsOpeningTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Unexpected ${failure.code}")}
    private class Fixture {
        val parent=Files.createTempDirectory("runtime-connection-opening-")
        val root=parent.resolve("runtime")
        val keys=object:CredentialKeys {
            override fun create(id:String):SecretKey=error("No implicit crypto")
            override fun existing(id:String):SecretKey=error("No implicit crypto")
        }
        fun assembly(factory:suspend(ConnectionsOwner,Path,CredentialKeys)->ConnectionsOwnedOpen={owner,path,keys->owner.open(path,keys)},
            beforeClose:suspend(String)->Unit={})=RuntimeAssembly({root},{listOf(DiskBackend())},{FileJobJournal(it.resolve("host"))},
                keys=keys,beforeClose=beforeClose,connectionFactory=factory)
        fun remove(){Files.walk(parent).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    @Test fun normalStoreLeaseTransfersBeforeOpeningCloserRemovalAndReopenGetsNewGeneration()=runBlocking<Unit>{
        val f=Fixture();val closed=mutableListOf<String>();val owner=ApplicationRuntimeOwner(f.assembly(beforeClose={closed+=it}))
        try{
            assertNull(owner.inspectConnectionsOpening());assertFalse(Files.exists(f.root))
            owner.open().ok();val first=owner.inspectConnectionsOpening()!!
            assertEquals("OPEN",first.openings.single().phase);assertEquals(1,first.openings.single().serviceLeases)
            owner.shutdown().ok();assertTrue(owner.inspectConnectionsOpening()!!.openings.isEmpty())
            assertTrue("connections" in closed);assertFalse("connections-opening" in closed)
            owner.open().ok();assertNotEquals(first.generation,owner.inspectConnectionsOpening()!!.generation)
        }finally{owner.shutdown();f.remove()}
    }
    @Test fun actualReadyStoreLostInsideFactoryKeepsConnectionsAndGlobalRootHeld()=runBlocking<Unit>{
        val f=Fixture();var ready:ConnectionsOwnedOpen.Ready?=null;var actualOwner:ConnectionsOwner?=null
        var retained:RetainedRuntimeFailure?=null;val names=mutableListOf<String>()
        val primary=java.io.IOException("Lost actual completed factory result")
        val actual=f.assembly(factory={opening,path,keys->
            actualOwner=opening;ready=opening.open(path,keys) as ConnectionsOwnedOpen.Ready
            throw primary
        },beforeClose={names+=it})
        val owner=ApplicationRuntimeOwner(object:RuntimeAssembler by actual {
            override suspend fun assemble(configuration:RuntimeConfiguration):ApplicationRuntime=try{actual.assemble(configuration)}
            catch(error:Throwable){retained=retainedOwnership(error);throw error}
        })
        try{
            assertTrue(owner.open() is Outcome.Failed)
            val store=owner.inspectConnectionsOpening()!!.openings.single()
            assertEquals("OPEN",store.phase);assertEquals(1,store.serviceLeases)
            assertEquals(RuntimeRootOpeningState.OPEN,owner.inspectRootOpening()!!.state)
            assertTrue("connections-opening" in names);assertFalse("root" in names);assertNotNull(retained)
            assertSame(primary,retained!!.cause);assertSame(retained!!.ownership,actual.retainedCleanupOwnership)
            assertTrue(owner.shutdown() is Outcome.Failed);assertTrue(owner.open() is Outcome.Failed)
        }finally{
            // Explicit test-only release of the SAME known Ready lease, not recovery by facts.
            ready?.let{assertEquals(ConnectionServiceRelease.ReleasedService,actualOwner!!.release(it.lease))}
            retained?.let{(it.ownership as ResourceStack).close()}
            f.remove()
        }
    }
    @Test fun cancelledFactoryBeforeReadyDeliveryKeepsOriginalStoreAndRoot()=runBlocking<Unit>{
        val f=Fixture();val entered=CompletableDeferred<Unit>();var ready:ConnectionsOwnedOpen.Ready?=null;var opening:ConnectionsOwner?=null
        var retained:RetainedRuntimeFailure?=null
        val assembly=f.assembly(factory={actual,path,keys->
            opening=actual;ready=actual.open(path,keys) as ConnectionsOwnedOpen.Ready
            entered.complete(Unit);awaitCancellation()
        })
        val owner=ApplicationRuntimeOwner(object:RuntimeAssembler by assembly{
            override suspend fun assemble(configuration:RuntimeConfiguration):ApplicationRuntime=try{assembly.assemble(configuration)}
            catch(error:Throwable){retained=retainedOwnership(error);throw error}
        })
        try{
            val task=launch{owner.open()};entered.await()
            val original=owner.inspectConnectionsOpening()!!
            assertEquals(1,original.openings.single().serviceLeases)
            task.cancelAndJoin()
            // No returned lease reached Assembly; its retained owner cannot claim no resource.
            assertEquals(RuntimePhase.FAILED,owner.state.value.phase)
            assertEquals(RuntimeRootOpeningState.OPEN,owner.inspectRootOpening()!!.state)
            assertEquals(original.generation,owner.inspectConnectionsOpening()!!.generation)
            assertEquals(original.openings,owner.inspectConnectionsOpening()!!.openings)
            assertNotNull(assembly.retainedCleanupOwnership)
        }finally{
            ready?.let{opening!!.release(it.lease)}
            ((retained?.ownership ?: assembly.retainedCleanupOwnership) as? ResourceStack)?.close()
            f.remove()
        }
    }
}
