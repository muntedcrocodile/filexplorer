package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class NativeSharedExpansionTest {
    private val data=ByteArray(128){it.toByte()}
    private fun zip(bytes:ByteArray,name:String)=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->
        z.putNextEntry(ZipEntry(name));z.write(bytes);z.closeEntry()
    }}.toByteArray()
    private suspend fun member(session:ArchiveSession)=ArrayList<ArchiveMember>().also{out->session.list{out+=it}}.single()
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private inner class Setup(val inner:ByteArray=zip(data,"file"),val cap:Long,tree:Boolean=false){
        val bytes=zip(inner,"inner.zip");val f=ArchiveSourcesTest().Fixture(bytes,includeTree=tree)
        val service=ArchiveService(f.files,f.pool,ArchiveLimits(memberBytes=cap,expandedBytes=cap))
        lateinit var parent:ArchiveSession;lateinit var child:ArchiveSession;lateinit var rootMember:ArchiveMember;lateinit var file:ArchiveMember
        suspend fun open(){parent=service.openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
            rootMember=member(parent);child=parent.openNestedOwned(rootMember,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,retainSession={});file=member(child)}
        suspend fun finish(){f.teardown(false)}
    }
    private suspend fun limited(action:suspend()->Unit){try{action();fail("Original shared expansion allowance must refuse")}
        catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}}
    @Test fun parentContainerAndChildPayloadShareOneAllowanceBeforeOutputCaptureOrCreate()=runBlocking {
        val inner=zip(data,"file");val x=Setup(inner,inner.size+data.size-1L)
        try{x.open();val captures=x.f.captures.size;var captured=false
            limited{val output=x.child.materializeOwned(x.file,"blocked"){captured=true};(output as AsyncContentClose).closeAndJoin().ok()}
            assertFalse(captured);assertEquals(captures,x.f.captures.size)
            assertFalse(Files.exists(x.f.root.resolve("private/slot2/blocked")))
            assertArrayEquals(inner,Files.readAllBytes(x.f.root.resolve("private/slot1/nested.container")))
            assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
        }finally{x.finish()}
    }
    @Test fun wholeTreeAfterNestedMaterializationUsesSameNonrefundableAllowance()=runBlocking {
        val inner=zip(data,"file");val x=Setup(inner,inner.size+2*data.size-1L,true)
        val trees=x.f.nativeTrees({})
        try{x.open();val out=x.child.materialize(x.file,"first");(out as AsyncContentClose).closeAndJoin().ok()
            var captured=false;limited{x.child.stageNativeTree(x.child.selectForExtraction(listOf(x.file.location)),"blocked",ExtractionOptions(),trees){captured=true}}
            assertFalse(captured);assertNull(trees.inspect().entry);assertFalse(Files.exists(x.f.root.resolve("private/tree-slot/blocked")))
        }finally{trees.closeAndJoin();x.finish()}
    }
    @Test fun parentMaterializationAfterChildTreeCannotResetExpansionAndTreeBytesStayHeld()=runBlocking {
        val inner=zip(data,"file");val x=Setup(inner,2L*inner.size+data.size-1,true)
        val trees=x.f.nativeTrees({})
        try{x.open();x.child.stageNativeTree(x.child.selectForExtraction(listOf(x.file.location)),"tree",ExtractionOptions(),trees){}
            var captured=false;limited{val out=x.parent.materializeOwned(x.rootMember,"blocked"){captured=true};(out as AsyncContentClose).closeAndJoin().ok()}
            assertFalse(captured);assertNotNull(trees.inspect().entry)
            assertArrayEquals(data,Files.readAllBytes(x.f.root.resolve("private/tree-slot/tree/file")))
            assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }finally{trees.closeAndJoin();x.finish()}
    }
    @Test fun cancelledChildReservationIsNotRefundedToParentOrRepeatedChildAttempt()=runBlocking {
        val inner=zip(data,"file");val x=Setup(inner,inner.size+2*data.size-1L)
        val original=CancellationException("Original controlled expansion cancellation");var caught:Throwable?=null
        try{x.open();val caller=launch{val actual=currentCoroutineContext()[Job]!!
                try{x.child.materializeOwned(x.file,"cancelled"){actual.cancel(original)}}catch(error:CancellationException){caught=error;throw error}}
            withTimeout(3000){caller.join()};assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            var captured=false;limited{val out=x.child.materializeOwned(x.file,"retry"){captured=true};(out as AsyncContentClose).closeAndJoin().ok()}
            assertFalse(captured);assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
        }finally{x.finish()}
    }
    @Test fun crcFailureAndActualAcknowledgedCleanupDoNotRefundChildReservation()=runBlocking {
        val inner=zip(data,"file");val header=ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        val central=inner.indices.first{it+4<=inner.size&&header.getInt(it)==0x02014b50}
        header.putInt(central+16,header.getInt(central+16) xor 1)
        val x=Setup(inner,2L*inner.size+data.size-1)
        try{x.open();var captured:PrivateArchiveOutput?=null
            try{x.child.materializeOwned(x.file,"bad"){captured=it};fail("Real CRC mismatch")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,error.code)}
            assertNotNull(captured);val count=x.f.captures.size;var retried=false
            limited{val out=x.parent.materializeOwned(x.rootMember,"retry"){retried=true};(out as AsyncContentClose).closeAndJoin().ok()}
            assertFalse(retried);assertEquals(count,x.f.captures.size)
            assertFalse(Files.exists(x.f.root.resolve("private/slot2/bad")))
            (captured as AsyncContentClose).closeAndJoin().ok() // Actual positive partial disposition, not a presumed unknown.
            assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
            (x.child as AsyncContentClose).closeAndJoin().ok();(x.parent as AsyncContentClose).closeAndJoin().ok()
        }finally{x.finish()}
    }
    internal fun failedChildTreeRetainsOriginalPartialNamespaceAndDoesNotRefundOriginalAllowance()=runBlocking {
        val inner=zip(data,"file");val header=ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        val central=inner.indices.first{it+4<=inner.size&&header.getInt(it)==0x02014b50}
        header.putInt(central+16,header.getInt(central+16) xor 1)
        val x=Setup(inner,2L*inner.size+data.size-1,true)
        val trees=x.f.nativeTrees({})
        try{x.open();var stage:ArchivePrivateTreeStage?=null
            try{x.child.stageNativeTree(x.child.selectForExtraction(listOf(x.file.location)),"partial",ExtractionOptions(),trees){stage=it};fail("Actual tree CRC failure")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,error.code)}
            assertNotNull(stage);assertEquals(ArchiveTreePhase.ATTENTION,trees.inspect().entry!!.phase)
            assertArrayEquals(data,Files.readAllBytes(x.f.root.resolve("private/tree-slot/partial/file")))
            var captured=false;limited{val out=x.parent.materializeOwned(x.rootMember,"retry"){captured=true};(out as AsyncContentClose).closeAndJoin().ok()}
            assertFalse(captured);assertTrue(trees.closeAndJoin() is Outcome.Failed)
            assertTrue((x.child as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertArrayEquals(data,Files.readAllBytes(x.f.root.resolve("private/tree-slot/partial/file")))
            assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
        }finally{trees.closeAndJoin();x.finish()}
    }
    @Test fun exactOriginalBoundaryAllowsOneActualNestedOutputButDisposalDoesNotRefundIt()=runBlocking {
        val inner=zip(data,"file");val x=Setup(inner,inner.size+data.size.toLong())
        try{x.open();val output=x.child.materialize(x.file,"exact")
            assertArrayEquals(data,Files.readAllBytes(x.f.root.resolve("private/slot2/exact")))
            (output as AsyncContentClose).closeAndJoin().ok()
            var captured=false;limited{x.child.materializeOwned(x.file,"again"){captured=true}}
            assertFalse(captured);(x.child as AsyncContentClose).closeAndJoin().ok();(x.parent as AsyncContentClose).closeAndJoin().ok()
        }finally{x.finish()}
    }
    internal fun actualTreeSizeOverrunPoisonsParentWhileOriginalIncompleteTreeRemainsHeld()=runBlocking {
        val inner=zip(data,"file");val header=ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        val central=inner.indices.first{it+4<=inner.size&&header.getInt(it)==0x02014b50}
        header.putInt(central+24,data.size-1)
        val x=Setup(inner,inner.size+10L*data.size,true)
        val trees=x.f.nativeTrees({})
        try{x.open();limited{x.child.stageNativeTree(x.child.selectForExtraction(listOf(x.file.location)),"partial",ExtractionOptions(),trees){}}
            assertEquals(ArchiveTreePhase.ATTENTION,trees.inspect().entry!!.phase)
            val path=x.f.root.resolve("private/tree-slot/partial/file");assertTrue(Files.exists(path))
            val partial=Files.readAllBytes(path);assertTrue(partial.size<data.size)
            var captured=false;limited{x.parent.materializeOwned(x.rootMember,"retry"){captured=true}}
            assertFalse(captured);assertTrue((x.child as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertArrayEquals(partial,Files.readAllBytes(path));assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
        }finally{trees.closeAndJoin();x.finish()}
    }
    @Test fun actualChildSizeOverrunPoisonsOriginalParentBudgetAfterAcknowledgedCleanup()=runBlocking {
        val inner=zip(data,"file");val header=ByteBuffer.wrap(inner).order(ByteOrder.LITTLE_ENDIAN)
        val central=inner.indices.first{it+4<=inner.size&&header.getInt(it)==0x02014b50}
        header.putInt(central+24,data.size-1) // Actual deflate stream still contains all128 bytes.
        val x=Setup(inner,inner.size+10L*data.size)
        try{x.open();var output:PrivateArchiveOutput?=null
            limited{x.child.materializeOwned(x.file,"overrun"){output=it}}
            assertNotNull(output);val captures=x.f.captures.size;var parentCaptured=false
            limited{val out=x.parent.materializeOwned(x.rootMember,"retry"){parentCaptured=true};(out as AsyncContentClose).closeAndJoin().ok()}
            assertFalse(parentCaptured);assertEquals(captures,x.f.captures.size)
            assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
            (output as AsyncContentClose).closeAndJoin().ok()
            assertFalse(Files.exists(x.f.root.resolve("private/slot2/overrun")))
            (x.child as AsyncContentClose).closeAndJoin().ok();(x.parent as AsyncContentClose).closeAndJoin().ok()
        }finally{x.finish()}
    }
}

class NativeSharedExpansionHeldCase1Test { @Test fun failedChildTreeRetainsOriginalPartialNamespaceAndDoesNotRefundOriginalAllowance(){NativeSharedExpansionTest().failedChildTreeRetainsOriginalPartialNamespaceAndDoesNotRefundOriginalAllowance()} }

class NativeSharedExpansionHeldCase2Test { @Test fun actualTreeSizeOverrunPoisonsParentWhileOriginalIncompleteTreeRemainsHeld(){NativeSharedExpansionTest().actualTreeSizeOverrunPoisonsParentWhileOriginalIncompleteTreeRemainsHeld()} }
