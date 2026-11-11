package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*

class EditorSourceBindingTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failed: ${failure.code}")}
    private suspend fun fixture(block:suspend(DiskBackend,FileWorkspace,Path)->Unit){val root=Files.createTempDirectory("editor-selected-source-");try{val disk=DiskBackend();block(disk,BackendFileWorkspace(BackendRegistry(listOf(disk))),root)}finally{root.toFile().deleteRecursively()}}
    @Test fun changedSelectedEvidenceRefusesBeforeAnyReadOrDraftStage()=runBlocking{fixture{disk,base,root->
        val path=Files.writeString(root.resolve("input"),"original observed bytes");val location=disk.location(path);val chosen=base.inspect(location).ok()
        var reads=0
        val files=object:FileWorkspace by base{override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader>{reads++;return base.openRead(location,expected,offsetBytes)}}
        val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
        try{
            Files.writeString(path,"different source bytes")
            assertEquals(FailureCode.CHANGED,(editor.open(SourceObject(chosen.location,chosen.evidence)) as Outcome.Failed).failure.code)
            assertEquals(0,reads);assertTrue(editor.drafts().ok().isEmpty())
            assertFalse(Files.list(root.resolve("drafts")).use{it.anyMatch{p->p.fileName.toString().startsWith("draft-")||p.fileName.toString().startsWith("input-")}})
        }finally{editor.close()}
    }}
    @Test fun changedDuringActualReadRetainsOriginalExpectedAndNeverStagesDraft()=runBlocking{fixture{disk,base,root->
        val path=Files.writeString(root.resolve("input"),"original observed bytes");val location=disk.location(path);val chosen=base.inspect(location).ok()
        var passed:ObjectEvidence?=null;var actualBytes=0
        val files=object:FileWorkspace by base{override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader>{passed=expected;val reader=base.openRead(location,expected,offsetBytes).ok();return Outcome.Success(object:ContentReader{override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int{val n=reader.read(buffer,offset,length);if(n>0)actualBytes+=n;return n};override fun close()=reader.close()})}}
        var changed=false;disk.beforeRead={_,_->if(!changed){changed=true;Files.writeString(path,"changed during real IO")}}
        val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
        try{
            assertEquals(FailureCode.CHANGED,(editor.open(SourceObject(location,chosen.evidence)) as Outcome.Failed).failure.code)
            assertTrue(actualBytes>0);assertEquals(chosen.evidence,passed);assertTrue(editor.drafts().ok().isEmpty())
        }finally{editor.close()}
    }}
    @Test fun matchingOriginalObservationAndWeakReadOnlyFactsAreNeverPromoted()=runBlocking{fixture{disk,base,root->
        val path=Files.writeString(root.resolve("input"),"exact UTF8 café\r\n");val location=disk.location(path);val chosen=base.inspect(location).ok()
        val editor=EditorService(base,FileDraftStore(root.resolve("drafts")))
        try{
            val id=(editor.open(SourceObject(location,chosen.evidence)).ok() as OpenedDocument.Editable).id
            val snapshot=editor.snapshot(id).ok();assertEquals(chosen.evidence,snapshot.source.evidence);assertEquals("exact UTF8 café\r\n",snapshot.text)
        }finally{editor.close()}
        disk.weakEvidence=true
        val weak=base.inspect(location).ok();val viewerEditor=EditorService(base,FileDraftStore(root.resolve("weak-drafts")))
        try{
            val readonly=viewerEditor.open(SourceObject(location,weak.evidence)).ok() as OpenedDocument.ReadOnly
            assertEquals(ReadOnlyReason.WEAK_EVIDENCE,readonly.reason);assertEquals(weak.evidence,readonly.viewer.source.evidence)
            assertNull(readonly.viewer.source.evidence.objectToken);assertTrue(viewerEditor.drafts().ok().isEmpty())
        }finally{viewerEditor.close()}
    }}
}
