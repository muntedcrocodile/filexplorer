package dev.muntedcrocodile.filexplorer.search

import android.content.*
import android.test.InstrumentationTestCase
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import dev.muntedcrocodile.filexplorer.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.nio.file.Files

/** Compiled ONLY: production Local/Android FD + actual SQLite composition, not host backend
 * substitution. Activity scenario requires parent's unexported declaration and idle dev app.
 * These sources do not establish Android execution, keyboard/accessibility or performance. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class NativeSearchDeviceTest:InstrumentationTestCase(){
 fun testRecycledResultClickRetainsItsOriginalRunAcrossSameOrdinalReplacement(){
  instrumentation.runOnMainSync{
   fun row(name:String)=RenderedSearchRow(SearchRunHandle(java.util.UUID.randomUUID().toString()),SearchObservation.Match(1,
    SearchMatch(DirectoryEntry(Location.Local(AbsolutePath("/$name")),name,EntryMetadata(),ObjectEvidence(null,null)),emptySet())))
   val original=row("shown");val replacement=row("replacement");var clicked:RenderedSearchRow?=null
   val adapter=dev.muntedcrocodile.filexplorer.ui.TextRows<RenderedSearchRow>(instrumentation.targetContext,{it.observation.description()},{clicked=it})
   adapter.update(listOf(original));val parent=FrameLayout(instrumentation.targetContext)
   val view=adapter.getView(0,null,parent) as TextView
   assertTrue(view.text.contains("shown"));adapter.update(listOf(replacement));view.performClick()
   assertEquals(original.run,clicked!!.run);assertEquals(original.observation,clicked!!.observation)
   assertFalse(replacement.run==clicked!!.run)
  }
 }
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Search device fixture failed ${failure.code}")}
 private fun location(file:File)=Location.Local(AbsolutePath(file.absolutePath))
 private fun isolated():Pair<Context,File>{val base=instrumentation.targetContext;val root=Files.createTempDirectory(base.noBackupFilesDir.toPath(),"native-search-device-").toFile();return object:ContextWrapper(base){override fun getApplicationContext():Context=this;override fun getNoBackupFilesDir():File=root} to root}
 private suspend fun done(model:SearchScreenModel,id:SearchScreenHandle)=withTimeout(15000){model.states.first{it[id]?.run?.active==false}.getValue(id).run!!}
 fun testProductionLocalSQLiteActualUnicodeContentAndLinkBoundary()=runBlocking{
  val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context));val model=SearchScreenModel(owner)
  val user=File(root,"user").apply{mkdir()};val outside=File(root,"not selected").apply{mkdir()};File(outside,"must not appear").writeText("needle")
  File(user,".日本%20").writeBytes(byteArrayOf(0xff.toByte(),0xfe.toByte())+"雪 needle".toByteArray(Charsets.UTF_16LE))
  val folder=File(user,"nested").apply{mkdir()};File(folder,"other").writeText("no match");Files.createSymbolicLink(File(user,"unfollowed").toPath(),outside.toPath())
  try{
   val runtime=owner.open().ok();val source=runtime.withServices{files.inspect(location(user)).ok().let{SourceObject(it.location,it.evidence)}}
   val id=model.prepare(source).ok();assertNull(model.states.value.getValue(id).run)
   model.attach(id).ok();val sink=launch{model.states.collect{it[id]?.run?.let{run->model.acknowledge(run.id,run.sequence).ok()}}}
   model.start(id,NativeSearchOptions(filters=MetadataFilters(setOf(EntryType.REGULAR_FILE)),content=LiteralContentQuery("needle",maxBytesPerFile=128,maxTotalBytes=256))).ok()
   val result=done(model,id);assertEquals(SearchRunPhase.FINISHED,result.phase);assertTrue(result.summary!!.complete);assertEquals(2,result.summary.listedDirectories)
   val matches=result.observations.filterIsInstance<SearchObservation.Match>();assertEquals(listOf(".日本%20"),matches.map{it.value.entry.rawName})
   assertEquals(2L,matches.single().value.content!!.firstUtf16Offset);assertEquals(location(File(user,".日本%20")),matches.single().value.entry.location)
   assertNotNull(matches.single().value.entry.evidence.objectToken);assertTrue(result.summary.observedContentBytes<=256);assertTrue(runtime.withServices{files.jobs().ok()}.isEmpty())
   model.inspectResult(result.id,matches.single().ordinal).ok();File(user,".日本%20").writeText("changed actual content")
   assertEquals(FailureCode.CHANGED,(model.inspectResult(result.id,matches.single().ordinal) as Outcome.Failed).failure.code)
   sink.cancelAndJoin();model.detach(id)
  }finally{model.shutdown();owner.shutdown().ok();root.deleteRecursively()}
 }
 fun testProductionLocalPausedSinkCancelAndOriginalRuntimeShutdown()=runBlocking{
  val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context));val model=SearchScreenModel(owner);val user=File(root,"user").apply{mkdir()};repeat(8){File(user,"file$it").writeText("actual bytes")}
  try{
   val runtime=owner.open().ok();val source=runtime.withServices{files.inspect(location(user)).ok().let{SourceObject(it.location,it.evidence)}};val id=model.prepare(source).ok()
   model.attach(id).ok();val handle=model.start(id,NativeSearchOptions(retention=SearchRetention(unacknowledged=1))).ok()
   val observed=withTimeout(15000){model.states.first{(it[id]?.run?.sequence?:0)>0}.getValue(id).run!!}
   assertEquals(1L,observed.sequence);assertNull(observed.summary);model.detach(id);model.cancel(handle).ok();assertEquals(1,done(model,id).observations.size)
   model.start(id,NativeSearchOptions(),handle).ok();withTimeout(15000){model.states.first{it[id]?.run?.phase==SearchRunPhase.RUNNING}}
   owner.shutdown().ok();assertEquals(SearchRunPhase.CANCELLED,done(model,id).phase)
  }finally{model.shutdown();owner.shutdown().ok();root.deleteRecursively()}
 }
 fun testApprovedActivityExplicitStartAdapterAckAndRecreationDoNotRepeatSearch()=runBlocking{
  val app=instrumentation.targetContext.applicationContext as FileXplorerApplication
  assertEquals("Requires idle development app; do not replace an active user's runtime",RuntimePhase.CLOSED,app.runtime.state.value.phase);assertTrue(app.searchScreens.states.value.isEmpty())
  val root=Files.createTempDirectory(app.cacheDir.toPath(),"search-activity-fixture-").toFile();File(root,"日本 needle%20").writeText("actual bytes")
  var activity:SearchActivity?=null;var prepared:SearchScreenHandle?=null
  try{
   val runtime=app.runtime.open().ok();val source=runtime.withServices{files.inspect(location(root)).ok().let{SourceObject(it.location,it.evidence)}};val id=app.searchScreens.prepare(source).ok();prepared=id
   val intent=SearchActivity.intent(app,id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);assertEquals(setOf(SearchActivity.EXTRA_HANDLE),intent.extras!!.keySet())
   activity=instrumentation.startActivitySync(intent) as SearchActivity;instrumentation.waitForIdleSync()
   instrumentation.runOnMainSync{activity!!.window.decorView.findViewWithTag<EditText>("search_query").setText("needle")}
   assertNull(app.searchScreens.states.value.getValue(id).run) // Typing alone did not query.
   instrumentation.runOnMainSync{activity!!.window.decorView.findViewWithTag<Button>("search_start").performClick()};instrumentation.waitForIdleSync()
   val confirm=instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("android:id/button1").single();assertTrue(confirm.performAction(AccessibilityNodeInfo.ACTION_CLICK))
   val result=done(app.searchScreens,id);assertTrue(result.summary!!.complete);assertEquals(1,result.observations.size);instrumentation.waitForIdleSync()
   instrumentation.runOnMainSync{assertEquals(1,activity!!.window.decorView.findViewWithTag<ListView>("search_results").adapter.count)}
   assertEquals(result.sequence,app.searchScreens.states.value.getValue(id).run!!.acknowledged)
   val monitor=instrumentation.addMonitor(SearchActivity::class.java.name,null,false);instrumentation.runOnMainSync{activity!!.recreate()};activity=instrumentation.waitForMonitorWithTimeout(monitor,5000) as SearchActivity;instrumentation.removeMonitor(monitor);instrumentation.waitForIdleSync()
   assertEquals(result.id,app.searchScreens.states.value.getValue(id).run!!.id);assertEquals(result.summary,app.searchScreens.states.value.getValue(id).run!!.summary)
   instrumentation.runOnMainSync{assertEquals("needle",activity!!.window.decorView.findViewWithTag<EditText>("search_query").text.toString());assertEquals(1,activity!!.window.decorView.findViewWithTag<ListView>("search_results").adapter.count)}
   assertTrue(runtime.withServices{files.jobs().ok()}.isEmpty())
  }finally{activity?.let{instrumentation.runOnMainSync{it.finish()}};prepared?.let{app.searchScreens.close(it)};app.runtime.shutdown().ok();root.deleteRecursively()}
 }
}
