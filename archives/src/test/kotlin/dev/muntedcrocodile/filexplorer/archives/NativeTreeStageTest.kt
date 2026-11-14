package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Actual source facade, codecs, native tree namespace/files/close; no job/Android proof. */
class NativeTreeStageTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private fun zip(entries:List<Pair<String,ByteArray>>,stored:Boolean=false)=ByteArrayOutputStream().also{output->
        ZipOutputStream(output).use{zip->for((name,bytes)in entries){
            val entry=ZipEntry(name)
            if(stored){entry.method=ZipEntry.STORED;entry.size=bytes.size.toLong();entry.compressedSize=entry.size;entry.crc=CRC32().also{it.update(bytes)}.value}
            zip.putNextEntry(entry);zip.write(bytes);zip.closeEntry()
        }}
    }.toByteArray()
    private suspend fun open(f:ArchiveSourcesTest.Fixture,bytes:ByteArray)=ArchiveService(f.files,f.pool)
        .openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={}) as NativeArchiveSession
    private suspend fun selected(session:ArchiveSession)=session.selectForExtraction(listOf(Location.Archive(session.container,"")))
    @Test fun directDecodedTreeHasExactNamesBytesAndHashesButNoCompletedArtifactAuthority()=runBlocking {
        val data=ByteArray(70001){(it%241).toByte()};val bytes=zip(listOf("dir/雪.txt" to data,".hidden" to byteArrayOf()))
        val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true);var captured:PrivateArchiveTreeProducer?=null
        val trees=f.nativeTrees({},onProducerCaptured={_,p->captured=p})
        try{
            val session=open(f,bytes);var retained:ArchivePrivateTreeStage?=null
            val actual=session.stageNativeTree(selected(session),"chosen tree",ExtractionOptions(),trees){retained=it}
            assertSame(retained,actual);assertFalse((actual as Any) is PreparedArchiveOutput)
            val fact=trees.inspect().entry!!;assertEquals(ArchiveTreePhase.AWAITING_ADMISSION,fact.phase)
            assertFalse(fact.workerRunning);assertEquals(2,fact.capturedWriters);assertEquals(2,fact.sealedFiles);assertEquals(70001L,fact.reservedBytes)
            val path=f.root.resolve("private/tree-slot/chosen tree")
            assertEquals(setOf("", "dir", "dir/雪.txt", ".hidden"),Files.walk(path).use{all->all.map{path.relativize(it).toString()}.toList().toSet()})
            assertArrayEquals(data,Files.readAllBytes(path.resolve("dir/雪.txt")));assertEquals(0L,Files.size(path.resolve(".hidden")))
            val sealed=captured!!.files().associateBy{it.rawName}
            assertEquals(MessageDigest.getInstance("SHA-256").digest(data).joinToString(""){"%02x".format(it)},sealed.getValue("雪.txt").sha256)
            assertEquals(70001L,sealed.getValue("雪.txt").sizeBytes);assertEquals(2,sealed.size)
            assertEquals(1,f.captures.size);assertEquals(1,f.pool.inspect().ok().entries.size) // No per-member four-slot staging.
            assertTrue(f.gate.snapshot().ownedResources<20)
            assertEquals(FailureCode.CONFLICT,(trees.closeAndJoin() as Outcome.Failed).failure.code)
            assertTrue(trees.inspect().entry!!.resourcesJoined);assertTrue(session.closeAndJoin() is Outcome.Failed)
            assertTrue(f.pool.closeAndJoin() is Outcome.Failed);assertArrayEquals(data,Files.readAllBytes(path.resolve("dir/雪.txt")))
            assertArrayEquals(bytes,Files.readAllBytes(f.input))
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun treeAndSourceUseSameCacheAllowanceAndPureQuotaRefusalStartsNoNativeTree()=runBlocking {
        val data=ByteArray(1000){13};val bytes=zip(listOf("file" to data));val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val trees=f.nativeTrees({})
        try{
            val session=open(f,bytes);val sourceReservation=f.pool.inspect().ok().entries.single().reservedBytes
            f.pool.setAdmissionBudget(sourceReservation+data.size-1)
            var captured=false
            try{session.stageNativeTree(selected(session),"tree",ExtractionOptions(),trees){captured=true};fail("One original cache budget")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
            assertFalse(captured);assertNull(trees.inspect().entry);assertFalse(Files.exists(f.root.resolve("private/tree-slot/tree")))
            f.pool.setAdmissionBudget(sourceReservation+data.size)
            session.stageNativeTree(selected(session),"tree",ExtractionOptions(),trees){}
            f.pool.setAdmissionBudget(1) // Existing immutable reservations/files remain fully held.
            assertEquals(1000L,trees.inspect().entry!!.reservedBytes);assertEquals(ArchiveTreePhase.AWAITING_ADMISSION,trees.inspect().entry!!.phase)
            assertArrayEquals(data,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/file")))
            assertTrue(trees.closeAndJoin() is Outcome.Failed);assertTrue(f.pool.closeAndJoin() is Outcome.Failed)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    internal fun corruptMemberRetainsActualPartialWriterTreeAndInputWithoutSourceOrReplay()=runBlocking {
        val original=zip(listOf("file" to byteArrayOf(3,5,8)),stored=true);val bytes=original.copyOf()
        val header=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val dataOffset=30+(header.getShort(26).toInt() and 65535)+(header.getShort(28).toInt() and 65535)
        bytes[dataOffset]=(bytes[dataOffset].toInt() xor 1).toByte()
        val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true);val trees=f.nativeTrees({})
        try{
            val session=open(f,bytes);var actual:ArchivePrivateTreeStage?=null
            try{session.stageNativeTree(selected(session),"partial",ExtractionOptions(),trees){actual=it};fail("CRC failure cannot deliver a tree")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,error.code)}
            assertNotNull(actual);val fact=trees.inspect().entry!!
            assertEquals(ArchiveTreePhase.ATTENTION,fact.phase);assertEquals(1,fact.capturedWriters);assertEquals(0,fact.sealedFiles)
            assertTrue(fact.resourcesJoined);assertFalse(fact.workerRunning)
            val path=f.root.resolve("private/tree-slot/partial/file");assertTrue(Files.exists(path))
            assertArrayEquals(bytes.copyOfRange(dataOffset,dataOffset+3),Files.readAllBytes(path))
            try{session.stageNativeTree(selected(session),"retry",ExtractionOptions(),trees){};fail("No second producer or replay")}
            catch(_:ArchiveException){}
            assertFalse(Files.exists(f.root.resolve("private/tree-slot/retry")));assertArrayEquals(bytes,Files.readAllBytes(f.input))
            assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    internal fun cancellationJoinsOriginalBlockedOuterWorkerAndKeepsCapturedOpeningDiscoverable()=runBlocking {
        val bytes=zip(listOf("file" to byteArrayOf(1)));val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val entered=CompletableDeferred<Unit>();val release=CountDownLatch(1)
        val trees=f.nativeTrees({},onProducerCaptured={_,_->entered.complete(Unit);check(release.await(3,TimeUnit.SECONDS))})
        val original=CancellationException("Original tree delivery cancelled");var caught:Throwable?=null
        try{
            val session=open(f,bytes)
            val caller=launch{try{session.stageNativeTree(selected(session),"cancelled",ExtractionOptions(),trees){}}catch(error:CancellationException){caught=error;throw error}}
            withTimeout(3000){entered.await()};caller.cancel(original)
            assertTrue(trees.inspect().entry!!.producerCaptured);assertTrue(trees.inspect().entry!!.workerRunning)
            trees.abort();assertTrue(trees.inspect().entry!!.workerRunning) // Signal is not actual join proof.
            val closing=async(Dispatchers.IO){trees.closeAndJoin()}
            assertTrue(withTimeout(3000){closing.await()} is Outcome.Failed) // No Native work task allocated: cannot certify factory settlement.
            assertFalse(caller.isCompleted) // Original structured IO caller still waits for its actual callback.
            release.countDown();withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            val fact=trees.inspect().entry!!;assertEquals(ArchiveTreePhase.ATTENTION,fact.phase);assertFalse(fact.workerRunning);assertFalse(fact.resourcesJoined)
            assertFalse(Files.exists(f.root.resolve("private/tree-slot/cancelled")))
            assertArrayEquals(bytes,Files.readAllBytes(f.input))
        }finally{release.countDown();trees.closeAndJoin();f.teardown(false)}
    }
    internal fun originalFileProducerThreadDenialSurvivesNakedNonCancellableCallback()=runBlocking {
        var originalPool:ArchivePrivateContents?=null;var guarded=false
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(21),producerCaptured={_,_->
            assertTrue(hasArchiveRetirementDependencyOnCurrentThread())
            guarded=runBlocking(NonCancellable){originalPool!!.closeAndJoin() is Outcome.Failed}
            throw java.io.IOException("Controlled actual pre-create retention failure")
        });originalPool=f.pool
        try{
            try{ArchiveSources(f.files,f.pool).stageObserved(f.request(2),ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){};fail("Original callback failure")}
            catch(_:java.io.IOException){}
            assertTrue(guarded);assertFalse(hasArchiveRetirementDependencyOnCurrentThread());assertEquals(0,f.opens)
            assertEquals(ArchivePrivatePhase.ATTENTION,f.pool.inspect().ok().entries.single().phase)
        }finally{f.teardown(false)}
    }
    internal fun actualTreePreOperationCallbackCannotJoinItsOriginalPoolThroughNakedNc()=runBlocking {
        val bytes=zip(listOf("file" to byteArrayOf(7)));val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        var original:ArchivePrivateTrees?=null;var refused=false
        val trees=f.nativeTrees({},onProducerCaptured={_,_->
            assertTrue(hasArchiveRetirementDependencyOnCurrentThread())
            refused=runBlocking(NonCancellable){original!!.closeAndJoin() is Outcome.Failed}
        });original=trees
        try{
            val session=open(f,bytes)
            try{session.stageNativeTree(selected(session),"self",ExtractionOptions(),trees){};fail("Stopped pre-operation admission")}
            catch(_:IllegalStateException){}
            assertTrue(refused);assertFalse(hasArchiveRetirementDependencyOnCurrentThread())
            val fact=trees.inspect().entry!!;assertTrue(fact.producerCaptured);assertFalse(fact.resourcesJoined)
            assertEquals(ArchiveTreePhase.ATTENTION,fact.phase);assertFalse(fact.workerRunning)
            assertFalse(Files.exists(f.root.resolve("private/tree-slot/self")))
            assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
}

class NativeTreeStageHeldCase1Test { @Test fun corruptMemberRetainsActualPartialWriterTreeAndInputWithoutSourceOrReplay(){NativeTreeStageTest().corruptMemberRetainsActualPartialWriterTreeAndInputWithoutSourceOrReplay()} }

class NativeTreeStageHeldCase2Test { @Test fun cancellationJoinsOriginalBlockedOuterWorkerAndKeepsCapturedOpeningDiscoverable(){NativeTreeStageTest().cancellationJoinsOriginalBlockedOuterWorkerAndKeepsCapturedOpeningDiscoverable()} }

class NativeTreeStageHeldCase3Test { @Test fun originalFileProducerThreadDenialSurvivesNakedNonCancellableCallback(){NativeTreeStageTest().originalFileProducerThreadDenialSurvivesNakedNonCancellableCallback()} }

class NativeTreeStageHeldCase4Test { @Test fun actualTreePreOperationCallbackCannotJoinItsOriginalPoolThroughNakedNc(){NativeTreeStageTest().actualTreePreOperationCallbackCannotJoinItsOriginalPoolThroughNakedNc()} }
