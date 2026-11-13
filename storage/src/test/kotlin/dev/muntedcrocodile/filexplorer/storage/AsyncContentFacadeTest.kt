package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Actual private host channels/dispatch, not Local/SAF/Android or remote retirement proof. */
class AsyncContentFacadeTest {
    private class Disk(val path: Path, val async: Boolean, val fault: Int = 0) : StorageBackend {
        override val id = "facade-private-host"
        val location = Location.Local(AbsolutePath(path.toString()))
        val evidence: ObjectEvidence get() = ObjectEvidence(Files.getAttribute(path, "unix:dev").toString()+":"+Files.getAttribute(path,"unix:ino"),
            Files.getAttribute(path,"unix:ctime").toString()+":"+Files.getLastModifiedTime(path), Metadata.Reported(Files.size(path)))
        val held = CopyOnWriteArrayList<Reader>(); var afterCapture: suspend () -> Unit = {}
        var beforeClose: suspend () -> Unit = {}
        var expectedSeen: ObjectEvidence? = null
        override fun accepts(location: Location) = location == this.location
        inner class Reader : ContentReader, AsyncContentClose {
            val fd = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            val attempts = AtomicInteger(); val syncCalls = AtomicInteger()
            private val gate = Mutex(); private var stopped = false; private var failed = false; private var closed = false
            var closeThread: Thread? = null
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = gate.withLock {
                check(!stopped); if(length == 0) 0 else fd.read(ByteBuffer.wrap(buffer, offset, length))
            }
            override fun abort() { stopped = true }
            override fun close() { syncCalls.incrementAndGet(); throw IOException("Use actual async retirement") }
            override suspend fun closeAndJoin(): Outcome<Unit> = gate.withLock {
                beforeClose()
                abort()
                if(failed) return@withLock Outcome.Failed(Failure(FailureCode.IO, "Private fixture close unconfirmed"))
                if(closed) return@withLock Outcome.Success(Unit)
                attempts.incrementAndGet(); closeThread = Thread.currentThread()
                try {
                    if(fault == 1) throw IOException("Before close")
                    fd.close()
                    if(fault == 2) throw IOException("After close")
                    closed = true; held.remove(this); Outcome.Success(Unit)
                } catch (_: IOException) { failed = true; Outcome.Failed(Failure(FailureCode.IO, "Private fixture close unconfirmed")) }
            }
        }
        override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> {
            check(location == this.location && offset == 0L); check(expected == evidence); expectedSeen = expected
            val actual = Reader(); held += actual // actual FD/issuer retention BEFORE late result gate
            withContext(NonCancellable) { afterCapture() }
            return Outcome.Success(if(async) actual else object : ContentReader {
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int) = actual.read(buffer, offset, length)
                override fun close() { actual.fd.close(); held.remove(actual) }
            })
        }
        private fun unavailable() = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Host fixture unused port"))
        override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = unavailable()
        override suspend fun capabilities(location: Location): Outcome<LocationCapabilities> = unavailable()
        override suspend fun parent(location: Location): Outcome<ParentNavigation> = unavailable()
        override suspend fun list(location: Location, emit: suspend(ListingEvent)->Unit): Outcome<Unit> = unavailable()
        override suspend fun create(parent: Location, rawName: String, kind: CreationKind): Outcome<DirectoryEntry> = unavailable()
        override suspend fun stage(parent: Location, operationId: String): Outcome<StagedObject> = unavailable()
        override suspend fun openWrite(stage: StagedObject, resume: ResumePoint?): Outcome<ContentWriter> = unavailable()
        override suspend fun rename(source: SourceObject,parent: Location,rawName: String,destination: DestinationExpectation,guarantee: MutationGuarantee):Outcome<MutationReceipt> = unavailable()
        override suspend fun publish(stage: StagedObject,expected: ObjectEvidence,parent: Location,rawName: String,destination: DestinationExpectation,guarantee: MutationGuarantee):Outcome<MutationReceipt> = unavailable()
        override suspend fun delete(source: SourceObject,guarantee: MutationGuarantee):Outcome<MutationReceipt> = unavailable()
        override suspend fun setMode(source: SourceObject,mode:PosixMode):Outcome<DirectoryEntry> = unavailable()
        override suspend fun setOwner(source:SourceObject,uid:Int?,gid:Int?):Outcome<DirectoryEntry> = unavailable()
        override suspend fun setModified(source:SourceObject,time:java.time.Instant):Outcome<DirectoryEntry> = unavailable()
        override suspend fun createLink(parent:Location,rawName:String,target:LinkTarget,guarantee:MutationGuarantee):Outcome<DirectoryEntry> = unavailable()
    }
    private fun <T> Outcome<T>.ok(): T = when(this) { is Outcome.Success -> value; is Outcome.Failed -> throw AssertionError(failure.code) }
    @Test fun supportedActualDelegateKeepsMarkerAndClosesOnIoFromMainLikeCaller() = runBlocking<Unit> {
        val path=Files.createTempFile("facade-async", ".private"); Files.write(path,byteArrayOf(4,9,16))
        val ioThread=java.util.concurrent.atomic.AtomicReference<Thread>()
        val io=Executors.newSingleThreadExecutor { r->Thread(r,"facade-io").also{ioThread.set(it)} }.asCoroutineDispatcher()
        val caller=Executors.newSingleThreadExecutor { r->Thread(r,"main-like") }.asCoroutineDispatcher()
        val disk=Disk(path,true);val workspace=BackendFileWorkspace(BackendRegistry(listOf(disk)),io=io)
        try {
            withContext(caller) {
                val expected=disk.evidence;val reader=workspace.openRead(disk.location,expected).ok()
                assertTrue(reader is AsyncContentClose); assertEquals(expected,disk.expectedSeen)
                val bytes=ByteArray(3); assertEquals(3,reader.read(bytes));assertArrayEquals(byteArrayOf(4,9,16),bytes)
                val actual=disk.held.single();(reader as AsyncContentClose).closeAndJoin().ok()
                assertSame(ioThread.get(),actual.closeThread); assertFalse(actual.fd.isOpen)
                assertEquals(1,actual.attempts.get());assertEquals(0,actual.syncCalls.get())
                reader.closeAndJoin().ok();assertEquals(1,actual.attempts.get())
            }
            assertTrue(disk.held.isEmpty())
        } finally { disk.held.forEach{it.fd.close()};io.close();caller.close();Files.delete(path) }
    }
    @Test fun legacyActualDelegateDoesNotAcquireAsyncMarker() = runBlocking<Unit> {
        val path=Files.createTempFile("facade-legacy", ".private");Files.write(path,byteArrayOf(6))
        val disk=Disk(path,false);val workspace=BackendFileWorkspace(BackendRegistry(listOf(disk)))
        try {
            val reader=workspace.openRead(disk.location,disk.evidence).ok();assertFalse(reader is AsyncContentClose)
            val bytes=ByteArray(1);assertEquals(1,reader.read(bytes));assertEquals(6,bytes[0].toInt())
            withContext(Dispatchers.IO){reader.close()};assertTrue(disk.held.isEmpty())
        } finally { disk.held.forEach{it.fd.close()};Files.delete(path) }
    }
    @Test fun directClosePreservesCallerAncestryUntilActualIssuerChecks() = runBlocking<Unit> {
        val path=Files.createTempFile("facade-ancestry", ".private"); Files.write(path, byteArrayOf(7))
        val disk=Disk(path,true); val original=currentCoroutineContext().job
        val workspace=BackendFileWorkspace(BackendRegistry(listOf(disk)))
        disk.beforeClose={
            val actual=currentCoroutineContext().job
            val pending=java.util.ArrayDeque<Job>();pending.add(original);var visited=0;var found=false
            while(pending.isNotEmpty() && visited++<128){
                val next=pending.removeFirst();if(next===actual){found=true;break}
                next.children.forEach{pending.add(it)}
            }
            assertTrue("Actual issuer must see original caller ancestry before retirement",found)
        }
        try {
            val reader=workspace.openRead(disk.location,disk.evidence).ok()
            reader.closeContent();assertTrue(disk.held.isEmpty())
        } finally { disk.held.forEach{it.fd.close()};Files.delete(path) }
    }
    @Test fun lostDeliveryCancelsPrimarilyAndJoinsActualCloseWithoutCallingSyncOnCaller() = runBlocking<Unit> {
        cancelledReturn(0)
    }
    @Test fun lostDeliveryBeforeOrAfterNativeCloseFaultRetainsActualIssuerWithoutRetry() = runBlocking<Unit> {
        cancelledReturn(1);cancelledReturn(2)
    }
    private suspend fun cancelledReturn(fault:Int) = coroutineScope {
        val path=Files.createTempFile("facade-cancel", ".private");Files.write(path,byteArrayOf(8,21))
        val ioThread=java.util.concurrent.atomic.AtomicReference<Thread>()
        val io=Executors.newSingleThreadExecutor { r->Thread(r,"facade-cancel-io").also{ioThread.set(it)} }.asCoroutineDispatcher()
        val callerDispatcher=Executors.newSingleThreadExecutor { r->Thread(r,"main-like-cancel") }.asCoroutineDispatcher()
        val disk=Disk(path,true,fault);val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        disk.afterCapture={entered.complete(Unit);release.await()}
        val workspace=BackendFileWorkspace(BackendRegistry(listOf(disk)),io=io)
        val original=CancellationException("Original caller cancellation");var caught:Throwable?=null
        try {
            val caller=launch(callerDispatcher) {try{workspace.openRead(disk.location,disk.evidence);fail("Cancelled delivery")}
                catch(error:CancellationException){caught=error;throw error}}
            withTimeout(3000){entered.await()};val actual=disk.held.single()
            caller.cancel(original);release.complete(Unit);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.any{it===original})
            assertEquals(1,actual.attempts.get());assertEquals(0,actual.syncCalls.get());assertSame(ioThread.get(),actual.closeThread)
            if(fault==0){assertFalse(actual.fd.isOpen);assertTrue(disk.held.isEmpty())}
            else {
                assertSame(actual,disk.held.single());assertEquals(fault==1,actual.fd.isOpen)
                assertTrue(generateSequence(caught){it.cause}.any{it.suppressed.any{safe->safe.message!!.contains("issuer retains")}})
                assertTrue(withContext(io){actual.closeAndJoin()} is Outcome.Failed);assertEquals(1,actual.attempts.get())
            }
        } finally {release.complete(Unit);disk.held.forEach{it.fd.close()};io.close();callerDispatcher.close();Files.delete(path)}
    }
}
