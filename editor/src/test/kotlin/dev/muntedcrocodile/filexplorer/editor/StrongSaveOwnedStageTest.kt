package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual FileChannel staging and canceled delivery, not a synthetic owned-close receipt. */
class StrongSaveOwnedStageTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 @Test fun cancelAfterActualStageRetainsOriginalOwnerWithoutAdmissionOrLegacyFallback()=runBlocking<Unit>{
  val root=Files.createTempDirectory("strong-owned-stage-cancel-")
  val target=Files.writeString(root.resolve("target"),"original")
  val disk=DiskBackend();val registry=BackendRegistry(listOf(disk))
  val engine=DurableJobEngine.open(registry,FileJobJournal(root.resolve("jobs")),JobPolicy(MutationGuarantee.CHECKED))
  val actual=FileDraftStore(root.resolve("drafts"));val staged=CompletableDeferred<PrivateEditorInput>()
  val store=object:DraftStore by actual {
   override suspend fun stage(bytes:ByteArray):PrivateEditorInput=error("No legacy stage")
   override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit):PrivateEditorInput{
    val input=actual.stageOwned(bytes,retain);staged.complete(input);awaitCancellation()
   }
  }
  val editor=EditorService(BackendFileWorkspace(registry,engine),store)
  try{
   val draft=(editor.open(disk.location(target)).ok() as OpenedDocument.Editable).id
   editor.edit(draft,TextRange(0,8),"changed 界").ok()
   val save=async{editor.save(draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK)}
   val input=withTimeout(5000){staged.await()};save.cancel(CancellationException("Original stage delivery canceled"));save.join()
   assertTrue(save.isCancelled);assertTrue(engine.jobs().ok().isEmpty());assertNull(editor.snapshot(draft).ok().save)
   val retained=editor.inputPreparationAttention().single()
   assertEquals(EditorInputPhase.ATTENTION,retained.phase);assertEquals(input,retained.input)
   assertEquals("changed 界",Files.readString(java.nio.file.Path.of((input.location as Location.Local).navigationPath.value)))
   assertEquals("original",Files.readString(target))
  }finally{
   try{editor.close();fail("Unqualified original editor retired")}catch(error:EditorFailure){assertEquals(FailureCode.CONFLICT,error.failure.code)}
   // Fixture owns the concrete legacy primary too. Its actual close is separate
   // from the logical Editor refusal; no production retirement/cleanup is inferred.
   actual.close();engine.shutdown();root.toFile().deleteRecursively()
  }
 }
 @Test fun preOwnerRefusalCannotProveAbsenceOrDropTheOriginalProducerPlaceholder()=runBlocking<Unit>{
  val root=Files.createTempDirectory("strong-owned-stage-refusal-")
  val target=Files.writeString(root.resolve("target"),"original");val disk=DiskBackend();val registry=BackendRegistry(listOf(disk))
  val engine=DurableJobEngine.open(registry,FileJobJournal(root.resolve("jobs")),JobPolicy(MutationGuarantee.CHECKED))
  val actual=FileDraftStore(root.resolve("drafts"));var legacy=0
  val store=object:DraftStore by actual {
   override suspend fun stage(bytes:ByteArray):PrivateEditorInput{legacy++;return actual.stage(bytes)}
   override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit):PrivateEditorInput=throw EditorFailure(Failure(FailureCode.UNSUPPORTED,"No owned staging"))
  }
  val editor=EditorService(BackendFileWorkspace(registry,engine),store)
  try{
   val draft=(editor.open(disk.location(target)).ok() as OpenedDocument.Editable).id
   editor.edit(draft,TextRange(0,8),"changed").ok()
   assertTrue(editor.save(draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK) is Outcome.Failed)
   assertEquals(0,legacy);assertTrue(engine.jobs().ok().isEmpty());assertNull(editor.snapshot(draft).ok().save)
   val retained=editor.inputPreparationAttention().single()
   assertEquals(EditorInputPhase.ATTENTION,retained.phase);assertNull(retained.input)
   assertEquals("original",Files.readString(target))
  }finally{
   try{editor.close();fail("Missing callback became closure proof")}catch(error:EditorFailure){assertEquals(FailureCode.CONFLICT,error.failure.code)}
   actual.close();engine.shutdown();root.toFile().deleteRecursively()
  }
 }
}
