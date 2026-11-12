// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.RemoteProtocol
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Actual service/PrivateState and private filesystem, injected close/acquire faults.
 * Test teardown closes only exact captured delegates; no production release bypass. */
class ConnectionsOwnerTest {
    private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error(code.name)}
    private class Fixture(val fault:String?=null):AutoCloseable {
        val root=Files.createTempDirectory("fx-connections-owned-");val directory=root.resolve("private")
        val native=CopyOnWriteArrayList<FileChannel>();val closes=AtomicInteger();var primary:FileChannel?=null
        val entered=CountDownLatch(1);val unblock=CountDownLatch(1)
        val cancel=CancellationException("Owned original cancellation")
        var armed=false
        val io=object:ConnectionOpeningIo{
            override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit){
                val c=FileChannel.open(path,options,java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));native.add(c)
                if(path.fileName.toString()=="owner.lock")primary=c
                capture(c)
                if(fault=="acquire-cancel"&&path.fileName.toString()=="owner.lock")throw cancel
            }
            override fun close(actual:FileChannel){
                if(actual===primary){closes.incrementAndGet()
                    when(fault){"before"->throw IOException("Owned close fault");"after"->{actual.close();throw IOException("Owned after fault")};"blocked"->{entered.countDown();check(unblock.await(5,TimeUnit.SECONDS))};"close-cancel"->throw cancel}
                }else if(armed&&fault=="aux"){throw IOException("Owned auxiliary close fault")}
                actual.close()
            }
        }
        val claims=ConnectionStateClaims()
        val opening=ConnectionStateOpeningOwner(io,claims)
        val owner=ConnectionsOwner(opening)
        fun open()=owner.open(directory,ConnectionsTest.TestKeys()) as ConnectionsOwnedOpen.Ready
        override fun close(){unblock.countDown();native.forEach{it.close()};root.toFile().deleteRecursively()}
    }
    @Test fun actualLeaseForeignCopyAndLastLeaseRemainThroughBlockedNativeClose(){
        Fixture("blocked").use{f->val ready=f.open();val second=f.owner.retain(ready.lease).ok()
            assertSame(ready.service,f.owner.resolve(second).ok());assertEquals(ConnectionServiceRelease.ReleasedReference,f.owner.release(second))
            assertTrue(f.owner.resolve(second) is ConnectionResult.Failed)
            assertTrue(f.owner.resolve(object:ConnectionServiceLease{}) is ConnectionResult.Failed)
            assertTrue(ConnectionsOwner().resolve(ready.lease) is ConnectionResult.Failed)
            val executor=Executors.newFixedThreadPool(2)
            try{val released=executor.submit<ConnectionServiceRelease>{f.owner.release(ready.lease)}
                assertTrue(f.entered.await(2,TimeUnit.SECONDS))
                assertSame(ready.service,f.owner.resolve(ready.lease).ok()) // SAME last member not dropped before close
                val view=executor.submit<ConnectionsOpeningFacts>{f.owner.inspect().single()}.get(1,TimeUnit.SECONDS)
                assertEquals(1,view.serviceLeases);assertTrue(view.primaryCloseAttempted);assertEquals("CLOSING",view.phase)
                assertTrue(f.owner.release(ready.lease) is ConnectionServiceRelease.HeldReferences)
                f.unblock.countDown();assertEquals(ConnectionServiceRelease.ReleasedService,released.get(2,TimeUnit.SECONDS))
                assertTrue(f.owner.resolve(ready.lease) is ConnectionResult.Failed);assertEquals(1,f.closes.get())
            }finally{f.unblock.countDown();executor.shutdownNow();check(executor.awaitTermination(5,TimeUnit.SECONDS))}
        }
    }
    @Test fun actualPreparedClaimWatchHoldCloseAndOriginalContinuationsDrain(){
        Fixture().use{f->val ready=f.open();val s=ready.service
            var p=s.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
            ConnectionCredentials("fixture",charArrayOf('x')).use{p=s.replaceCredentials(p.id,p.revision,it).ok()}
            val prepared=s.prepare(p.context).ok();val claim=s.claimPrepared(prepared).ok();val watch=s.watchPreparedClaims().ok()
            assertTrue(f.owner.release(ready.lease) is ConnectionServiceRelease.HeldReferences);assertEquals(0,f.closes.get())
            assertFalse(prepared.isClosed);assertSame(s,f.owner.resolve(ready.lease).ok())
            assertEquals(ConnectionResult.Failed(ConnectionCode.CLOSED),s.prepare(p.context))
            assertEquals(ConnectionResult.Failed(ConnectionCode.CLOSED),s.claimPrepared(prepared))
            assertEquals(ConnectionResult.Failed(ConnectionCode.CLOSED),s.watchPreparedClaims())
            assertEquals(PreparedClaimPhase.CURRENT,s.resolvePrepared(claim).ok().phase)
            assertFalse(s.awaitPreparedClaims(watch.watch,watch.throughSequence,0).ok().lost)
            prepared.close();assertEquals(PreparedClaimPhase.REVOKED,s.resolvePrepared(claim).ok().phase)
            assertTrue(f.owner.release(ready.lease) is ConnectionServiceRelease.HeldReferences)
            s.releasePreparedClaim(claim).ok();s.releasePreparedWatch(watch.watch).ok()
            assertEquals(ConnectionServiceRelease.ReleasedService,f.owner.release(ready.lease));assertEquals(1,f.closes.get())
        }
    }
    @Test fun nativeCloseUncertaintyKeepsSameActualLeaseAndNeverNoopUpgrades(){
        for(mode in listOf("before","after"))Fixture(mode).use{f->val ready=f.open()
            repeat(3){assertTrue(f.owner.release(ready.lease) is ConnectionServiceRelease.HeldUnconfirmed)}
            assertEquals(1,f.closes.get());assertSame(ready.service,f.owner.resolve(ready.lease).ok())
            assertEquals("UNKNOWN",f.owner.inspect().single().exclusion)
            try{ready.service.close();fail()}catch(e:ConnectionException){assertEquals(ConnectionCode.IO,e.code)}
            assertEquals(1,f.closes.get())
        }
    }
    @Test fun constructorAndFinalCloseCancellationPreserveOriginalAndRetainActualOpening(){
        Fixture("acquire-cancel").use{f->try{f.open();fail()}catch(actual:CancellationException){assertSame(f.cancel,actual)}
            val view=f.owner.inspect().single();assertTrue(view.partialService&&view.partialState);assertEquals(1,view.resources);assertEquals(0,f.closes.get())}
        Fixture("close-cancel").use{f->val ready=f.open()
            try{f.owner.release(ready.lease);fail()}catch(actual:CancellationException){assertSame(f.cancel,actual)}
            assertSame(ready.service,f.owner.resolve(ready.lease).ok());assertTrue(f.owner.release(ready.lease) is ConnectionServiceRelease.HeldUnconfirmed);assertEquals(1,f.closes.get())
        }
    }
    @Test fun postInitAuxFaultKeepsStateServicePrimaryAndSameLastLease(){
        Fixture("aux").use{f->val ready=f.open();f.armed=true
            val result=ready.service.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL)
            assertEquals(ConnectionResult.Failed(ConnectionCode.AMBIGUOUS),result)
            repeat(2){assertTrue(f.owner.release(ready.lease) is ConnectionServiceRelease.HeldUnconfirmed)}
            assertEquals(0,f.closes.get());assertSame(ready.service,f.owner.resolve(ready.lease).ok());assertTrue(f.owner.inspect().single().uncertainResources>0)
        }
    }
    @Test fun ownedLeaseDoesNotPreventOpenCredentialEditRevocationAndLegacyCloseCannotDropIt(){
        Fixture().use{f->val ready=f.open();val s=ready.service
            var p=s.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
            ConnectionCredentials("first",charArrayOf('x')).use{p=s.replaceCredentials(p.id,p.revision,it).ok()}
            val old=s.prepare(p.context).ok();val claim=s.claimPrepared(old).ok()
            ConnectionCredentials("second",charArrayOf('y')).use{p=s.replaceCredentials(p.id,p.revision,it).ok()}
            assertTrue(old.isClosed);assertEquals(PreparedClaimPhase.REVOKED,s.resolvePrepared(claim).ok().phase)
            s.releasePreparedClaim(claim).ok()
            try{s.close();fail()}catch(e:ConnectionException){assertEquals(ConnectionCode.CONFLICT,e.code)}
            assertEquals(0,f.closes.get());assertSame(s,f.owner.resolve(ready.lease).ok())
            assertEquals(ConnectionServiceRelease.ReleasedService,f.owner.release(ready.lease))
        }
    }

    @Test fun finalReleaseDuringAdmittedCryptoOperationHoldsUntilActualOperationSettles(){
        Fixture().use{f->
            lateinit var ready:ConnectionsOwnedOpen.Ready
            val actual=ConnectionsTest.TestKeys()
            val keys=object:CredentialKeys{
                override fun create(id:String):javax.crypto.SecretKey{
                    assertTrue(f.owner.release(ready.lease) is ConnectionServiceRelease.HeldReferences)
                    assertEquals(0,f.closes.get());assertSame(ready.service,f.owner.resolve(ready.lease).ok())
                    return actual.create(id)
                }
                override fun existing(id:String)=actual.existing(id)
            }
            ready=f.owner.open(f.directory,keys) as ConnectionsOwnedOpen.Ready
            val p=ready.service.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
            ConnectionCredentials("fixture",charArrayOf('x')).use{ready.service.replaceCredentials(p.id,p.revision,it,true).ok()}
            assertEquals(0,f.closes.get())
            assertEquals(ConnectionServiceRelease.ReleasedService,f.owner.release(ready.lease));assertEquals(1,f.closes.get())
        }
    }

    @Test fun keyProviderCancellationIsSameOriginalThroughActualServiceOperations(){
        Fixture().use{f->
            val actual=ConnectionsTest.TestKeys();val cancellation=CancellationException("Owned key cancellation")
            var createCancelled=true;var existingCancelled=false
            val keys=object:CredentialKeys{
                override fun create(id:String):javax.crypto.SecretKey{if(createCancelled)throw cancellation;return actual.create(id)}
                override fun existing(id:String):javax.crypto.SecretKey{if(existingCancelled)throw cancellation;return actual.existing(id)}
            }
            val ready=f.owner.open(f.directory,keys) as ConnectionsOwnedOpen.Ready
            assertEquals(0,actual.acquisitions) // factory/default constructors perform no key acquisition
            var p=ready.service.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
            ConnectionCredentials("fixture",charArrayOf('x')).use{credential->
                try{ready.service.replaceCredentials(p.id,p.revision,credential,true);fail()}catch(ce:CancellationException){assertSame(cancellation,ce)}
                assertEquals(p.revision,ready.service.list().ok().single().revision)
                createCancelled=false;p=ready.service.replaceCredentials(p.id,p.revision,credential,true).ok()
            }
            existingCancelled=true
            try{ready.service.prepare(p.context);fail()}catch(ce:CancellationException){assertSame(cancellation,ce)}
            assertEquals(0,f.closes.get());assertSame(ready.service,f.owner.resolve(ready.lease).ok())
            assertEquals(ConnectionServiceRelease.ReleasedService,f.owner.release(ready.lease))
        }
    }
    @Test fun leaseAndOpeningCapacityRefuseBeforeAnyNewFilesystemOrCryptoAllocation(){
        Fixture().use{f->val ready=f.open();val held=mutableListOf(ready.lease)
            repeat(63){held.add(f.owner.retain(ready.lease).ok())}
            assertEquals(ConnectionResult.Failed(ConnectionCode.LIMIT),f.owner.retain(ready.lease))
            val untouched=f.root.resolve("must-not-create")
            assertEquals(ConnectionsOwnedOpen.Refused(ConnectionCode.LIMIT),f.owner.open(untouched,ConnectionsTest.TestKeys()))
            assertFalse(Files.exists(untouched));assertEquals(1,f.owner.inspect().single().resources)
            for(lease in held.dropLast(1))assertEquals(ConnectionServiceRelease.ReleasedReference,f.owner.release(lease))
            assertEquals(ConnectionServiceRelease.ReleasedService,f.owner.release(held.last()))
        }
        // Capacity64 UNKNOWN descriptors: no eviction, fresh path not touched, facts remain responsive.
        Fixture("acquire-cancel").use{f->
            repeat(64){index->try{f.owner.open(f.root.resolve("held-$index"),ConnectionsTest.TestKeys());fail()}catch(actual:CancellationException){assertSame(f.cancel,actual)}}
            assertEquals(64,f.owner.inspect().size);assertEquals(64,f.native.count{it.isOpen})
            val untouched=f.root.resolve("overflow")
            assertEquals(ConnectionsOwnedOpen.Refused(ConnectionCode.LIMIT),f.owner.open(untouched,ConnectionsTest.TestKeys()))
            assertFalse(Files.exists(untouched));assertEquals(64,f.owner.inspect().size)
            val another=ConnectionsOwner(ConnectionStateOpeningOwner(f.io,f.claims))
            assertEquals(ConnectionsOwnedOpen.Refused(ConnectionCode.LIMIT),another.open(untouched,ConnectionsTest.TestKeys()))
            assertTrue(another.inspect().isEmpty());assertFalse(Files.exists(untouched))
            assertEquals(0,f.closes.get())
        }
    }
    @Test fun publicLegacyAndOwnedFactoriesShareGuardBeforeDuplicateFdCanReleaseKernelLock(){
        val root=Files.createTempDirectory("fx-legacy-m0-lock-");val directory=root.resolve("private")
        val actual=Connections.open(directory,ConnectionsTest.TestKeys()).ok()
        fun blocked():Boolean{
            val script="import fcntl,sys\nf=open(sys.argv[1],'r+b')\ntry:\n fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB);print('ACQUIRED')\nexcept BlockingIOError:\n print('BLOCKED')\n"
            val child=ProcessBuilder("/usr/bin/python3","-c",script,directory.resolve("owner.lock").toString()).redirectErrorStream(true).start()
            try{check(child.waitFor(5,TimeUnit.SECONDS));assertEquals(0,child.exitValue());return child.inputStream.bufferedReader().readText().trim()=="BLOCKED"}
            finally{if(child.isAlive){child.destroyForcibly();check(child.waitFor(5,TimeUnit.SECONDS))}}
        }
        try{
            assertTrue(blocked());val before=Connections.inspectOpenings()
            assertEquals(ConnectionResult.Failed(ConnectionCode.LOCKED),Connections.open(directory,ConnectionsTest.TestKeys()))
            assertEquals(ConnectionsOwnedOpen.Refused(ConnectionCode.LOCKED),ConnectionsOwner().open(directory,ConnectionsTest.TestKeys()))
            assertEquals(before,Connections.inspectOpenings());assertTrue(blocked())
        }finally{actual.close();root.toFile().deleteRecursively()}
    }
}
