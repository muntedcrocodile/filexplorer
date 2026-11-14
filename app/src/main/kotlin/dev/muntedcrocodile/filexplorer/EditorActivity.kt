package dev.muntedcrocodile.filexplorer

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.*
import android.view.*
import android.widget.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.ui.*
import kotlinx.coroutines.*

/** Technical transcription of approved Wrap editor sheet: header, wrapping tools, warning,
 * native code/gutter body, encoding/newline/status/save footer. No new visual system. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class EditorActivity:Activity(){
 companion object{
  const val EXTRA_HANDLE="filexplorer.editor.prepared"
  fun intent(context:Context,handle:EditorDocumentHandle)=Intent(context,EditorActivity::class.java).putExtra(EXTRA_HANDLE,handle.value)
 }
 private val model get()=(application as FileXplorerApplication).editorScreens
 private val io=CoroutineScope(SupervisorJob()+Dispatchers.IO);private val main=Handler(Looper.getMainLooper())
 private var handle:EditorDocumentHandle?=null;private var state:EditorDocumentState?=null;private var rendering=false
 private lateinit var title:TextView;private lateinit var warning:TextView;private lateinit var status:TextView;private lateinit var buffer:NativeEditorBuffer
 private lateinit var find:EditText;private lateinit var replacement:EditText;private lateinit var lineNumber:EditText;private lateinit var regex:CheckBox
 private lateinit var recovery:WrapFlow;private lateinit var retryPending:Button;private lateinit var discardPending:Button;private lateinit var reconcile:Button
 private lateinit var encoding:Spinner;private lateinit var newline:Spinner;private lateinit var save:Button;private lateinit var weaker:Button
 private var formats=listOf<TextFormat>();private var lastLease:String?=null;private var matchIndex=-1;private var select:TextRange?=null;private var pendingFind:FindQuery?=null;private var closing=false
 private val dialogs=mutableSetOf<AlertDialog>()
 private fun track(dialog:AlertDialog){dialogs.add(dialog);dialog.setOnDismissListener{dialogs.remove(dialog)}}
 private val back=android.window.OnBackInvokedCallback{closeDocument()}
 private fun action(a:EditorAction){if(!model.dispatch(a))warning.text="Action not queued; native buffer retained for attention"}
 private fun safe(action:()->Unit){if(buffer.settled())action()else warning.text="Finish IME composition and await draft acknowledgement before this action"}
 override fun onCreate(savedInstanceState:Bundle?){
  super.onCreate(savedInstanceState);theme.applyStyle(R.style.WrapTokens,true)
  val sheet=column().apply{setBackgroundColor(color(R.color.wrap_panel));setPadding(dp(10),dp(7),dp(10),dp(7))}
  val header=line();title=label("Editor",11.5f);header.addView(title,LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f));header.addView(control("✕"){closeDocument()});sheet.full(header)
  val tools=WrapFlow(this)
  fun field(hint:String,width:Int)=EditText(this).apply{this.hint=hint;filters=arrayOf(android.text.InputFilter{_,start,end,dest,a,b->val limit=when(hint){"Find"->8192;"Line"->20;else->EditorScreenModel.WINDOW_CHARS};if(dest.length.toLong()-(b-a)+(end-start)>limit){if(::warning.isInitialized)warning.text="Input limit reached; entire insertion rejected";dest.subSequence(a,b)}else null});textSize=10f;typeface=android.graphics.Typeface.MONOSPACE;setTextColor(color(R.color.wrap_fg));setHintTextColor(color(R.color.wrap_muted));setBackgroundColor(color(R.color.wrap_bg));maxWidth=dp(width);minWidth=dp(width);setSingleLine();isSaveEnabled=false}
  find=field("Find",110);find.contentDescription="Find literal or explicitly bounded regex";replacement=field("Replace with",110);replacement.contentDescription="Literal replacement text"
  regex=CheckBox(this).apply{text=".* regex";textSize=10f;setTextColor(color(R.color.wrap_muted));contentDescription="Explicit nonexhaustive8192-unit regex windows"}
  lineNumber=field("Line",56).apply{inputType=android.text.InputType.TYPE_CLASS_NUMBER;contentDescription="Go to one-based line"}
  listOf(find,replacement,regex,lineNumber).forEach(tools::addView)
  tools.addView(control("Find next"){safe{findNext()}})
  tools.addView(control("Replace matches"){safe{replaceMatches()}})
  tools.addView(control("Go"){safe{val n=lineNumber.text.toString().toLongOrNull();if(n!=null&&n>0)handle?.let{action(EditorAction.GoToLine(it,n))}else warning.text="Enter a positive one-based line"}})
  tools.addView(control("Undo"){safe{handle?.let{action(EditorAction.Undo(it))}}});tools.addView(control("Redo"){safe{handle?.let{action(EditorAction.Redo(it))}}})
  tools.addView(control("Previous window"){safe{state?.let{action(EditorAction.WindowAt(it.handle,(it.window.start-EditorScreenModel.WINDOW_CHARS).coerceAtLeast(0).toInt()))}}})
  tools.addView(control("Next window/page"){safe{state?.let{if(it.mode==EditorMode.EDITABLE)action(EditorAction.WindowAt(it.handle,(it.window.start+it.window.text.length).toInt()))else action(EditorAction.NextPage(it.handle))}}})
  sheet.full(tools)
  warning=label(size=10f,tone=R.color.wrap_warn).apply{tag="editor_warning"};sheet.full(warning)
  recovery=WrapFlow(this).apply{visibility=View.GONE}
  discardPending=control("Reload stored draft window"){if(!buffer.composing()){buffer.authorizeReset();handle?.let{action(EditorAction.DiscardRejected(it))}}};recovery.addView(discardPending)
  retryPending=control("Keep pending buffer"){val s=state;val pending=s?.rejectedEdit;if(s!=null&&pending!=null&&!buffer.composing()){buffer.authorizeReset();action(EditorAction.RetryRejected(s.handle,pending.lease,pending.sequence))}};recovery.addView(retryPending)
  reconcile=control("Reconcile actual save job"){handle?.let{action(EditorAction.Reconcile(it))}};recovery.addView(reconcile);sheet.full(recovery)
  buffer=NativeEditorBuffer(this){lease,sequence,before,after,caret->pendingFind=null;select=null;handle?.let{model.dispatch(EditorAction.Edit(it,lease,sequence,before,after,caret,buffer.visibleWindow?.start?:0))}?:false}.apply{blocked={warning.text=it}}
  sheet.weight(buffer)
  val foot=WrapFlow(this);encoding=Spinner(this).apply{contentDescription="Explicit encoding and BOM conversion"};newline=Spinner(this).apply{contentDescription="Explicit newline conversion; original preserved until chosen"}
  newline.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,listOf("Original (exact)","LF","CRLF","CR"))
  encoding.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{override fun onNothingSelected(parent:AdapterView<*>?){};override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long){if(!rendering&&position in formats.indices&&state?.format!=formats[position])safe{val h=handle;val chosen=formats[position];if(h!=null)AlertDialog.Builder(this@EditorActivity).setTitle("Explicit encoding/BOM conversion").setMessage("Convert the actual draft to ${chosen.charsetName} / ${chosen.bom}? Unrepresentable text refuses; no save is submitted.").setNegativeButton("Preserve current",null).setPositiveButton("Convert draft"){_,_->action(EditorAction.Format(h,chosen))}.show().also(::track)}}}
  newline.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{override fun onNothingSelected(parent:AdapterView<*>?){};override fun onItemSelected(parent:AdapterView<*>?,view:View?,position:Int,id:Long){if(!rendering&&position>0)safe{val h=handle;val chosen=Newline.entries[position-1];if(h!=null)AlertDialog.Builder(this@EditorActivity).setTitle("Explicit newline conversion").setMessage("Convert every original terminator to ${chosen.name}? This changes draft bytes; no save is submitted.").setNegativeButton("Preserve original",null).setPositiveButton("Convert draft"){_,_->action(EditorAction.Newlines(h,chosen))}.show().also(::track)}}}
  foot.addView(encoding);foot.addView(newline);save=control("Save (atomic)"){safe{handle?.let{action(EditorAction.Save(it))}}}.apply{tag="editor_save"};foot.addView(save)
  weaker=control("Explicit non-atomic choice…"){safe{explicitSave()}};foot.addView(weaker)
  foot.addView(control("Private recovery copies…"){safe{privateCopies()}}.apply{tag="editor_private_copies"})
  foot.addView(control("Reopen with explicit content budget…"){safe{reopen()}});sheet.full(foot)
  status=label(size=9.5f,tone=R.color.wrap_muted).apply{tag="editor_status"};sheet.full(status)
  sheet.setOnApplyWindowInsetsListener{view,insets->val bars=insets.getInsets(WindowInsets.Type.systemBars()or WindowInsets.Type.displayCutout()or WindowInsets.Type.ime());view.setPadding(dp(10)+bars.left,dp(7)+bars.top,dp(10)+bars.right,dp(7)+bars.bottom);insets};setContentView(sheet);sheet.requestApplyInsets()
  onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,back)
  io.launch{
   val raw=savedInstanceState?.getString(EXTRA_HANDLE)?:intent.getStringExtra(EXTRA_HANDLE)
   val prepared=runCatching{raw?.let(::EditorDocumentHandle)}.getOrNull()
   handle=prepared
   if(prepared==null||model.documents.value[prepared]==null){
    val draft=runCatching{savedInstanceState?.getString("actual_draft")?.let(::DraftId)}.getOrNull()
    if(draft!=null){when(val restored=model.restoreDraft(draft)){is Outcome.Success->handle=restored.value;is Outcome.Failed->main.post{warning.text=restored.failure.message}}}
    else main.post{warning.text="Prepared document unavailable. Return and open explicitly; no source/path is restored from Intent."}
   }
   model.documents.collect{docs->handle?.let{h->docs[h]?.let{next->main.post{if(!isDestroyed&&!isFinishing)render(next)}}}}
  }
 }
 private fun render(s:EditorDocumentState){
  state=s;rendering=true
  try{
   title.text="${if(s.mode==EditorMode.EDITABLE)"Editor"else"Read-only viewer"} · ${displayIdentity(s.source.location)}"
   warning.text=s.failure?.let{"${it.code}: ${it.message}"}?:s.notice.orEmpty()
   if(s.observed!=null)warning.append(" · EXPLICIT AS-OBSERVED ${s.observed.interpretation}: non-snapshot, original observations retained; separate per-save target choice required")
   recovery.visibility=if(s.rejectedBuffer!=null||(s.save!=null&&s.save.state!=SaveState.COMPLETED))View.VISIBLE else View.GONE
   discardPending.visibility=if(s.rejectedBuffer!=null)View.VISIBLE else View.GONE;retryPending.visibility=discardPending.visibility
   reconcile.visibility=if(s.save!=null&&s.save.state !in setOf(SaveState.COMPLETED,SaveState.PREPARED))View.VISIBLE else View.GONE
   if(s.rejectedBuffer!=null)warning.append(" · Native rejected buffer retained at original global offset${s.rejectedEdit?.windowStart}; explicitly retry or reload stored window")
   if(s.find?.scope==FindScope.FIXED_WINDOWS)warning.append(" · NONEXHAUSTIVE fixed8192 UTF16 regex windows; boundary matches may be missed")
   buffer.show(s.window,s.mode==EditorMode.EDITABLE,s.syntax,s.rejectedBuffer,s.rejectedEdit)
   val found=s.find
   if(pendingFind==s.findQuery&&pendingFind!=null&&found?.revision==s.window.revision&&buffer.settled()){
    pendingFind=null;matchIndex=0
    found.ranges.firstOrNull()?.let{range->if(range.start<s.window.start||range.end>s.window.start+s.window.text.length){select=range;action(EditorAction.WindowAt(s.handle,range.start))}else buffer.selectGlobal(range)}
   }
   select?.let{if(buffer.selectGlobal(it))select=null}
   val current=s.format
   formats=(listOfNotNull(current)+listOf(TextFormat("UTF-8",ByteOrderMark.NONE),TextFormat("UTF-8",ByteOrderMark.UTF8),TextFormat("UTF-16LE",ByteOrderMark.UTF16_LE),TextFormat("UTF-16LE",ByteOrderMark.NONE),TextFormat("UTF-16BE",ByteOrderMark.UTF16_BE),TextFormat("ISO-8859-1",ByteOrderMark.NONE))).distinct()
   if(encoding.adapter?.count!=formats.size||encoding.tag!=formats){encoding.tag=formats;encoding.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,formats.map{"${it.charsetName} · ${it.bom}"})}
   encoding.setSelection(0);newline.setSelection(0);encoding.isEnabled=s.mode==EditorMode.EDITABLE;newline.isEnabled=s.mode==EditorMode.EDITABLE;save.isEnabled=s.mode==EditorMode.EDITABLE&&!s.busy
   weaker.isEnabled=s.mode==EditorMode.EDITABLE&&!s.busy&&(s.observed==null||(s.preparedSave!=null&&s.admission?.phase==EditorAdmissionPhase.PREPARED))
   weaker.text=if(s.observed==null)"Explicit non-atomic choice…"else if(s.preparedSave!=null&&s.admission?.phase==EditorAdmissionPhase.PREPARED)"Submit prepared observed save…"else"Choose exact observed save target first"
   val saved=when(s.save?.state){SaveState.COMPLETED->if(s.dirty)"Verified saved revision${s.save.draftRevision}; newer edits remain DIRTY"else"Verified actual save completed";null->if(s.dirty)"DIRTY draft retained"else"Unmodified draft";else->"Save ${s.save.state} · actual job ${s.save.jobId?.value?:"unknown"} · retain draft/input"}
   val visible=buffer.visibleWindow?:s.window
   status.text=if(s.mode==EditorMode.EDITABLE)"$saved · global UTF16[${visible.start},${visible.start+visible.text.length})/${visible.totalChars?.toString()?:"pending-overlay"} · revision${visible.revision} · ${if(s.busy||!buffer.settled())"native/private commit pending"else"acknowledged"} · ${s.format} · lexical highlight≤8192 UTF16/window"else"READ ONLY · observed content ${s.viewerBytes}/${s.viewerLimit} bytes (not wire/RPC cost) · ${if(s.eof)"EOF verified"else if(s.pageReady)"Next page requires action"else"partial/reading"} · global offset ${s.window.start}"
   s.readConsent?.let{status.append(" · consent open≤${it.maximumOpenBytes}, viewer reread≤${it.maximumViewerBytes} bytes")}
   s.observed?.let{status.append(" · AS-OBSERVED ${it.observedBytes}/${it.maximumBytes} content bytes; opening ID=${if(it.openingHadObjectToken)"available"else"unavailable"}, revision=${if(it.openingHadRevisionToken)"available"else"unavailable"}; no identity promotion")}
   s.admission?.let{status.append(" · original admission ${it.phase}; actual job ${it.actualJob?.value?:"unknown"}; no replay")}
   if(s.observed!=null&&s.save?.state==SaveState.COMPLETED)status.append(" · verified bytes only; publication durability NOT_CONFIRMED; recovery input retained")
   if(lastLease!=s.window.lease){lastLease=s.window.lease;buffer.invalidate()}
  }finally{rendering=false}
 }
 private fun privateCopies(){
  val h=handle?:return
  io.launch{val result=model.privateInputCopies(h)
   val pending=if(result is Outcome.Success)model.privateInputPreparations(h)else null
   main.post{
   if(isDestroyed||isFinishing)return@post
   when(result){
    is Outcome.Failed->warning.text="${result.failure.code}: ${result.failure.message}"
    is Outcome.Success->{val copies=result.value
     if(pending is Outcome.Failed){warning.text="${pending.failure.code}: ${pending.failure.message}";return@post}
     val known=copies.map{it.inputId}.toSet()
     val preparations=(pending as? Outcome.Success)?.value.orEmpty().filter{it.id !in known&&it.input?.id !in known}
     if(copies.isEmpty()&&preparations.isEmpty()){warning.text="No recorded private recovery copies for this draft";return@post}
     AlertDialog.Builder(this@EditorActivity).setTitle("Private recovery copies")
      .setItems((copies.map{"${it.inputId.take(8)} · ${it.expectedBytes} bytes · ${it.phase}"}+
       preparations.map{"Unfinished save ${it.id.take(8)} · ${it.expectedBytes} bytes · ${it.phase}"}).toTypedArray()){_,index->
       if(index>=copies.size){
        val chosen=preparations[index-copies.size]
        reviewUnfinishedPreparation(h,chosen)
       }else{
       val chosen=copies[index]
       if(chosen.phase==PrivateInputPhase.DISPOSING){
        io.launch{val acknowledged=model.reconcilePrivateInputCopy(h,chosen.inputId);main.post{if(!isDestroyed)warning.text=when(acknowledged){is Outcome.Success->"Acknowledged private-copy disposition; draft retained";is Outcome.Failed->"${acknowledged.failure.code}: ${acknowledged.failure.message}"}}}
       }else if(chosen.phase==PrivateInputPhase.DISPOSED){warning.text="Private-copy disposition already acknowledged"}
       else reviewPrivateCopy(h,chosen.inputId)
       }
      }.setNegativeButton("Keep copies",null).show().also(::track)
    }
   }
  }}
 }
 private fun reviewUnfinishedPreparation(h:EditorDocumentHandle,chosen:EditorInputSnapshot){
  AlertDialog.Builder(this).setTitle("Unfinished save")
   .setMessage("Recover a created private copy for review, or release a reservation that never started. Your draft is kept.")
   .setPositiveButton("Recover copy"){_,_->
    warning.text="Recovering private copy; no save is submitted"
    io.launch{val recovered=model.recoverPrivateInputPreparation(h,chosen.id);main.post{
     if(!isDestroyed&&!isFinishing)when(recovered){
      is Outcome.Failed->warning.text="${recovered.failure.code}: ${recovered.failure.message}"
      is Outcome.Success->reviewPrivateCopy(h,recovered.value.inputId)
     }
    }}
   }.setNeutralButton("Release reservation"){_,_->
    io.launch{val settled=model.settlePrivateInputPreparation(h,chosen.id);main.post{
     if(!isDestroyed&&!isFinishing)warning.text=when(settled){
      is Outcome.Failed->"${settled.failure.code}: ${settled.failure.message}"
      is Outcome.Success->"Unused reservation released. Draft kept."
     }
    }}
   }.setNegativeButton("Keep",null).show().also(::track)
 }
 private fun reviewPrivateCopy(h:EditorDocumentHandle,inputId:String){
  io.launch{val result=model.reviewPrivateInputCopy(h,inputId);main.post{
   if(isDestroyed||isFinishing)return@post
   when(result){
    is Outcome.Failed->warning.text="${result.failure.code}: ${result.failure.message}"
    is Outcome.Success->{val review=result.value;val facts=review.facts
     val message="Recovery copy ${facts.inputId.take(8)}: ${facts.expectedBytes} bytes\nSHA256 ${facts.expectedDigest.hex}\n"+
      if(review.refusal!=null)"${review.refusal!!.code}: ${review.refusal!!.message}" else
       "${review.eligibility}. Destination durability: ${review.destinationDurability?:"no submitted destination"}.\n"+
       "Discarding this private copy permanently removes these recovery bytes. The draft text and any later edits remain."
     val box=CheckBox(this@EditorActivity).apply{text="I accept losing this recovery copy, including when destination durability is NOT_CONFIRMED";setTextColor(color(R.color.wrap_fg));textSize=11f}
     var submitted=false
     val builder=AlertDialog.Builder(this@EditorActivity).setTitle("Review recovery-copy discard").setMessage(message).setNegativeButton("Keep copy",null)
     if(review.refusal==null)builder.setView(box).setPositiveButton("Discard this recovery copy"){_,_->
      submitted=true
      io.launch{val discarded=model.discardPrivateInputCopy(review,java.time.Instant.now(),box.isChecked);main.post{if(!isDestroyed)warning.text=when(discarded){is Outcome.Success->"Private recovery-copy disposition acknowledged; draft retained";is Outcome.Failed->"${discarded.failure.code}: ${discarded.failure.message}"}}}
     }
     val dialog=builder.show();track(dialog)
     dialog.setOnDismissListener{dialogs.remove(dialog);if(!submitted)model.releasePrivateInputCopyReview(review)}
     if(review.refusal==null){dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled=false;box.setOnCheckedChangeListener{_,checked->dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled=checked}}
    }
   }
  }}
 }
 private fun explicitSave(){
  val selected=state?:return;val prepared=selected.preparedSave
  if(selected.observed!=null){
   if(prepared==null||selected.admission?.phase!=EditorAdmissionPhase.PREPARED){warning.text="Select a separate exact per-save target choice first; non-atomic policy alone is not observed consent";return}
   AlertDialog.Builder(this).setTitle("Submit prepared observed save?")
    .setMessage("Submit only this retained revision${prepared.draftRevision}, ${prepared.input.bytes} bytes, SHA256 ${prepared.input.digest.hex}. The separately chosen observed target may affect a replacement at the same address; direct partial/non-atomic bytes may be visible. Current job policy remains unchanged; no CHECKED choice, durability or cleanup is implied. Unknown admission retains input and never replays.")
    .setNegativeButton("Keep prepared",null).setPositiveButton("Submit this prepared save"){_,_->action(EditorAction.SubmitObserved(selected.handle,prepared.token))}.show().also(::track)
  }else{
   AlertDialog.Builder(this).setTitle("Non-atomic save risk").setMessage("This explicitly permits a non-atomic save attempt. The current job policy is unchanged; CHECKED is never enabled here. Refusal or uncertainty retains your draft and input. Continue?")
    .setNegativeButton("Cancel",null).setPositiveButton("Attempt non-atomic save"){_,_->action(EditorAction.Save(selected.handle,SavePolicy.EXPLICIT_NON_ATOMIC_RISK))}.show().also(::track)
  }
 }
 private fun findNext(){val s=state?:return;val text=find.text.toString();if(text.isEmpty())return
  if(s.mode!=EditorMode.EDITABLE){if(regex.isChecked){warning.text="Read-only page regex unavailable; literal searches this displayed page only";return};val at=s.window.text.indexOf(text,buffer.selectionEnd.coerceAtLeast(0));if(at>=0)buffer.setSelection(at,at+text.length)else warning.text="No literal match in displayed page; not an exhaustive file search";return}
  val query=if(regex.isChecked)FindQuery.BoundedRegex(text,RegexScope.EXPLICIT_FIXED_WINDOWS)else FindQuery.Literal(text)
  val found=s.find
  if(found==null||found.revision!=s.window.revision||s.findQuery!=query){pendingFind=query;action(EditorAction.Find(s.handle,query));matchIndex=-1;return}
  if(found.ranges.isEmpty()){warning.text=if(found.documentExhaustive)"No literal document match"else"No scoped regex match; not exhaustive document evidence";return}
  matchIndex=(matchIndex+1)%found.ranges.size;val range=found.ranges[matchIndex];if(range.start<s.window.start||range.end>s.window.start+s.window.text.length){select=range;action(EditorAction.WindowAt(s.handle,range.start))}else buffer.selectGlobal(range)
 }
 private fun replaceMatches(){val s=state?:return;val query=if(regex.isChecked)FindQuery.BoundedRegex(find.text.toString(),RegexScope.EXPLICIT_FIXED_WINDOWS)else FindQuery.Literal(find.text.toString());if(s.findQuery!=query){findNext();return};val found=s.find?:run{findNext();return};val scoped=found.scope==FindScope.FIXED_WINDOWS
  AlertDialog.Builder(this).setTitle(if(scoped)"Replace only fixed-window matches?"else"Replace literal document matches?").setMessage(if(scoped)"NONEXHAUSTIVE8192 UTF16 windows. Boundary-spanning matches may be missed. Replacement is literal, not a template."else"Replace these current literal matches. Replacement is literal; undo remains bounded.").setNegativeButton("Cancel",null).setPositiveButton("Replace"){_,_->action(EditorAction.Replace(s.handle,replacement.text.toString(),found,scoped))}.show().also(::track)
 }
 private fun reopen(){val s=state?:return;val observed=s.observed!=null;val form=column();val opening=EditText(this).apply{hint="Maximum editable probe content bytes";setText((s.readConsent?.maximumOpenBytes?:16777217L).toString());inputType=android.text.InputType.TYPE_CLASS_NUMBER;visibility=if(observed)View.GONE else View.VISIBLE};form.full(opening);val budget=EditText(this).apply{hint=if(observed)"New as-observed content byte cap"else"Viewer observed-content bytes";setText(((s.observed?.maximumBytes?:s.viewerLimit).coerceAtLeast(1048576)*2).coerceAtMost(64L*1024*1024).toString());inputType=android.text.InputType.TYPE_CLASS_NUMBER};form.full(budget)
  val choice=Spinner(this).apply{adapter=ArrayAdapter(this@EditorActivity,android.R.layout.simple_spinner_dropdown_item,listOf("Auto Unicode","UTF-8","UTF-16LE","UTF-16BE","ISO-8859-1 legacy"))};form.full(choice)
  AlertDialog.Builder(this).setTitle("Explicit reopen from byte0").setMessage(if(observed)"New separate content allowance from0, in the SAME chosen mode with ALL original source observations. A changed source refuses; no automatic refresh, resume, conversion or save. Existing drafts remain retained. This is not a wire/billing cap."else"This repeats the configured editable probe (limit+1 content bytes), then permits this separate viewer reread cap. No offset resume, automatic conversion or save. Existing drafts remain retained.").setView(form).setNegativeButton("Cancel",null).setPositiveButton("Reopen with these costs"){_,_->
   val cap=budget.text.toString().toLongOrNull();val openCap=opening.text.toString().toLongOrNull();if(cap==null||cap !in 0..64L*1024*1024||openCap==null||openCap !in 0..64L*1024*1024+1){warning.text="Invalid viewer content cap";return@setPositiveButton}
   val encoding=when(choice.selectedItemPosition){1->EncodingChoice.Utf8;2->EncodingChoice.Utf16LE;3->EncodingChoice.Utf16BE;4->EncodingChoice.Legacy("ISO-8859-1");else->EncodingChoice.AutoUnicode}
   val consent=EditorReadConsent(openCap,cap);buffer.isEnabled=false
   io.launch{when(val opened=if(observed)model.reopenObserved(s.handle,java.time.Instant.now(),cap,encoding)else model.prepareOpen(SourceObject(s.source.location,s.source.evidence),consent,encoding)){
    is Outcome.Success->{handle=opened.value;main.post{if(!isDestroyed){buffer.authorizeReset();buffer.isEnabled=true;model.documents.value[opened.value]?.let(::render)}};model.close(s.handle)}
    is Outcome.Failed->main.post{if(!isDestroyed){buffer.isEnabled=true;warning.text=opened.failure.message}}
   }}
  }.show().also(::track)
 }
 private fun closeDocument(){if(closing)return;val h=handle;if(h==null){finish();return};closing=true;buffer.isEnabled=false
  io.launch{try{model.close(h);main.post{finish()}}catch(_:Throwable){main.post{closing=false;buffer.isEnabled=true;warning.text="Document close requires attention; actual draft retained"}}}
 }
 override fun onSaveInstanceState(outState:Bundle){handle?.let{outState.putString(EXTRA_HANDLE,it.value)};state?.draft?.let{outState.putString("actual_draft",it.value)};super.onSaveInstanceState(outState)}
 override fun onDestroy(){onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back);dialogs.toList().forEach{it.dismiss()};dialogs.clear();io.cancel();main.removeCallbacksAndMessages(null);super.onDestroy()}
}
