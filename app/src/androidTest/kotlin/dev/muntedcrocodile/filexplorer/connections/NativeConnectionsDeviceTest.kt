package dev.muntedcrocodile.filexplorer.connections

import android.content.*
import android.os.Parcelable
import android.test.InstrumentationTestCase
import android.util.SparseArray
import android.view.*
import android.view.autofill.AutofillValue
import android.view.inputmethod.EditorInfo
import android.widget.*
import dev.muntedcrocodile.filexplorer.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.security.Security

/** COMPILED ONLY. Actual Android Local/FD + SQLite/AndroidKeyStore/native widget/Activity
 * paths. No host-success substitution. Requires unlocked development app/final device gate;
 * Activity scenario requires parent's unexported declaration and idle app. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class NativeConnectionsDeviceTest:InstrumentationTestCase(){
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Device connection case ${failure.code}")}
 private suspend fun done(model:ConnectionScreenModel,id:ConnectionScreenHandle,action:ConnectionActionHandle)=withTimeout(15000){model.states.first{it[id]?.actions?.any{a->a.id==action&&!a.active}==true}.getValue(id).actions.single{it.id==action}}
 private fun isolated():Pair<Context,File>{val base=instrumentation.targetContext;val root=Files.createTempDirectory(base.noBackupFilesDir.toPath(),"connection-device-").toFile();return object:ContextWrapper(base){override fun getApplicationContext():Context=this;override fun getNoBackupFilesDir():File=root} to root}
 private fun alias(file:File):String {
  val input=java.io.DataInputStream(file.readBytes().drop(32).toByteArray().inputStream())
  fun bytes()=ByteArray(input.readInt()).also(input::readFully)
  fun text()=String(bytes(),Charsets.UTF_8)
  input.readInt();input.readInt();text();assertEquals(1,input.readInt());text();input.readLong();text();text();input.readInt();text();text();text();repeat(input.readInt()){text()};bytes();assertTrue(input.readBoolean());return text()
 }
 fun testProductionBoundLocalImportRealEncryptedReopenAndUnavailableKeyRefusal()=runBlocking{
  val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context));val model=ConnectionScreenModel(owner);var createdAlias:String?=null
  val before=Security.getProviders().map{it.name}
  try{
   val input=File(root,"explicit-key-source").apply{writeText("opaque explicit import bytes")};val screen=model.prepare().ok()
   val selected=done(model,screen,model.selectSource(screen,Location.Local(AbsolutePath(input.absolutePath)),ConnectionImportKind.PRIVATE_KEY).ok()).selection!!
   val acquired=done(model,screen,model.importSource(screen,selected,ConnectionImportConsent(1048577)).ok());assertEquals(ConnectionActionPhase.SUCCEEDED,acquired.phase)
   val retained=model.states.value.getValue(screen).imports.single();assertEquals(input.length().toInt(),retained.size);assertEquals(ImportEvidenceChoice.STRONG_SOURCE,retained.report.evidence);assertNotNull(retained.report.source!!.expected.objectToken)
   val saved=done(model,screen,model.saveMetadata(screen,ConnectionForm(protocol=RemoteProtocol.HTTPS_WEBDAV,host="example.invalid",port="443"),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()).resultingContext!!
   val password="device-only-password-sentinel".toCharArray();val action=model.replaceCredentials(screen,saved,"device-only-account",password,remember=true).ok();password.fill('x');val committed=done(model,screen,action)
   assertEquals(ConnectionActionPhase.SUCCEEDED,committed.phase);val contextId=committed.resultingContext!!;val journal=File(root,"runtime-v1/connections/profiles.bin");val bytes=journal.readBytes();assertFalse(String(bytes,Charsets.ISO_8859_1).contains("device-only-account"));assertFalse(String(bytes,Charsets.ISO_8859_1).contains("device-only-password-sentinel"))
   val keyAlias=alias(journal);createdAlias=keyAlias;assertNull(AndroidKeyStoreKeys().existing(keyAlias).encoded)
   model.close(screen).ok();owner.shutdown().ok();val reopened=owner.open().ok()
   reopened.withServices{val prepared=connections.prepare(contextId);assertTrue(prepared is ConnectionResult.Success);(prepared as ConnectionResult.Success).value.use{assertEquals(contextId,it.context)}}
   // Delete ONLY this case's captured key AFTER durable commit+reopen. This checks actual
   // missing/invalidation behavior, not biometric/hardware revocation or a runtime claim.
   KeyStore.getInstance("AndroidKeyStore").apply{load(null);deleteEntry("filexplorer.connections.$keyAlias")};createdAlias=null
   reopened.withServices{val failed=connections.prepare(contextId);assertEquals(ConnectionCode.KEY_UNAVAILABLE,(failed as ConnectionResult.Failed).code);assertTrue(remotes!!.states.value.isEmpty());assertTrue(files.jobs().ok().isEmpty())}
   assertTrue(bytes.contentEquals(journal.readBytes()));assertEquals(before,Security.getProviders().map{it.name})
  }finally{model.shutdown();owner.shutdown();createdAlias?.let{key->KeyStore.getInstance("AndroidKeyStore").apply{load(null);deleteEntry("filexplorer.connections.$key")}};root.deleteRecursively()}
 }
 fun testNativeSecretFieldsDoNotSaveAutofillOrProvidePersonalizedLearning(){
  instrumentation.runOnMainSync{
   val field=SecretConnectionField(instrumentation.targetContext,16384,true).apply{id=View.generateViewId();setText("temporary-private-entry")}
   assertFalse(field.isSaveEnabled);assertFalse(field.isSaveFromParentEnabled);assertEquals(View.AUTOFILL_TYPE_NONE,field.autofillType);assertNull(field.autofillValue)
   val states=SparseArray<Parcelable>();field.saveHierarchyState(states);assertEquals(0,states.size());field.autofill(AutofillValue.forText("unexpected replacement"));assertEquals("temporary-private-entry",field.text.toString())
   val editor=EditorInfo();assertNotNull(field.onCreateInputConnection(editor));assertTrue(editor.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING!=0)
   assertFalse(editor.getInitialTextBeforeCursor(128,0)?.contains("temporary-private-entry")==true)
   val captured=field.capture();field.clearOwnedView();assertEquals("",field.text.toString());assertEquals("temporary-private-entry",String(captured));captured.fill('\u0000')
  }
 }
 fun testApprovedActivityRecreationRetainsPublicFormWithoutSecretOrSaveReplay()=runBlocking{
  val app=instrumentation.targetContext.applicationContext as FileXplorerApplication
  assertEquals("Requires idle development app; do not replace active user's runtime",RuntimePhase.CLOSED,app.runtime.state.value.phase);assertTrue(app.connectionScreens.states.value.isEmpty())
  var activity:ConnectionsActivity?=null;var handle:ConnectionScreenHandle?=null;var created:ConnectionAccountContext?=null
  try{
   val id=app.connectionScreens.prepare().ok();handle=id;val originalCount=app.connectionScreens.states.value.getValue(id).profiles.size
   app.connectionScreens.setForm(id,ConnectionForm(protocol=RemoteProtocol.HTTPS_WEBDAV,host="native-ui-fixture.invalid",port="443")).ok()
   val intent=ConnectionsActivity.intent(app,id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);assertEquals(setOf(ConnectionsActivity.EXTRA_HANDLE),intent.extras!!.keySet())
   activity=instrumentation.startActivitySync(intent) as ConnectionsActivity;instrumentation.waitForIdleSync()
   instrumentation.runOnMainSync{
    activity!!.window.decorView.findViewWithTag<EditText>("connections_username").setText("never-restored-account")
    activity!!.window.decorView.findViewWithTag<EditText>("connections_password").setText("never-restored-password")
    activity!!.window.decorView.findViewWithTag<Button>("connections_save_metadata").performClick()
   };instrumentation.waitForIdleSync()
   val positive=instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("android:id/button1").single();assertTrue(positive.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
   val saved=withTimeout(15000){app.connectionScreens.states.first{it[id]?.actions?.any{a->a.kind==ConnectionActionKind.SAVE_METADATA&&!a.active}==true}.getValue(id)};created=saved.actions.single{it.kind==ConnectionActionKind.SAVE_METADATA}.resultingContext!!;assertEquals(originalCount+1,saved.profiles.size)
   val actions=saved.actions.map{it.id};val recreation=instrumentation.addMonitor(ConnectionsActivity::class.java.name,null,false)
   instrumentation.runOnMainSync{activity!!.recreate()};activity=instrumentation.waitForMonitorWithTimeout(recreation,5000) as ConnectionsActivity;instrumentation.removeMonitor(recreation);instrumentation.waitForIdleSync()
   instrumentation.runOnMainSync{assertEquals("",activity!!.window.decorView.findViewWithTag<EditText>("connections_username").text.toString());assertEquals("",activity!!.window.decorView.findViewWithTag<EditText>("connections_password").text.toString());assertEquals("native-ui-fixture.invalid",activity!!.window.decorView.findViewWithTag<EditText>("connections_host").text.toString())}
   val after=app.connectionScreens.states.value.getValue(id);assertEquals(actions,after.actions.map{it.id});assertEquals(saved.profiles.size,after.profiles.size);assertTrue(after.routes.isEmpty());assertFalse(after.profiles.single{it.context==created}.remembered)
   val removed=done(app.connectionScreens,id,app.connectionScreens.forgetProfile(id,created!!).ok());assertEquals(ConnectionActionPhase.SUCCEEDED,removed.phase);created=null
  }finally{created?.let{context->handle?.let{screen->done(app.connectionScreens,screen,app.connectionScreens.forgetProfile(screen,context).ok())}};activity?.let{instrumentation.runOnMainSync{it.finish()}};handle?.let{app.connectionScreens.close(it)};app.runtime.shutdown()}
 }
}
