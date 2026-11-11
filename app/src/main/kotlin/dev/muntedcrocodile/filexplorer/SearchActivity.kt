package dev.muntedcrocodile.filexplorer

import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.graphics.Typeface
import android.os.*
import android.text.*
import android.view.*
import android.widget.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.search.*
import dev.muntedcrocodile.filexplorer.ui.*
import kotlinx.coroutines.*

/** Native technical transcription of approved Wrap searchContent plus approved field groups.
 * Only an Application-owned opaque handle crosses Intent/recreation. Typing/rendering never runs IO. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class SearchActivity:Activity(){
 companion object{
  const val EXTRA_HANDLE="filexplorer.search.prepared"
  fun intent(context:Context,handle:SearchScreenHandle)=Intent(context,SearchActivity::class.java).putExtra(EXTRA_HANDLE,handle.value)
 }
 private val model get()=(application as FileXplorerApplication).searchScreens
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO);private val main=Handler(Looper.getMainLooper())
 private var handle:SearchScreenHandle?=null;private var attached=false;private var rendering=true;private var closing=false
 private var inspecting=false;private var state:SearchScreenSnapshot?=null;private var delivery:LatestDelivery<SearchScreenSnapshot>?=null
 private lateinit var title:TextView;private lateinit var note:TextView;private lateinit var status:TextView;private lateinit var start:Button;private lateinit var cancel:Button
 private lateinit var rows:TextRows<RenderedSearchRow>;private val fields=linkedMapOf<String,EditText>()
 private lateinit var dialect:Spinner;private lateinit var unknown:Spinner;private lateinit var synthetic:Spinner;private lateinit var encoding:Spinner
 private lateinit var content:CheckBox;private lateinit var remote:CheckBox;private val types=linkedMapOf<EntryType,CheckBox>()
 private val dialogs=mutableSetOf<AlertDialog>();private val back=android.window.OnBackInvokedCallback{closeScreen()}
 private fun dialog(value:AlertDialog){dialogs+=value;value.setOnDismissListener{dialogs-=value}}
 private fun saveForm(){if(rendering)return;val id=handle?:return
  when(val saved=model.setDraft(id,readForm())){is Outcome.Failed->note.text=saved.failure.message;is Outcome.Success->{}}
 }
 private fun field(group:WrapFlow,key:String,label:String,value:String,max:Int=24):EditText{
  val box=column();box.full(label(label,9.5f,R.color.wrap_muted))
  val edit=EditText(this).apply{
   hint=label;setText(value);textSize=11f;typeface=Typeface.MONOSPACE;setTextColor(color(R.color.wrap_fg));setHintTextColor(color(R.color.wrap_muted));setBackgroundColor(color(R.color.wrap_bg));isSaveEnabled=false;setSingleLine();minWidth=dp(if(max>64)220 else 140);maxWidth=dp(280);contentDescription=label;tag="search_$key"
   filters=arrayOf(InputFilter{_,a,b,dest,c,d->if(dest.length.toLong()-(d-c)+(b-a)>max){if(::note.isInitialized)note.text="Input bound reached; entire insertion rejected";dest.subSequence(c,d)}else null})
   addTextChangedListener(object:TextWatcher{override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int){};override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int){saveForm()};override fun afterTextChanged(s:Editable?){}})
  };fields[key]=edit;box.full(edit);group.addView(box);return edit
 }
 private fun spinner(group:WrapFlow,label:String,values:List<String>,selected:Int):Spinner{
  val box=column();box.full(label(label,9.5f,R.color.wrap_muted));val spinner=Spinner(this).apply{contentDescription=label;isSaveEnabled=false;adapter=ArrayAdapter(this@SearchActivity,android.R.layout.simple_spinner_dropdown_item,values);setSelection(selected)
   onItemSelectedListener=object:AdapterView.OnItemSelectedListener{override fun onNothingSelected(p:AdapterView<*>?){};override fun onItemSelected(p:AdapterView<*>?,v:View?,position:Int,id:Long){saveForm()}}
  };box.full(spinner);group.addView(box);return spinner
 }
 private fun check(group:WrapFlow,label:String,selected:Boolean)=CheckBox(this).apply{text=label;textSize=10f;setTextColor(color(R.color.wrap_muted));isSaveEnabled=false;isChecked=selected;setOnCheckedChangeListener{_,_->saveForm()};group.addView(this)}
 private fun group(parent:LinearLayout,title:String,expanded:Boolean=false):WrapFlow{
  val body=WrapFlow(this).apply{visibility=if(expanded)View.VISIBLE else View.GONE};parent.full(control(title){body.visibility=if(body.visibility==View.VISIBLE)View.GONE else View.VISIBLE});parent.full(body);return body
 }
 override fun onCreate(savedInstanceState:Bundle?){
  super.onCreate(savedInstanceState);theme.applyStyle(R.style.WrapTokens,true)
  handle=runCatching{(savedInstanceState?.getString(EXTRA_HANDLE)?:intent.getStringExtra(EXTRA_HANDLE))?.let(::SearchScreenHandle)}.getOrNull()
  val initial=handle?.let{model.states.value[it]};state=initial;val form=initial?.draft?:SearchFormFields()
  val sheet=column().apply{setBackgroundColor(color(R.color.wrap_panel));setPadding(dp(10),dp(7),dp(10),dp(7))}
  val header=line();title=label("Search",11.5f);header.addView(title,LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f));header.addView(control("✕"){closeScreen()});sheet.full(header)
  val controls=column();val match=group(controls,"Match",true)
  field(match,"query","Query (typing keeps focus and caret)",form.query,8192);dialect=spinner(match,"Filename dialect",SearchDialect.entries.map{when(it){SearchDialect.LITERAL->"Literal substring";SearchDialect.GLOB->"Whole-name glob";SearchDialect.REGEX->"Whole-name RE2 regex"}},form.dialect.ordinal)
  val filters=group(controls,"Filters")
  EntryType.entries.forEach{type->types[type]=check(filters,type.name,form.types?.contains(type)?:false)}
  filters.addView(label("No type checked = all types. Raw metadata only.",9.5f,R.color.wrap_muted))
  field(filters,"minimumBytes","Minimum bytes (blank = none)",form.minimumBytes);field(filters,"maximumBytes","Maximum bytes",form.maximumBytes)
  field(filters,"modifiedFrom","Mtime from ISO8601 instant",form.modifiedFrom,64);field(filters,"modifiedThrough","Mtime through ISO8601 instant",form.modifiedThrough,64)
  field(filters,"ownerId","Numeric owner ID",form.ownerId);field(filters,"groupId","Numeric group ID",form.groupId)
  unknown=spinner(filters,"Unknown filter values",UnknownFilter.entries.map{it.name},form.unknown.ordinal);synthetic=spinner(filters,"Synthetic metadata",SyntheticFilter.entries.map{it.name},form.synthetic.ordinal)
  val contentGroup=group(controls,"Content")
  content=check(contentGroup,"Opt in to literal text-content reads",form.contentEnabled);field(contentGroup,"contentLiteral","Literal content (not regex)",form.contentLiteral,8192)
  encoding=spinner(contentGroup,"Content decoding",ContentEncoding.entries.map{it.name},form.encoding.ordinal)
  field(contentGroup,"perFileBytes","Per-file observed content bytes",form.perFileBytes);field(contentGroup,"totalBytes","Total observed content bytes",form.totalBytes)
  remote=check(contentGroup,"Permit remote/provider content cost",form.allowRemoteProvider);field(contentGroup,"remoteBytes","Remote/provider content-byte cap",form.remoteBytes)
  val bounds=group(controls,"Bounds")
  listOf(Triple("depth","Maximum directory depth",form.depth),Triple("items","Visited items",form.items),Triple("results","Service matches",form.results),Triple("directories","Directories",form.directories),Triple("pending","Pending directories",form.pending),Triple("addressUnits","Tracked address units",form.addressUnits),Triple("rawNameUnits","Raw name units",form.rawNameUnits),Triple("contentFiles","Content files",form.contentFiles),Triple("retainedRows","Retained UI rows (1–4096)",form.retainedRows),Triple("retainedUnits","Retained UI logical units",form.retainedUnits)).forEach{field(bounds,it.first,it.second,it.third)}
  val scroll=ScrollView(this).apply{fill(controls)};sheet.full(scroll,dp(230))
  note=label("Live recursive filename search from the exact chosen observation. Links are not followed; archives are not opened. Content is opt-in. Byte caps measure observed content incl BOM/probe, not wire/billing or listing/metadata RPCs. Weak content evidence stays incomplete. No atomic tree snapshot.",9.5f,R.color.wrap_muted).apply{tag="search_note"};sheet.full(note)
  val actions=WrapFlow(this);start=control("Start explicitly"){startRun()}.apply{tag="search_start"};cancel=control("Cancel and join"){state?.run?.let{r->scope.launch{model.cancel(r.id)}}}.apply{tag="search_cancel"};actions.addView(start);actions.addView(cancel);sheet.full(actions)
  status=label("Prepared only; no search has run",10f,R.color.wrap_muted).apply{tag="search_status"};sheet.full(status)
  rows=TextRows(this,{it.observation.description()},{row->inspect(row)});sheet.weight(ListView(this).apply{adapter=rows;tag="search_results";dividerHeight=dp(1)})
  sheet.setOnApplyWindowInsetsListener{v,insets->val bars=insets.getInsets(WindowInsets.Type.systemBars()or WindowInsets.Type.displayCutout()or WindowInsets.Type.ime());v.setPadding(dp(10)+bars.left,dp(7)+bars.top,dp(10)+bars.right,dp(7)+bars.bottom);insets};setContentView(sheet);sheet.requestApplyInsets()
  onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,back)
  rendering=false
  if(initial==null){note.text="Prepared search unavailable. Return and select the root explicitly; Intent carries no path/evidence and no search is replayed.";start.isEnabled=false;cancel.isEnabled=false}else render(initial)
 }
 private fun ScrollView.fill(view:View){addView(view,ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT))}
 private fun readForm():SearchFormFields{
  fun text(key:String)=fields.getValue(key).text.toString()
  return SearchFormFields(query=text("query"),dialect=SearchDialect.entries[dialect.selectedItemPosition.coerceAtLeast(0)],types=types.filterValues{it.isChecked}.keys.toSet().takeIf{it.isNotEmpty()},minimumBytes=text("minimumBytes"),maximumBytes=text("maximumBytes"),modifiedFrom=text("modifiedFrom"),modifiedThrough=text("modifiedThrough"),ownerId=text("ownerId"),groupId=text("groupId"),unknown=UnknownFilter.entries[unknown.selectedItemPosition.coerceAtLeast(0)],synthetic=SyntheticFilter.entries[synthetic.selectedItemPosition.coerceAtLeast(0)],contentEnabled=content.isChecked,contentLiteral=text("contentLiteral"),encoding=ContentEncoding.entries[encoding.selectedItemPosition.coerceAtLeast(0)],perFileBytes=text("perFileBytes"),totalBytes=text("totalBytes"),allowRemoteProvider=remote.isChecked,remoteBytes=text("remoteBytes"),depth=text("depth"),items=text("items"),results=text("results"),directories=text("directories"),pending=text("pending"),addressUnits=text("addressUnits"),rawNameUnits=text("rawNameUnits"),contentFiles=text("contentFiles"),retainedRows=text("retainedRows"),retainedUnits=text("retainedUnits"))
 }
 private fun startRun(){
  if(dialogs.isNotEmpty())return
  val id=handle?:return;val current=model.states.value[id]?:return
  if(current.run?.active==true){note.text="Cancel and join the current run before a new query";return}
  val frozen=readForm();val options=try{frozen.options()}catch(_:Exception){note.text="Invalid query/filter/bounds. Use raw nonnegative bytes and ISO8601 instants.";return}
  model.setDraft(id,frozen);val previous=current.run?.id
  fun launch(){scope.launch{when(val result=model.start(id,options,previous)){is Outcome.Failed->main.post{if(!isDestroyed)note.text=result.failure.message};is Outcome.Success->{}}}}
  val disclosure=buildString{if(previous!=null)append("Replace the exact previous retained observations? No previous IO is resumed.\n");options.content?.let{append("Read literal content with per-file cap ${it.maxBytesPerFile}, total ${it.maxTotalBytes} observed bytes (BOM/probe included). ");append(when(val p=it.permission){ContentPermission.LocalOnly->"Remote/provider content refused.";is ContentPermission.AllowRemoteCost->"Explicit remote/provider cap ${p.maxObservedBytes}."});append(" These caps do not bound wire/billing or listing/metadata requests.\n")};append("This starts a new live traversal from the ORIGINAL root observation; changed roots refuse. No observed-path/save/job policy is selected.")}
  AlertDialog.Builder(this).setTitle("Start this frozen search?").setMessage(disclosure).setNegativeButton("Keep prepared",null).setPositiveButton("Start"){_,_->launch()}.show().also(::dialog)
 }
 private fun render(next:SearchScreenSnapshot){
  state=next;title.text="Search · ${displayIdentity(next.root.location)}";val run=next.run
  status.text=run?.description()?:"Prepared only; no search has run";start.isEnabled=run?.active!=true&&!closing;cancel.isEnabled=run?.active==true&&!closing
  // Actual adapter submission on Main precedes acknowledgement. StateFlow/LatestDelivery only
  // conflate snapshots; every ordered Match/Incomplete remains in this bounded observation list.
  rows.update(run?.let{actual->actual.observations.map{RenderedSearchRow(actual.id,it)}}?:emptyList());run?.let{model.acknowledge(it.id,it.sequence)}
 }
 private fun inspect(rendered:RenderedSearchRow){
  if(dialogs.isNotEmpty()||inspecting)return
  if(state?.run?.id!=rendered.run){note.text="Displayed result belongs to an earlier run; no replacement inspected";return}
  val row=rendered.observation
  if(row is SearchObservation.Issue){AlertDialog.Builder(this).setTitle("Incomplete observation").setMessage(row.description()).setPositiveButton("Close",null).show().also(::dialog);return}
  val ordinal=row.ordinal;val actualRun=rendered.run;inspecting=true
  scope.launch{val result=model.inspectResult(actualRun,ordinal);main.post{inspecting=false;if(attached&&!isDestroyed&&!isFinishing){
   val message=when(result){is Outcome.Failed->"${result.failure.code}: ${visible(result.failure.message)}";is Outcome.Success->row.description()+"\n"+ListingField.entries.joinToString("\n"){"${it.name}: ${fieldText(result.value,it,ViewSettings())}"}+"\nOriginal location/type/evidence observations match now. Weak observations do not prove immutable identity. This does not authorize a later open or operation."}
   AlertDialog.Builder(this@SearchActivity).setTitle("Inspect exact result").setMessage(message).setPositiveButton("Close",null).show().also(::dialog)
  }}}
 }
 override fun onStart(){super.onStart();val id=handle?:return;if(model.states.value[id]==null)return
  if(!attached){when(model.attach(id)){is Outcome.Success->attached=true;is Outcome.Failed->return}}
  delivery=LatestDelivery({action->main.post{action()}},{next->if(attached&&!isDestroyed&&!isFinishing)render(next)})
  val target=delivery!!;scope.launch{model.states.collect{it[id]?.let(target::offer)}}.also{collector=it}
 }
 private var collector:Job?=null
 override fun onStop(){delivery?.close();delivery=null;collector?.cancel();collector=null;if(attached){handle?.let(model::detach);attached=false};super.onStop()}
 override fun onSaveInstanceState(outState:Bundle){handle?.let{outState.putString(EXTRA_HANDLE,it.value)};super.onSaveInstanceState(outState)}
 private fun closeScreen(){if(closing)return;closing=true;val id=handle;if(id==null){finish();return};scope.launch{model.close(id);main.post{finish()}}}
 override fun onDestroy(){delivery?.close();collector?.cancel();if(attached){handle?.let(model::detach);attached=false};dialogs.toList().forEach{it.dismiss()};onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back);scope.cancel();super.onDestroy()}
}
