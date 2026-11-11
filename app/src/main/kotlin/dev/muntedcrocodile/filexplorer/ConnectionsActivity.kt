package dev.muntedcrocodile.filexplorer

import android.app.*
import android.content.*
import android.graphics.Typeface
import android.os.*
import android.text.*
import android.view.*
import android.widget.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.ui.*
import kotlinx.coroutines.*

/** Approved native Wrap fields/rows/dialog transcription. Parent owns manifest/entry/root hook.
 * Intent carries one Application-owned screen UUID; never credentials, byte handles or paths. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class ConnectionsActivity:Activity(){
 companion object{
  const val EXTRA_HANDLE="filexplorer.connections.prepared";private const val PICK_KEY=81;private const val PICK_CA=82
  fun intent(context:Context,handle:ConnectionScreenHandle)=Intent(context,ConnectionsActivity::class.java).putExtra(EXTRA_HANDLE,handle.value)
 }
 private val model get()=(application as FileXplorerApplication).connectionScreens
 private val io=CoroutineScope(SupervisorJob()+Dispatchers.IO);private val main=Handler(Looper.getMainLooper())
 private var handle:ConnectionScreenHandle?=null;private var state:ConnectionScreenSnapshot?=null;private var rendering=true;private var closing=false;private var attached=false
 private var collector:Job?=null;private var delivery:LatestDelivery<ConnectionScreenSnapshot>?=null
 private val fields=linkedMapOf<String,EditText>();private val dialogs=mutableSetOf<AlertDialog>()
 private lateinit var protocol:Spinner;private lateinit var auth:Spinner;private lateinit var ca:Spinner;private lateinit var evidence:Spinner
 private lateinit var username:SecretConnectionField;private lateinit var password:SecretConnectionField;private lateinit var domain:SecretConnectionField;private lateinit var phrase:SecretConnectionField
 private lateinit var remember:CheckBox;private lateinit var notice:TextView;private lateinit var status:TextView;private lateinit var save:Button;private lateinit var secrets:Button
 private lateinit var rows:TextRows<NativeConnectionRow>
 private val back=android.window.OnBackInvokedCallback{closeScreen()}
 private fun track(dialog:AlertDialog,close:()->Unit={}){dialogs+=dialog;dialog.setOnDismissListener{dialogs-=dialog;close()}}
 private fun confirm(title:String,message:String,positive:String="Confirm",release:()->Unit={},action:()->Unit){
  if(dialogs.isNotEmpty()){release();return}
  AlertDialog.Builder(this).setTitle(title).setMessage(message).setNegativeButton("Cancel",null).setPositiveButton(positive){_,_->action()}.show().also{track(it,release)}
 }
 private fun queued(outcome:Outcome<ConnectionActionHandle>){when(outcome){is Outcome.Failed->notice.text="${outcome.failure.code}: ${outcome.failure.message}";is Outcome.Success->{handle?.let{model.states.value[it]?.let(::render)}}}}
 private fun statusResult(outcome:Outcome<Unit>,success:String){when(outcome){is Outcome.Failed->notice.text="${outcome.failure.code}: ${outcome.failure.message}";is Outcome.Success->notice.text=success}}
 private fun saveForm(){if(rendering)return;val h=handle?:return;when(val result=model.setForm(h,form())){is Outcome.Failed->notice.text=result.failure.message;is Outcome.Success->{}}}
 private fun field(group:WrapFlow,key:String,label:String,value:String,max:Int=253,multi:Boolean=false):EditText{
  val box=column();box.full(label(label,9.5f,R.color.wrap_muted));val edit=EditText(this).apply{
   hint=label;setText(value);isSaveEnabled=false;textSize=10.5f;typeface=Typeface.MONOSPACE;setTextColor(color(R.color.wrap_fg));setHintTextColor(color(R.color.wrap_muted));setBackgroundColor(color(R.color.wrap_bg));minWidth=dp(170);maxWidth=dp(280);contentDescription=label;tag="connections_$key"
   if(multi){minLines=2;maxLines=5}else setSingleLine()
   filters=arrayOf(InputFilter{_,a,b,dest,c,d->if(dest.length.toLong()-(d-c)+(b-a)>max){if(::notice.isInitialized)notice.text="Public form bound reached; insertion rejected";dest.subSequence(c,d)}else null})
   addTextChangedListener(object:TextWatcher{override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int){};override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int){saveForm()};override fun afterTextChanged(s:Editable?){}})
  };fields[key]=edit;box.full(edit);group.addView(box);return edit
 }
 private fun secret(group:WrapFlow,label:String,masked:Boolean,bound:Int)=SecretConnectionField(this,bound,masked).apply{
  hint=label;contentDescription=label;textSize=10.5f;typeface=Typeface.MONOSPACE;setTextColor(color(R.color.wrap_fg));setHintTextColor(color(R.color.wrap_muted));setBackgroundColor(color(R.color.wrap_bg));minWidth=dp(170);maxWidth=dp(280);blocked={notice.text="Credential field bound reached; insertion rejected"};group.addView(this)
 }
 private fun spinner(group:WrapFlow,label:String,values:List<String>,selected:Int)=Spinner(this).apply{
  contentDescription=label;isSaveEnabled=false;adapter=ArrayAdapter(this@ConnectionsActivity,android.R.layout.simple_spinner_dropdown_item,values);setSelection(selected)
  onItemSelectedListener=object:AdapterView.OnItemSelectedListener{override fun onNothingSelected(p:AdapterView<*>?){};override fun onItemSelected(p:AdapterView<*>?,v:View?,position:Int,id:Long){saveForm()}};group.addView(this)
 }
 private fun group(parent:LinearLayout,title:String,expanded:Boolean=false):WrapFlow{
  val body=WrapFlow(this).apply{visibility=if(expanded)View.VISIBLE else View.GONE};parent.full(control(title){body.visibility=if(body.visibility==View.VISIBLE)View.GONE else View.VISIBLE});parent.full(body);return body
 }
 override fun onCreate(savedInstanceState:Bundle?){
  super.onCreate(savedInstanceState);theme.applyStyle(R.style.WrapTokens,true);window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
  handle=runCatching{(savedInstanceState?.getString(EXTRA_HANDLE)?:intent.getStringExtra(EXTRA_HANDLE))?.let(::ConnectionScreenHandle)}.getOrNull();val initial=handle?.let{model.states.value[it]};val draft=initial?.form?:ConnectionForm();state=initial
  val sheet=column().apply{setBackgroundColor(color(R.color.wrap_panel));setPadding(dp(10),dp(7),dp(10),dp(7))}
  val header=line();header.addView(label("Connections",11.5f),LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f));header.addView(control("✕"){closeScreen()});sheet.full(header)
  val controls=column();val endpoint=group(controls,"Endpoint",true)
  protocol=spinner(endpoint,"Protocol",RemoteProtocol.entries.map{it.name},draft.protocol.ordinal)
  field(endpoint,"host","Host (no credentials)",draft.host);field(endpoint,"port","TCP port",draft.port,5);field(endpoint,"share","SMB exact share",draft.share,255);field(endpoint,"root","DAV escaped collection root; otherwise /",draft.root,16384)
  endpoint.addView(control("New metadata form"){loadForm(ConnectionForm())})
  save=control("Save metadata / approved trust…"){saveMetadata()}.apply{tag="connections_save_metadata"};endpoint.addView(save)
  val authentication=group(controls,"Auth")
  auth=spinner(authentication,"SFTP authentication",Authentication.entries.map{it.name},draft.authentication.ordinal)
  username=secret(authentication,"Account name (not saved in metadata)",false,1024).apply{tag="connections_username"};password=secret(authentication,"Password",true,16384).apply{tag="connections_password"}
  domain=secret(authentication,"SMB domain",false,1024).apply{tag="connections_domain"};phrase=secret(authentication,"Encrypted key passphrase",true,16384).apply{tag="connections_passphrase"}
  remember=CheckBox(this).apply{text="Opt in: save this replacement encrypted in AndroidKeyStore";textSize=10f;setTextColor(color(R.color.wrap_muted));isChecked=false;isSaveEnabled=false};authentication.addView(remember)
  secrets=control("Replace credentials…"){replaceCredentials()}.apply{tag="connections_replace_credentials"};authentication.addView(secrets)
  authentication.addView(control("Forget credentials…"){selected()?.let{p->confirm("Forget this revision's credentials?","This revokes future credential supplier acquisitions. Already acquired copies/live clients remain original until disconnected; this is not secure heap/key-alias erasure."){handle?.let{queued(model.forgetCredentials(it,p))}}}})
  authentication.addView(control("Rotate saved encryption key…"){selected()?.let{p->confirm("Rotate remembered ciphertext?","Requires the current saved key. Commit uses a fresh key/IV; no plaintext fallback. Retired/orphan key alias collection remains unfinished."){handle?.let{queued(model.rotate(it,p))}}}})
  val trust=group(controls,"Trust")
  field(trust,"pins","Approved out-of-band SSH public pins (one per line)",draft.sshPins,524288,true)
  ca=spinner(trust,"HTTPS trust",listOf("Normal platform TLS","Keep saved private CA","Use selected imported private CA"),draft.caChoice.ordinal)
  trust.addView(label("No TOFU/server-key discovery. Private CA remains profile-scoped; hostname validation stays enabled.",9.5f,R.color.wrap_muted))
  val imports=group(controls,"Key / CA input")
  imports.addView(control("Choose private key source…"){pick(ConnectionImportKind.PRIVATE_KEY)});imports.addView(control("Choose public CA source…"){pick(ConnectionImportKind.PRIVATE_CA)})
  field(imports,"import_cap","Observed source byte cap incl optional +1 probe",draft.importMaximumBytes,20)
  evidence=spinner(imports,"Import evidence choice",listOf("Strong original evidence (default)","Explicit OBSERVED_IMPORT readonly risk"),draft.importEvidence.ordinal)
  imports.addView(control("Read selected source with this cap…"){acquireSource()})
  imports.addView(label("Key payload ≤1MiB; CA ≤64KiB. Exactly exhausted cap is partial/limit, not EOF. Selection alone reads no content. SFTP/SMB strict reads may refuse even after successful browsing.",9.5f,R.color.wrap_muted))
  val actions=WrapFlow(this);actions.addView(control("Refresh saved metadata"){handle?.let{queued(model.refresh(it))}})
  actions.addView(control("Connect selected revision…"){selected()?.let{connect(it)}})
  actions.addView(control("Forget profile…"){selected()?.let{p->confirm("Forget this exact saved revision?","This removes saved profile/credentials and revokes future suppliers. Existing leased clients/partial outcomes are not erased or rebound. Disconnect owned routes separately."){handle?.let{queued(model.forgetProfile(it,p))}}}});controls.full(actions)
  sheet.full(ScrollView(this).apply{addView(controls)},dp(250))
  notice=label("Preparation is not connection. Connect performs actual authentication/trust and a root check. Active routes may use a fresh transport per file operation; browsing proves no shell/PTY or write guarantee. Secrets default to memory only; no automatic reconnect/replay.",9.5f,R.color.wrap_muted).apply{tag="connections_notice"};sheet.full(notice)
  status=label(size=10f,tone=R.color.wrap_muted).apply{tag="connections_status"};sheet.full(status)
  rows=TextRows(this,{it.description()},{activate(it)});sheet.weight(ListView(this).apply{adapter=rows;tag="connections_rows";dividerHeight=dp(1)})
  sheet.setOnApplyWindowInsetsListener{v,insets->val bars=insets.getInsets(WindowInsets.Type.systemBars()or WindowInsets.Type.displayCutout()or WindowInsets.Type.ime());v.setPadding(dp(10)+bars.left,dp(7)+bars.top,dp(10)+bars.right,dp(7)+bars.bottom);insets};setContentView(sheet);sheet.requestApplyInsets()
  onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,back);rendering=false
  if(initial==null){notice.text="Prepared screen unavailable. Return and open explicitly; no Intent path, profile or connection is replayed.";save.isEnabled=false;secrets.isEnabled=false}else render(initial)
 }
 private fun selected():ConnectionAccountContext? {val target=form().context;if(target==null)notice.text="Select an actual saved row first. Metadata and credentials are separate revision-checked actions.";return target}
 private fun form():ConnectionForm{
  fun text(key:String)=fields.getValue(key).text.toString()
  val previous=handle?.let{model.states.value[it]?.form}?:ConnectionForm()
  return previous.copy(protocol=RemoteProtocol.entries[protocol.selectedItemPosition.coerceAtLeast(0)],host=text("host"),port=text("port"),share=text("share"),root=text("root"),authentication=Authentication.entries[auth.selectedItemPosition.coerceAtLeast(0)],sshPins=text("pins"),caChoice=NativeCaChoice.entries[ca.selectedItemPosition.coerceAtLeast(0)],importMaximumBytes=text("import_cap"),importEvidence=ImportEvidenceChoice.entries[evidence.selectedItemPosition.coerceAtLeast(0)])
 }
 private fun loadForm(next:ConnectionForm){
  val h=handle?:return;model.setForm(h,next);rendering=true
  try{protocol.setSelection(next.protocol.ordinal);auth.setSelection(next.authentication.ordinal);ca.setSelection(next.caChoice.ordinal);evidence.setSelection(next.importEvidence.ordinal);mapOf("host" to next.host,"port" to next.port,"share" to next.share,"root" to next.root,"pins" to next.sshPins,"import_cap" to next.importMaximumBytes).forEach{(key,value)->fields.getValue(key).setText(value)}}finally{rendering=false}
  clearSecrets();notice.text="Loaded public metadata only. Credential fields are empty; no network, secret retrieval or implicit trust approval."
 }
 private fun caFingerprints(form:ConnectionForm):String=when(form.caChoice){
  NativeCaChoice.PLATFORM->"normal platform TLS"
  NativeCaChoice.KEEP_SAVED->state?.profiles?.singleOrNull{it.context==form.context}?.publicCaFingerprints?.joinToString()?:"saved CA unavailable; save will refuse"
  NativeCaChoice.IMPORTED->state?.imports?.singleOrNull{it.id==form.ca}?.report?.publicCaFingerprints?.joinToString()?:"owned CA unavailable; save will refuse"
 }
 private fun saveMetadata(){
  val h=handle?:return;val frozen=form();model.setForm(h,frozen)
  confirm("Approve this frozen endpoint/trust?","${frozen.protocol} · host ${visible(frozen.host)} · port ${visible(frozen.port)}\nShare ${visible(frozen.share)} · root ${visible(frozen.root)}\nAuth ${frozen.authentication} · TLS ${frozen.caChoice}\nApproved public SSH pins:\n${visible(frozen.sshPins).ifEmpty{"none"}}\nCA certificate fingerprints: ${caFingerprints(frozen)}\n${if(frozen.context==null)"Create metadata only, with no credentials or connection."else"Replace exactly saved revision ${frozen.context.revision}. This advances context/revokes future old suppliers; existing leased clients stay original."}\nNo key/CA is accepted from a server. Explicit approval does not connect or change job/save policy."){
   queued(model.saveMetadata(h,frozen,TrustApproval.EXPLICIT_CALLER_APPROVAL))
  }
 }
 private class Captured(var user:String,val pass:CharArray,var domain:String,val phrase:CharArray):AutoCloseable{override fun close(){pass.fill('\u0000');phrase.fill('\u0000');user="";domain=""};override fun toString()="Captured([redacted])"}
 private fun replaceCredentials(){
  val h=handle?:return;val target=selected()?:return;val frozen=form()
  var account:CharArray?=null;var realm:CharArray?=null;var pass:CharArray?=null;var passphrase:CharArray?=null
  val captured=try{account=username.capture();realm=domain.capture();pass=password.capture();passphrase=phrase.capture();Captured(String(account),pass,String(realm),passphrase)}catch(_:Exception){pass?.fill('\u0000');passphrase?.fill('\u0000');notice.text="Credential input unavailable or exceeds bounds";return}finally{account?.fill('\u0000');realm?.fill('\u0000')}
  val remembering=remember.isChecked;clearSecrets()
  confirm("Replace this exact revision's credentials?","Revision ${target.revision}. ${if(remembering)"Explicit encrypted saving uses AndroidKeyStore; key-unavailable errors have no plaintext fallback."else"Memory only. Any previous remembered ciphertext is replaced, not retained as a fallback."}\nKey bytes: ${if(frozen.credentialKey==null)"none selected"else"exact owned imported key"}. Already acquired copies cannot be revoked. Saving credentials does not connect.",release={captured.close()}){
   queued(model.replaceCredentials(h,target,captured.user,captured.pass,captured.domain,frozen.credentialKey,captured.phrase.takeIf{it.isNotEmpty()},remembering))
  }
 }
 private fun connect(context:ConnectionAccountContext){val h=handle?:return;confirm("Connect this exact saved revision?","Revision ${context.revision}. This starts real authentication and approved trust checks, then inspects the root. No background reconnect/discovery, implicit TOFU, shell access or weaker operation choice.","Connect"){queued(model.connect(h,context))}}
 private fun pick(kind:ConnectionImportKind){
  if(handle?.let{model.states.value[it]?.runtimeAvailable}!=true){notice.text="Original runtime unavailable; prepare a fresh screen explicitly";return}
  startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply{type="*/*";addCategory(Intent.CATEGORY_OPENABLE);addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)},if(kind==ConnectionImportKind.PRIVATE_KEY)PICK_KEY else PICK_CA)
 }
 override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?){super.onActivityResult(requestCode,resultCode,data);if(resultCode!=RESULT_OK||requestCode !in setOf(PICK_KEY,PICK_CA))return
  val h=handle?:return;if(model.states.value[h]==null)return;val uri=data?.data?.toString()?:return;val flags=data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);val kind=if(requestCode==PICK_KEY)ConnectionImportKind.PRIVATE_KEY else ConnectionImportKind.PRIVATE_CA
  io.launch{when(val granted=(application as FileXplorerApplication).access.acceptPickerResult(uri,flags)){is Outcome.Failed->main.post{if(attached&&!isDestroyed)notice.text="${granted.failure.code}: explicit document grant unavailable"};is Outcome.Success->{val selected=model.selectSource(h,granted.value,kind);main.post{if(attached&&!isDestroyed)queued(selected)}}}}
 }
 private fun acquireSource(){
  val h=handle?:return;val frozen=form();model.setForm(h,frozen);val selected=state?.selections?.singleOrNull{it.id==frozen.selectedSource}?:run{notice.text="Tap the exact selected-source row first; picking/metadata selection never reads content automatically.";return}
  val count=frozen.importMaximumBytes.toLongOrNull();if(count==null||count !in 0..selected.kind.maximumPayloadBytes.toLong()+1){notice.text="Invalid observed-byte cap for this source kind";return};val consent=ConnectionImportConsent(count)
  confirm("Read this frozen source?","${displayIdentity(selected.source.location)}\n${selected.kind} · ${frozen.importEvidence} · observed-content cap $count. Payload max ${selected.kind.maximumPayloadBytes}; any +1 probe is included. Exactly exhausted cap is not EOF; metadata/provider/RPC/network overhead is outside this content cap. Weak OBSERVED_IMPORT checks available facts readonly and does not prove immutable identity; it never drops failed tokens or overrides unsupported reads. No automatic archive extraction.","Read bounded source"){
   queued(model.importSource(h,selected.id,consent,frozen.importEvidence))
  }
 }
 private fun activate(row:NativeConnectionRow){
  if(dialogs.isNotEmpty())return;val h=handle?:return
  when(row){
   is NativeConnectionRow.Profile->{val p=row.value;loadForm(ConnectionForm(context=p.context,protocol=p.protocol,host=p.host,port=p.port.toString(),share=p.share.orEmpty(),root=p.root,authentication=p.authentication,sshPins=p.sshPins.joinToString("\n"),caChoice=if(row.value.hasPrivateCa)NativeCaChoice.KEEP_SAVED else NativeCaChoice.PLATFORM))}
   is NativeConnectionRow.Route->{val frozen=row.value;val choices=if(frozen.phase==dev.muntedcrocodile.filexplorer.runtime.RemoteRoutePhase.ACTIVE)arrayOf("Open exact root in explorer","Inspect exact root now","Disconnect owned route","Retained details")else arrayOf("Disconnect owned route","Retained details")
    AlertDialog.Builder(this).setTitle("Exact owned route ${frozen.phase}").setItems(choices){_,index->when(choices[index]){"Open exact root in explorer"->queued(model.openRoot(h,frozen.handle));"Inspect exact root now"->queued(model.inspectRoot(h,frozen.handle));"Disconnect owned route"->queued(model.disconnect(h,frozen.handle));else->main.post{AlertDialog.Builder(this).setTitle("Retained route facts").setMessage(row.description()+"\n"+frozen.attempts.joinToString("\n"){"${it.verb}: ${it.phase}; actual address ${it.actual?.let(::displayIdentity)?:"unknown; inspect/reconcile requested parent"}"}+"\nClosing transports never deletes partials or proves publication durability/shell mapping.").setPositiveButton("Close",null).show().also(::track)}}}.show().also(::track)
   }
   is NativeConnectionRow.Action->{val action=row.value;if(action.active){confirm("Cancel and join this actual action?","A synchronous commit or remote effect may already have happened. Cancellation does not mean rollback; inspect its actual result and owned resources."){statusResult(model.requestCancelAction(h,action.id),"Cancellation requested; actual completion remains authoritative");model.states.value[h]?.let(::render)}}else{
    val detail=action.inspectedRoot?.let{entry->"\n${displayIdentity(entry.location)}\n"+ListingField.entries.joinToString("\n"){"$it: ${fieldText(entry,it,ViewSettings())}"}}.orEmpty()
    AlertDialog.Builder(this).setTitle("Actual action outcome").setMessage(row.description()+detail+(action.openedTab?.let{"\nActual explorer tab ${it.value}; no shell capability is implied."}?:"")+if(action.phase==ConnectionActionPhase.NEEDS_ATTENTION)"\nPrivate state/outcomes remain retained. Do not repeat the effect until the committed revision is reconciled. This screen cannot reset/quarantine pending private state."else "").apply{if(action.openedTab!=null)setNeutralButton("Explorer"){_,_->finish()}}.setPositiveButton("Close",null).show().also(::track)
   }}
   is NativeConnectionRow.Imported->{val imported=row.value;AlertDialog.Builder(this).setTitle("Exact owned ${imported.report.kind}").setItems(arrayOf("Select for next explicit action","Release owned bytes")){_,which->if(which==0){val next=form();loadForm(if(imported.report.kind==ConnectionImportKind.PRIVATE_KEY)next.copy(credentialKey=imported.id)else next.copy(caChoice=NativeCaChoice.IMPORTED,ca=imported.id));notice.text="Owned bytes selected only; no credential/trust save occurred."}else{statusResult(model.releaseImport(h,imported.id),"This owner released. Already copied action/store credentials are not revoked.")}}.show().also(::track)}
   is NativeConnectionRow.Source->{val source=row.value;AlertDialog.Builder(this).setTitle("Exact selected source").setItems(arrayOf("Select for explicit bounded read","Release selection")){_,which->if(which==0){loadForm(form().copy(selectedSource=source.id,importMaximumBytes=(source.kind.maximumPayloadBytes.toLong()+1).toString(),importEvidence=ImportEvidenceChoice.STRONG_SOURCE));notice.text="Source selected. Explicit read/cost/evidence confirmation is still required."}else statusResult(model.releaseSelection(h,source.id),"Original selection released; any already admitted read requires its own cancellation")}.show().also(::track)}
  }
 }
 private fun render(next:ConnectionScreenSnapshot){
  state=next;val active=next.actions.count{it.active};status.text="${if(next.runtimeAvailable)"Original runtime"else"Runtime unavailable"} · saved ${next.profiles.size} · routes ${next.routes.size} · actions $active · owned imports ${next.imports.size}\nForm target ${next.form.context?.let{"revision ${it.revision}"}?:"NEW metadata"}; select an actual saved row after each committed revision."
  next.failure?.let{notice.text="${it.code}: ${it.message}"};save.isEnabled=next.runtimeAvailable&&active==0&&!closing;secrets.isEnabled=next.runtimeAvailable&&active==0&&next.form.context!=null&&!closing
  rows.update(next.profiles.map{NativeConnectionRow.Profile(it)}+next.routes.values.map{NativeConnectionRow.Route(it)}+next.imports.map{NativeConnectionRow.Imported(it)}+next.selections.map{NativeConnectionRow.Source(it)}+next.actions.asReversed().map{NativeConnectionRow.Action(it)})
 }
 private fun clearSecrets(){if(::username.isInitialized){username.clearOwnedView();password.clearOwnedView();domain.clearOwnedView();phrase.clearOwnedView();remember.isChecked=false}}
 override fun onStart(){super.onStart();attached=true;val h=handle?:return;delivery=LatestDelivery({action->main.post{action()}},{next->if(attached&&!isDestroyed&&!isFinishing)render(next)});val target=delivery!!;collector=io.launch{model.states.collect{it[h]?.let(target::offer)}}}
 override fun onStop(){attached=false;delivery?.close();delivery=null;collector?.cancel();collector=null;dialogs.toList().forEach{it.dismiss()};clearSecrets();super.onStop()}
 override fun onSaveInstanceState(outState:Bundle){handle?.let{outState.putString(EXTRA_HANDLE,it.value)};super.onSaveInstanceState(outState)}
 private fun closeScreen(){if(closing)return;val h=handle;if(h==null){finish();return};confirm("Close this screen?","Queued actions are cancelled/joined and owned imported buffers cleared. Already active routes remain Application-owned until explicit Disconnect/runtime shutdown; saved credentials are not forgotten.","Close screen"){closing=true;clearSecrets();io.launch{model.close(h);main.post{finish()}}}}
 override fun onDestroy(){delivery?.close();collector?.cancel();dialogs.toList().forEach{it.dismiss()};clearSecrets();onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back);io.cancel();super.onDestroy()}
}
