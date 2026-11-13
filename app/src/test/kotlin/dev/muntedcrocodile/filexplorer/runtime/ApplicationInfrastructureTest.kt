package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.FileJobJournal
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

/** Real private files/Connections membership and Application generations. No SSH/network,
 * Android keystore, gate graph-seal or server-custodian proof. */
class ApplicationInfrastructureTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
    private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error(code.name)}
    private class Fixture {
        val parent=Files.createTempDirectory("application-infrastructure-");val path=parent.resolve("runtime")
        val calls=AtomicInteger()
        val keys=object:CredentialKeys {
            override fun create(id:String):SecretKey=error("No key acquisition")
            override fun existing(id:String):SecretKey=error("No key acquisition")
        }
        val capsule=ApplicationInfrastructure({calls.incrementAndGet();path},keys)
        fun remove(){Files.walk(parent).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    @Test fun pureConstructorAndSeveralGenerationsKeepExactRootConnectionsAndRemotes()=runBlocking<Unit>{
        val f=Fixture()
        try{
            assertEquals(0,f.calls.get());assertFalse(Files.exists(f.path));assertEquals("NEW",f.capsule.snapshot().phase)
            var a:ApplicationInfrastructure.Generation?=null
            val first=f.capsule.borrow{a=it}
            assertSame(first.generation,a);assertEquals(2,f.capsule.snapshot().connections!!.openings.single().serviceLeases)
            assertFalse(f.capsule.permitsBorrow());assertTrue(f.capsule.closeAndJoin() is Outcome.Failed)
            try{f.capsule.borrow{};fail("Second simultaneous generation") }catch(_:IllegalStateException){}
            try{PrivateRuntimeRoot(f.path);fail("Duplicate owner") }catch(_:Exception){}
            f.capsule.release(first.generation)
            assertTrue(f.capsule.permitsBorrow())
            assertEquals(RuntimeRootOpeningState.OPEN,f.capsule.snapshot().root!!.state)
            assertEquals(1,f.capsule.snapshot().connections!!.openings.single().serviceLeases)
            repeat(3){
                val next=f.capsule.borrow{}
                assertSame(first.root,next.root);assertSame(first.connections,next.connections);assertSame(first.remotes,next.remotes)
                f.capsule.release(next.generation)
            }
            assertEquals(1,f.calls.get());f.capsule.closeAndJoin().ok()
            assertEquals("CLOSED",f.capsule.snapshot().phase)
            assertEquals(RuntimeRootOpeningState.CLOSED,f.capsule.snapshot().root!!.state)
            assertTrue(f.capsule.snapshot().connections!!.openings.isEmpty())
        }finally{f.capsule.closeAndJoin();f.remove()}
    }
    @Test fun foreignGenerationCannotReleaseAndCaptureFailureIsDiscoverableBeforeLeaseWork()=runBlocking<Unit>{
        val f=Fixture();val alien=Fixture();var retained:ApplicationInfrastructure.Generation?=null
        val original=CancellationException("Lost capture")
        try{
            try{f.capsule.borrow{retained=it;throw original};fail("Expected original")}
            catch(actual:CancellationException){assertSame(original,actual)}
            assertEquals(1,f.capsule.snapshot().generations);assertEquals(1,f.capsule.snapshot().connections!!.openings.single().serviceLeases)
            try{alien.capsule.release(checkNotNull(retained));fail("Foreign issuer") }catch(_:IllegalStateException){}
            assertEquals(1,f.capsule.snapshot().generations)
            f.capsule.release(checkNotNull(retained));f.capsule.closeAndJoin().ok()
        }finally{f.capsule.closeAndJoin();alien.capsule.closeAndJoin();f.remove();alien.remove()}
    }
    @Test fun preparedClaimSurvivesGenerationAndBlocksFinalServiceCloseWithoutEqualPathReplacement()=runBlocking<Unit>{
        val f=Fixture()
        val first=f.capsule.borrow{}
        var prepared:PreparedConnection?=null;var claim:PreparedClaim?=null
        try{
            val profile=first.connections.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
            // No credentials needed to demonstrate actual prepared membership; supply transient
            // credentials through the actual service rather than caller-built profile facts.
            ConnectionCredentials("fixture",charArrayOf('x')).use{first.connections.replaceCredentials(profile.id,profile.revision,it).ok()}
            prepared=first.connections.prepare(profile.id).ok();claim=first.connections.claimPrepared(prepared!!).ok()
            f.capsule.release(first.generation)
            val next=f.capsule.borrow{}
            assertSame(first.connections,next.connections)
            assertEquals(PreparedClaimPhase.CURRENT,next.connections.resolvePrepared(claim!!).ok().phase)
            f.capsule.release(next.generation)
            assertTrue(f.capsule.closeAndJoin() is Outcome.Failed)
            assertEquals("WAITING_CHILDREN",f.capsule.snapshot().phase)
            assertEquals(RuntimeRootOpeningState.OPEN,f.capsule.snapshot().root!!.state)
            // Known no-native-close child refusal is drainable through original membership.
            // It does not allow a new generation or replay a previously successful closer.
            assertFalse(f.capsule.permitsBorrow())
            assertTrue(f.capsule.closeAndJoin() is Outcome.Failed)
            prepared!!.close();first.connections.releasePreparedClaim(claim!!).ok();claim=null
            f.capsule.closeAndJoin().ok();assertEquals("CLOSED",f.capsule.snapshot().phase)
        }finally{
            prepared?.close();claim?.let{first.connections.releasePreparedClaim(it)}
            if(f.capsule.closeAndJoin() is Outcome.Success)f.remove()else retained+=f
        }
    }
    @Test fun actualRuntimeReopenUsesSameInfrastructureAndNeverClosesItOnFileShutdown()=runBlocking<Unit>{
        val f=Fixture();val closed=mutableListOf<String>()
        val assembler=RuntimeAssembly({f.path},{listOf(DiskBackend())},{FileJobJournal(it.resolve("host"))},
            keys=f.keys,beforeClose={closed+=it},infrastructure=f.capsule)
        val owner=ApplicationRuntimeOwner(assembler)
        try{
            val first=owner.open().ok()
            val actual=first.withServices{connections to remotes}
            owner.shutdown().ok()
            assertTrue(f.capsule.permitsBorrow());assertEquals(RuntimeRootOpeningState.OPEN,owner.inspectRootOpening()!!.state)
            assertTrue("infrastructure" in closed);assertFalse("connections" in closed);assertFalse("root" in closed);assertFalse("remotes" in closed)
            val second=owner.open(RuntimeConfiguration(workspace=dev.muntedcrocodile.filexplorer.workspace.WorkspaceLimits(maxTabs=6))).ok()
            val current=second.withServices{connections to remotes}
            assertSame(actual.first,current.first);assertSame(actual.second,current.second)
            assertNotSame(first,second);owner.shutdown().ok();f.capsule.closeAndJoin().ok()
        }finally{owner.shutdown();f.capsule.closeAndJoin();f.remove()}
    }
    @Test fun actualRouteUseKeepsOriginalPreparedSupplierLiveAcrossGenerationAndFinalRefusal()=runBlocking<Unit>{
        val f=Fixture();var permit:dev.muntedcrocodile.filexplorer.remote.SshRoutePermit?=null
        var actualProfile:dev.muntedcrocodile.filexplorer.remote.SftpProfile?=null
        var closed=0
        val data=Files.createDirectory(f.parent.resolve("data"))
        val disk=DiskBackend()
        val capsule=ApplicationInfrastructure({f.path},f.keys,remoteFactory={service->
            RuntimeRemotes(service,RemoteBackendFactory{error("SFTP must use exact selected factory")},
                WitnessedSftpBackendFactory{prepared,route,_->
                    permit=route;actualProfile=prepared.sftp
                    val backend=object:dev.muntedcrocodile.filexplorer.storage.StorageBackend by disk {
                        override val id="sftp-v3-v1"
                        override fun accepts(location:Location)=location is Location.Remote&&location.endpoint==prepared.endpoint
                        override suspend fun inspect(location:Location):Outcome<DirectoryEntry> =
                            Outcome.Success(disk.inspect(disk.location(data)).ok().copy(location=location))
                    }
                    OwnedRemoteBackend(backend){closed++}
                })
        })
        try{
            val first=capsule.borrow{}
            val wire=java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(wire).apply{writeInt(11);writeBytes("ssh-ed25519");writeInt(32);write(ByteArray(32))}
            val pin="ssh-ed25519 "+java.util.Base64.getEncoder().encodeToString(wire.toByteArray())
            var saved=first.connections.create(ConnectionSpec(RemoteProtocol.SFTP,"example.invalid",22,sshPins=listOf(pin)),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
            saved=ConnectionCredentials("fixture",charArrayOf('x')).use{first.connections.replaceCredentials(saved.id,saved.revision,it).ok()}
            val handle=first.remotes.connect(saved.context).ok()
            val use=first.remotes.sshAuthority.reserveNewUse(checkNotNull(permit)).ok()
            capsule.release(first.generation)
            assertTrue(capsule.closeAndJoin() is Outcome.Failed)
            assertEquals("OPEN",capsule.snapshot().phase);assertEquals(0,closed)
            val next=capsule.borrow{}
            assertSame(first.remotes,next.remotes)
            assertEquals(RemoteRoutePhase.ACTIVE,next.remotes.states.value.getValue(handle).phase)
            next.remotes.sshAuthority.verifyProfile(checkNotNull(permit),checkNotNull(actualProfile)).ok()
            next.remotes.sshAuthority.completeUse(use,dev.muntedcrocodile.filexplorer.remote.SshUseDisposition.LOCAL_NO_SEND,null).ok()
            capsule.release(next.generation);capsule.closeAndJoin().ok();assertEquals(1,closed)
        }finally{if(capsule.closeAndJoin() is Outcome.Success)f.remove()else retained+=capsule}
    }
    @Test fun actualNativeCapsuleUsesOneBoundConnectionsMemberAcrossGenerations()=runBlocking<Unit>{
        val f=Fixture();val capsule=ApplicationInfrastructure({f.path},f.keys,privateIoRoot={f.parent})
        try{
            val first=capsule.borrow{}
            assertEquals(dev.muntedcrocodile.filexplorer.storage.PrivateIoGatePhase.DENY_ALL,capsule.snapshot().privateIo!!.phase)
            assertEquals(setOf("jobs","workspace","drafts","connections","archives"),first.privateDirectories.keys)
            first.connections.privateIoBinding().ok()
            val issued=capsule.issuedContext(first.generation)
            val foreign=Fixture()
            try{foreign.capsule.issuedContext(first.generation);fail("Foreign generation context") }catch(_:IllegalStateException){}
            finally{foreign.capsule.closeAndJoin();foreign.remove()}
            val record=first.connections.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
            capsule.release(first.generation)
            val next=capsule.borrow{}
            assertSame(first.connections,next.connections)
            assertSame(issued,capsule.issuedContext(next.generation))
            try{capsule.issuedContext(first.generation);fail("Retired generation") }catch(_:IllegalStateException){}
            assertSame(first.privateDirectories.getValue("connections"),next.privateDirectories.getValue("connections"))
            assertEquals(record.id,next.connections.list().ok().single().id)
            capsule.release(next.generation);capsule.closeAndJoin().ok()
            assertEquals("CLOSED",capsule.snapshot().phase)
            assertEquals(dev.muntedcrocodile.filexplorer.storage.PrivateIoGatePhase.CLOSED,capsule.snapshot().privateIo!!.phase)
        }finally{if(capsule.closeAndJoin() is Outcome.Success)f.remove()else retained+=capsule}
    }
    @Test fun actualFileRuntimeUsesTypedGateJournalOpeningAndReopensWithoutSQLite()=runBlocking<Unit>{
        val f=Fixture();val capsule=ApplicationInfrastructure({f.path},f.keys,privateIoRoot={f.parent})
        var capturedBeforeIo=false
        var lastStage="before assembly"
        val assembler=RuntimeAssembly({f.path},{listOf(DiskBackend())},{error("No plain-FD fallback")},keys=f.keys,
            infrastructure=capsule,checkpoint={lastStage=it},privateJournal={member,retain->
                dev.muntedcrocodile.filexplorer.jobs.OwnedFileJobJournal.open(member){actual->
                    assertEquals(dev.muntedcrocodile.filexplorer.jobs.OwnedFileJournalPhase.OPENING,actual.snapshot().phase)
                    assertEquals(0,actual.snapshot().retainedResources);retain(actual);capturedBeforeIo=true
                }
            },privateWorkspace=GateWorkspaceStore::open)
        val owner=ApplicationRuntimeOwner(assembler)
        try{
            val result=owner.open()
            check(result is Outcome.Success){"Actual open failed after $lastStage: $result; infrastructure=${capsule.snapshot()}; drafts=${owner.inspectEditorOpening()}; journal=${owner.inspectJobJournalOpening()}; workspace=${owner.inspectWorkspaceOpening()}"}
            assertTrue(capturedBeforeIo)
            assertEquals("OPEN",owner.inspectWorkspaceOpening()!!.phase)
            assertEquals(dev.muntedcrocodile.filexplorer.jobs.OwnedFileJournalPhase.READY,owner.inspectJobJournalOpening()!!.phase)
            assertFalse(Files.exists(f.path.resolve("jobs/jobs.sqlite")));assertTrue(Files.size(f.path.resolve("jobs/jobs.bin"))>0)
            owner.shutdown().ok()
            assertEquals(dev.muntedcrocodile.filexplorer.jobs.OwnedFileJournalPhase.CLOSED,owner.inspectJobJournalOpening()!!.phase)
            assertEquals("CLOSED",owner.inspectWorkspaceOpening()!!.phase)
            val id=owner.inspectJobJournalOpening()!!.id
            owner.open().ok();assertNotEquals(id,owner.inspectJobJournalOpening()!!.id)
            owner.shutdown().ok();capsule.closeAndJoin().ok()
        }finally{owner.shutdown();if(capsule.closeAndJoin() is Outcome.Success)f.remove()else retained+=capsule}
    }
    @Test fun unimportedLegacyDatabaseRefusesBeforeNewJournalAndPreservesOriginalBytes()=runBlocking<Unit>{
        val f=Fixture();PrivateRuntimeRoot(f.path).close()
        val old=f.path.resolve("jobs/jobs.sqlite");val original="unchanged legacy fixture bytes".toByteArray();Files.write(old,original)
        val capsule=ApplicationInfrastructure({f.path},f.keys,privateIoRoot={f.parent})
        var constructors=0
        val assembly=RuntimeAssembly({f.path},{listOf(DiskBackend())},{error("No legacy constructor")},keys=f.keys,
            infrastructure=capsule,privateJournal={member,retain->constructors++;dev.muntedcrocodile.filexplorer.jobs.OwnedFileJobJournal.open(member,retain)})
        val owner=ApplicationRuntimeOwner(assembly)
        try{
            assertTrue(owner.open() is Outcome.Failed);assertEquals(0,constructors);assertNull(owner.inspectJobJournalOpening())
            assertArrayEquals(original,Files.readAllBytes(old));assertFalse(Files.exists(f.path.resolve("jobs/jobs.bin")))
            assertFalse(Files.exists(f.path.resolve("jobs/owner.lock")));assertEquals(0,capsule.snapshot().generations)
            capsule.closeAndJoin().ok()
        }finally{owner.shutdown();if(capsule.closeAndJoin() is Outcome.Success)f.remove()else retained+=capsule}
    }
    companion object {private val retained=java.util.concurrent.CopyOnWriteArrayList<Any>()}
}
