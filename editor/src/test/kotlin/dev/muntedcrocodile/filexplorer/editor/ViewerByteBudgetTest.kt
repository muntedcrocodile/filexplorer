package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*

class ViewerByteBudgetTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failed ${failure.code}")}
    private suspend fun fixture(bytes:ByteArray,block:suspend(StreamedViewer,Tracking)->Unit){
        val root=Files.createTempDirectory("viewer-byte-budget-");val disk=DiskBackend();val base=BackendFileWorkspace(BackendRegistry(listOf(disk)));val track=Tracking(base)
        val editor=EditorService(track,FileDraftStore(root.resolve("drafts")),EditorLimits(1,0))
        try{val path=Files.write(root.resolve("input"),bytes);val chosen=base.inspect(disk.location(path)).ok();val viewer=(editor.open(SourceObject(chosen.location,chosen.evidence)).ok() as OpenedDocument.ReadOnly).viewer;block(viewer,track)}finally{editor.close();root.toFile().deleteRecursively()}
    }
    private inner class Tracking(val base:FileWorkspace):FileWorkspace by base {
        var bytes=0L;var calls=0;var closed=0;var opens=0;var expected:ObjectEvidence?=null
        val requested=ArrayList<Int>();var invalid:Int?=null
        override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader>{
            opens++;this.expected=expected;val actual=base.openRead(location,expected,offsetBytes).ok()
            return Outcome.Success(object:ContentReader{
                override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int{calls++;requested+=length;invalid?.let{return it};val n=actual.read(buffer,offset,length);if(n>0)bytes+=n;return n}
                override fun close(){closed++;actual.close()}
            })
        }
    }
    @Test fun bytesCapEveryActualRequestAndExactLimitIsPartialNotEof()=runBlocking{fixture(ByteArray(20){it.toByte()}){viewer,t->
        val observed=ArrayList<Long>();val out=java.io.ByteArrayOutputStream()
        val limited=viewer.bytes(chunkBytes=8,maxSourceBytes=11,onReadBytes={observed+=it}){out.write(it)} as Outcome.Failed
        assertEquals(FailureCode.UNSUPPORTED,limited.failure.code);assertEquals(listOf(8,3),t.requested);assertEquals(11L,t.bytes);assertEquals(listOf(8L,11L),observed);assertEquals(1,t.closed);assertEquals(viewer.source.evidence,t.expected)
        assertArrayEquals(ByteArray(11){it.toByte()},out.toByteArray())
    }}
    @Test fun zeroAndNegativeCapsRefuseBeforeContentAcquisition()=runBlocking{fixture("abc".toByteArray()){viewer,t->
        assertEquals(FailureCode.UNSUPPORTED,(viewer.text(maxSourceBytes=0){fail("Read at zero limit")} as Outcome.Failed).failure.code)
        assertEquals(FailureCode.INVALID_INPUT,(viewer.bytes(maxSourceBytes=-1){fail("Negative read")} as Outcome.Failed).failure.code)
        assertEquals(0,t.opens);assertEquals(0,t.calls)
    }}
    @Test fun textEmitsCompletePrefixWithoutFlushingPartialUnicodeOrInventingEof()=runBlocking{
        for((bytes,cap,expected)in listOf(Triple("ab€z".toByteArray(),4L,"ab"),Triple("abcdef".toByteArray(),2L,"ab"),Triple(byteArrayOf(0xef.toByte(),0xbb.toByte(),0xbf.toByte(),65,0xe2.toByte()),5L,"A"),Triple(byteArrayOf(0xff.toByte(),0xfe.toByte(),65,0,66),5L,"A"))){
            fixture(bytes){viewer,t->val out=StringBuilder();val progress=ArrayList<Long>();val result=viewer.text(maxSourceBytes=cap,onReadBytes={progress+=it}){out.append(it.text)}
                assertEquals(FailureCode.UNSUPPORTED,(result as Outcome.Failed).failure.code);assertEquals(expected,out.toString());assertFalse(out.contains('\ufffd'));assertEquals(cap,t.bytes);assertEquals(cap,progress.last());assertEquals(1,t.closed)
            }
        }
    }
    @Test fun partialBomAtLimitNeverBecomesEncodingErrorOrDecodedText()=runBlocking{
        val marks=listOf(byteArrayOf(0xef.toByte(),0xbb.toByte(),0xbf.toByte()),byteArrayOf(0xff.toByte(),0xfe.toByte()),
            byteArrayOf(0xfe.toByte(),0xff.toByte()),byteArrayOf(0,0,0xfe.toByte(),0xff.toByte()),byteArrayOf(0xff.toByte(),0xfe.toByte(),0,0))
        for(mark in marks)for(cap in 1 until mark.size)fixture(mark+byteArrayOf(65,0,0,0)){viewer,t->
            val out=StringBuilder()
            val result=viewer.text(maxSourceBytes=cap.toLong()){out.append(it.text)} as Outcome.Failed
            assertEquals(FailureCode.UNSUPPORTED,result.failure.code)
            assertTrue(result.failure.message.contains("byte limit"));assertEquals("",out.toString())
            assertEquals(cap.toLong(),t.bytes);assertEquals(1,t.closed)
        }
    }
    @Test fun eofRequiresUnusedAllowanceAndLegacyEmitOverloadsStillWork()=runBlocking{fixture("abc".toByteArray()){viewer,t->
        assertTrue(viewer.text(maxSourceBytes=4){assertEquals("abc",it.text)} is Outcome.Success);assertEquals(3,t.bytes)
        val before=t.calls;assertTrue(viewer.bytes(4,{assertArrayEquals("abc".toByteArray(),it)}) is Outcome.Success);assertTrue(t.calls>before)
        assertTrue(viewer.text(EncodingChoice.AutoUnicode,{assertEquals("abc",it.text)}) is Outcome.Success)
        assertEquals(3,t.closed)
    }}
    @Test fun invalidReaderCountsAndCallbackFailureCloseActualReader()=runBlocking{
        for(count in listOf(-2,0,9)){fixture("a".repeat(20).toByteArray()){viewer,t->t.invalid=count;assertEquals(FailureCode.IO,(viewer.bytes(chunkBytes=8,maxSourceBytes=8){} as Outcome.Failed).failure.code);assertEquals(1,t.closed)}}
        fixture("abc".toByteArray()){viewer,t->assertEquals(FailureCode.IO,(viewer.text(maxSourceBytes=20,onReadBytes={throw java.io.IOException("Owned progress failure")}){} as Outcome.Failed).failure.code);assertEquals(1,t.closed)}
        fixture("abc".toByteArray()){viewer,t->assertEquals(FailureCode.IO,(viewer.bytes(maxSourceBytes=20){throw java.io.IOException("Owned observer failure")} as Outcome.Failed).failure.code);assertEquals(1,t.closed)}
    }
    @Test fun cancellationAtRealCallbackClosesReaderAndPreservesCancellation()=runBlocking{fixture("abc".repeat(100).toByteArray()){viewer,t->
        val entered=CompletableDeferred<Unit>();val job=launch{viewer.text(maxSourceBytes=1000){entered.complete(Unit);awaitCancellation()}}
        entered.await();job.cancelAndJoin();assertEquals(1,t.closed);assertTrue(t.bytes<=1000)
    }}
}
