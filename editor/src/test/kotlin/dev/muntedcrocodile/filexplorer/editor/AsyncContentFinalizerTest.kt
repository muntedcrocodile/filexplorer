package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*

/** Real private channels; no Android or remote transport acceptance. */
class AsyncContentFinalizerTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private suspend fun scenario(failClose:Boolean, viewer:Boolean, cancelled:Boolean=false) {
        val root=Files.createTempDirectory("editor-async-close-")
        val path=Files.writeString(root.resolve("input"),"exact café\r\n")
        val disk=DiskBackend();val base=BackendFileWorkspace(BackendRegistry(listOf(disk)))
        val location=disk.location(path);var closes=0;var sync=0;var actual:FileChannel?=null
        val retained=ArrayList<ContentReader>()
        val original=CancellationException("Original viewer cancellation")
        val workspace=object:FileWorkspace by base {
            override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader> {
                assertEquals(base.inspect(location).ok().evidence,expected);assertEquals(0L,offsetBytes)
                val fd=FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);actual=fd
                val lock=Mutex();var stopped=false;var attempted=false;var failure=false
                val reader=object:ContentReader,AsyncContentClose {
                    override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=lock.withLock{check(!stopped);fd.read(ByteBuffer.wrap(buffer,offset,length))}
                    override fun close(){sync++;error("Actual async close required")}
                    override fun abort(){stopped=true}
                    override suspend fun closeAndJoin():Outcome<Unit> = lock.withLock {
                        stopped=true
                        if(!attempted){attempted=true;closes++;fd.close();failure=failClose;if(!failure)retained.remove(this)}
                        if(failure)Outcome.Failed(Failure(FailureCode.IO,"Actual private close unconfirmed"))else Outcome.Success(Unit)
                    }
                }
                retained+=reader
                return Outcome.Success(reader)
            }
        }
        val editor=EditorService(workspace,FileDraftStore(root.resolve("drafts")))
        try {
            if(!viewer){
                val result=editor.open(location)
                if(failClose){assertTrue(result is Outcome.Failed);assertTrue(editor.drafts().ok().isEmpty());assertEquals(1,retained.size)}
                else {val id=(result.ok() as OpenedDocument.Editable).id;assertEquals("exact café\r\n",editor.snapshot(id).ok().text)}
            }else{
                val chosen=base.inspect(location).ok();val view=StreamedViewer(workspace,ObservedObject(location,chosen.evidence))
                if(cancelled){
                    var caught:Throwable?=null
                    try{view.bytes{throw original};fail("Original cancellation") }catch(e:CancellationException){caught=e}
                    assertTrue(generateSequence(caught){it.cause}.any{it===original})
                    if(failClose)assertTrue(generateSequence(caught){it.cause}.any{it.suppressed.any{error->error is ContentCloseException}})
                }else{
                    val bytes=ArrayList<Byte>();val result=view.bytes{bytes.addAll(it.toList())}
                    assertArrayEquals(Files.readAllBytes(path),bytes.toByteArray())
                    assertEquals(failClose,result is Outcome.Failed)
                }
            }
            assertEquals(1,closes);assertEquals(0,sync);assertFalse(actual!!.isOpen)
            assertEquals(if(failClose)1 else 0,retained.size)
            assertArrayEquals("exact café\r\n".toByteArray(),Files.readAllBytes(path))
        }finally{editor.close();actual?.close();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    @Test fun strongOpenWaitsForActualCloseBeforeCommittingDraft()=runBlocking{scenario(false,false);scenario(true,false)}
    @Test fun viewerCannotReportSuccessWhenActualCloseIsUnconfirmed()=runBlocking{scenario(false,true);scenario(true,true)}
    @Test fun viewerCancellationRemainsPrimaryWhenActualCloseFails()=runBlocking{scenario(true,true,true)}
}
