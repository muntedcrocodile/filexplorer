package dev.muntedcrocodile.filexplorer.editor

import android.content.*
import android.test.InstrumentationTestCase
import android.view.inputmethod.EditorInfo
import android.text.SpannableStringBuilder
import android.view.inputmethod.BaseInputConnection
import dev.muntedcrocodile.filexplorer.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import java.nio.file.Files

/** Compiled ONLY. Public native InputConnection, production Local/SQLite and Activity paths.
 * Activity scenario requires parent's unexported manifest declaration and an idle dev app.
 * Native widget linkage is not proof of on-device keyboard/focus/accessibility/performance. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class NativeEditorDeviceTest:InstrumentationTestCase(){
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Editor device fixture failed: ${failure.code}")}
 private fun location(file:File)=Location.Local(AbsolutePath(file.absolutePath))
 private fun isolated():Pair<Context,File>{val base=instrumentation.targetContext;val root=Files.createTempDirectory(base.noBackupFilesDir.toPath(),"native-editor-device-").toFile();return object:ContextWrapper(base){override fun getApplicationContext():Context=this;override fun getNoBackupFilesDir():File=root} to root}
 private suspend fun state(model:EditorScreenModel,h:EditorDocumentHandle,predicate:(EditorDocumentState)->Boolean)=withTimeout(15000){model.documents.first{it[h]?.let(predicate)==true}.getValue(h)}
 /** Compiled only; requires the separately owned genuine Local READ_OWNED implementation.
  * DefaultUnsupported is a real failure prerequisite, never a skip or legacy-read fallback. */
 fun testObservedLocalOwnedImportSeparateChoiceAndActualSqliteAdmissionFinalBytes()=runBlocking{
  val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context));val model=EditorScreenModel(owner)
  try{
   val user=File(root,"user").apply{check(mkdir())};val file=File(user,"source").apply{writeText("original café\r\n")}
   // Explicit TEST policy only. Observed consent and non-atomic save are separate choices.
   val runtime=owner.open(RuntimeConfiguration(jobs=JobPolicy(MutationGuarantee.CHECKED))).ok()
   val selected=runtime.withServices{files.inspect(location(file)).ok()}
   val request=ObservedReadRequest(ObservedPathSource(selected.location,PathObservation.from(selected)),java.time.Instant.now(),4096)
   val handle=model.prepareObserved(request,ObservedEditorPurpose.EDITABLE_DRAFT).ok()
   val initial=model.documents.value.getValue(handle);assertNotNull(initial.observed)
   instrumentation.runOnMainSync{
    val buffer=NativeEditorBuffer(instrumentation.targetContext){lease,seq,before,after,caret->model.dispatch(EditorAction.Edit(handle,lease,seq,before,after,caret))}
    buffer.show(initial.window,true,emptyList(),null);buffer.setSelection(buffer.length())
    buffer.onCreateInputConnection(EditorInfo())!!.commitText("雪",1)
   }
   model.awaitIdle();val edited=model.documents.value.getValue(handle)
   val choice=runtime.withServices{
    val original=editor.snapshot(edited.draft!!).ok().observedOrigin!!.currentSource
    val parent=(files.parent(original.location).ok() as ParentNavigation.Available).location
    val observedParent=files.inspect(parent).ok()
    ObservedPathConsent(listOf(original),ObservedPathDirectory(parent,PathObservation.from(observedParent)),java.time.Instant.now())
   }
   val atomic=model.prepareObservedSave(handle,SavePolicy.REQUIRE_ATOMIC,choice)
   assertEquals(FailureCode.UNSUPPORTED,(atomic as Outcome.Failed).failure.code)
   val prepared=model.prepareObservedSave(handle,SavePolicy.EXPLICIT_NON_ATOMIC_RISK,choice).ok()
   assertTrue(runtime.withServices{files.jobs().ok()}.isEmpty())
   model.dispatch(EditorAction.SubmitObserved(handle,prepared.token));model.awaitIdle()
   val final=state(model,handle){it.save?.state==SaveState.COMPLETED};assertFalse(final.dirty)
   assertEquals(EditorAdmissionPhase.ADMITTED,final.admission!!.phase)
   val job=runtime.withServices{files.jobs().ok().single{it.id==final.save!!.jobId}}
   val receipt=job.items.single().checkpoint!!.verification!!
   assertEquals(prepared.input.digest,receipt.digest);assertEquals(location(file),receipt.destination.location)
   val bytes=runtime.withServices{
    files.openRead(receipt.destination.location,receipt.destination.evidence,0).ok().use{reader->
     val result=java.io.ByteArrayOutputStream();val b=ByteArray(4096)
     while(true){val n=reader.read(b);check(n in -1..b.size&&n!=0);if(n==-1)break;result.write(b,0,n)}
     result.toByteArray()
    }
   }
   assertTrue(TextCodec.encode(final.window.text,final.format!!).contentEquals(bytes))
   assertEquals(setOf("source"),user.list()!!.toSet()) // no hidden stage aliases silently filtered
   assertEquals(PrivateInputPhase.COMPLETED,runtime.withServices{editor.privateInputLedger().single().phase})
   val draft=final.draft!!;model.close(handle);owner.shutdown().ok();owner.open().ok()
   val restored=model.restoreDraft(draft).ok();assertEquals(final.window.text,model.documents.value.getValue(restored).window.text)
   assertNotNull(model.documents.value.getValue(restored).observed)
   assertEquals(1,owner.open().ok().withServices{files.jobs().ok().size}) // no restore/save replay
  }finally{model.shutdown();owner.shutdown().ok();root.deleteRecursively()}
 }
 fun testProductionNativeBufferInputConnectionActualDraftHistoryAndSQLiteSave()=runBlocking{
  val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context));val model=EditorScreenModel(owner)
  try{
   val file=File(root,"source");val original=TextCodec.encode("one\r\n雪\n",TextFormat("UTF-16LE",ByteOrderMark.UTF16_LE));file.writeBytes(original)
   val runtime=owner.open(RuntimeConfiguration(jobs=JobPolicy(MutationGuarantee.CHECKED))).ok()
   val source=runtime.withServices{files.inspect(location(file)).ok().let{SourceObject(it.location,it.evidence)}}
   val h=model.prepareOpen(source,EditorReadConsent(16777217,1048576)).ok();val initial=model.documents.value.getValue(h)
   lateinit var view:NativeEditorBuffer
   instrumentation.runOnMainSync{
    view=NativeEditorBuffer(instrumentation.targetContext){lease,seq,before,after,caret->model.dispatch(EditorAction.Edit(h,lease,seq,before,after,caret))}
    view.show(initial.window,true,initial.syntax,null);view.setSelection(view.length())
    val connection=view.onCreateInputConnection(EditorInfo())!!
    connection.beginBatchEdit();connection.setComposingText("β",1);connection.setComposingText("β😀",1)
    // An old acknowledgement must not overwrite newer composing/native text.
    view.show(initial.window,true,emptyList(),null)
    assertTrue(view.text.toString().endsWith("β😀"));assertTrue(BaseInputConnection.getComposingSpanStart(view.text)>=0)
    connection.commitText("β😀",1);connection.endBatchEdit()
   }
   model.awaitIdle();val typed=model.documents.value.getValue(h);assertTrue(typed.window.text.endsWith("β😀"));assertEquals(source.expected,typed.source.evidence)
   assertEquals(typed.window.text,runtime.withServices{editor.snapshot(typed.draft!!).ok().text})
   instrumentation.runOnMainSync{
    var unexpected=0;val recovered=NativeEditorBuffer(instrumentation.targetContext){_,_,_,_,_->unexpected++;true}
    val pending=EditorAction.Edit(h,typed.window.lease,typed.window.sequence+1,typed.window.text,typed.window.text+" retained",0,typed.window.start)
    recovered.show(typed.window,true,emptyList(),pending.after,pending)
    assertEquals(pending.after,recovered.text.toString());assertEquals(0,unexpected)
   }
   model.dispatch(EditorAction.Save(h));model.awaitIdle();assertEquals(FailureCode.UNSUPPORTED,model.documents.value.getValue(h).failure?.code);assertTrue(runtime.withServices{files.jobs().ok()}.isEmpty());assertTrue(original.contentEquals(file.readBytes()))
   model.dispatch(EditorAction.Save(h,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));model.awaitIdle();val saved=state(model,h){it.save?.state==SaveState.COMPLETED};assertFalse(saved.dirty)
   assertTrue(TextCodec.encode(saved.window.text,saved.format!!).contentEquals(file.readBytes()))
   val job=runtime.withServices{files.jobs().ok().single{it.id==saved.save!!.jobId}}
   assertEquals(JobState.COMPLETED,job.state);assertEquals(location(file),job.items.single().checkpoint!!.verification!!.destination.location)
   val draft=saved.draft!!;model.close(h);owner.shutdown().ok();owner.open().ok()
   val restored=model.restoreDraft(draft).ok();assertEquals(saved.window.text,model.documents.value.getValue(restored).window.text)
   model.dispatch(EditorAction.Undo(restored));model.awaitIdle();assertTrue(model.documents.value.getValue(restored).dirty)
  }finally{model.shutdown();owner.shutdown().ok();root.deleteRecursively()}
 }
 fun testViewerOriginalRuntimeShutdownClosesActualReaderAndFreshOpenIsExplicit()=runBlocking{
  val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context));val model=EditorScreenModel(owner)
  try{
   val file=File(root,"large").apply{writeText("x".repeat(200000))};val limits=EditorLimits(8,0)
   val runtime=owner.open(RuntimeConfiguration(editor=limits)).ok();val source=runtime.withServices{files.inspect(location(file)).ok().let{SourceObject(it.location,it.evidence)}}
   val h=model.prepareOpen(source,EditorReadConsent(9,70000)).ok();val first=state(model,h){it.pageReady};assertTrue(first.window.text.length<=65536);assertTrue(first.viewerBytes<=65536+8192)
   owner.shutdown().ok();state(model,h){it.closed};val bytes=model.documents.value.getValue(h).viewerBytes
   owner.open(RuntimeConfiguration(editor=limits)).ok();model.dispatch(EditorAction.NextPage(h));model.awaitIdle();assertEquals(bytes,model.documents.value.getValue(h).viewerBytes)
   val fresh=model.prepareOpen(source,EditorReadConsent(9,70000)).ok();assertFalse(h==fresh);state(model,fresh){it.pageReady};model.dispatch(EditorAction.NextPage(fresh));val limited=state(model,fresh){it.failure!=null}
   assertEquals(70000L,limited.viewerBytes);assertFalse(limited.eof);assertEquals(FailureCode.UNSUPPORTED,limited.failure?.code)
  }finally{model.shutdown();owner.shutdown().ok();root.deleteRecursively()}
 }
 fun testApprovedActivityPreparedHandleRecreationRetainsActualDraftWithoutSaveReplay()=runBlocking{
  val app=instrumentation.targetContext.applicationContext as FileXplorerApplication
  assertEquals("Requires idle development app; never replace an active user's runtime",RuntimePhase.CLOSED,app.runtime.state.value.phase)
  assertTrue(app.editorScreens.documents.value.isEmpty())
  val root=Files.createTempDirectory(app.cacheDir.toPath(),"editor-activity-fixture-").toFile();val file=File(root,"source").apply{writeText("actual activity draft\r\n")}
  var activity:EditorActivity?=null;var h:EditorDocumentHandle?=null
  try{
   val runtime=app.runtime.open().ok();val source=runtime.withServices{files.inspect(location(file)).ok().let{SourceObject(it.location,it.evidence)}}
   val handle=app.editorScreens.prepareOpen(source,EditorReadConsent(16777217,1048576)).ok();h=handle
   val intent=EditorActivity.intent(app,handle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
   assertEquals(setOf(EditorActivity.EXTRA_HANDLE),intent.extras!!.keySet())
   activity=instrumentation.startActivitySync(intent) as EditorActivity;instrumentation.waitForIdleSync()
   instrumentation.runOnMainSync{
    val buffer=activity!!.window.decorView.findViewWithTag<NativeEditorBuffer>("editor_buffer")
    buffer.setSelection(buffer.length());buffer.onCreateInputConnection(EditorInfo())!!.commitText("β",1)
   }
   app.editorScreens.awaitIdle();val before=app.editorScreens.documents.value.getValue(handle)
   val monitor=instrumentation.addMonitor(EditorActivity::class.java.name,null,false)
   instrumentation.runOnMainSync{activity!!.recreate()};activity=instrumentation.waitForMonitorWithTimeout(monitor,5000) as EditorActivity;instrumentation.removeMonitor(monitor);instrumentation.waitForIdleSync()
   assertEquals(before.draft,app.editorScreens.documents.value.getValue(handle).draft)
   instrumentation.runOnMainSync{assertEquals(before.window.text,activity!!.window.decorView.findViewWithTag<NativeEditorBuffer>("editor_buffer").text.toString())}
   assertTrue(runtime.withServices{files.jobs().ok()}.isEmpty());assertEquals("actual activity draft\r\n",file.readText())
   // No raw private draft deletion: actual recovery text/history deliberately remains in
   // the development app's store; shared editor exposes no discard/prune operation yet.
  }finally{activity?.let{instrumentation.runOnMainSync{it.finish()}};h?.let{app.editorScreens.close(it)};app.runtime.shutdown().ok();root.deleteRecursively()}
 }
}
