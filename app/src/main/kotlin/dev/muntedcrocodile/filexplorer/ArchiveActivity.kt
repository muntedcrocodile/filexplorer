package dev.muntedcrocodile.filexplorer

import android.app.*
import android.content.*
import android.os.*
import android.text.*
import android.view.*
import android.widget.*
import dev.muntedcrocodile.filexplorer.archive.*
import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.SecretConnectionField
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.ui.*
import kotlinx.coroutines.*

/** Mechanical Wrap controls only. Parent owns unexported manifest/entry/source hooks.
 * One Application-owned screen UUID crosses Intent; no source, token or password extras. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class ArchiveActivity:Activity() {
    companion object {
        const val EXTRA_HANDLE="filexplorer.archives.prepared"
        fun intent(context:Context,handle:ArchiveScreenHandle)=Intent(context,ArchiveActivity::class.java).putExtra(EXTRA_HANDLE,handle.value)
    }
    private val model get()=(application as FileXplorerApplication).archiveScreens
    private val io=CoroutineScope(SupervisorJob()+Dispatchers.IO);private val main=Handler(Looper.getMainLooper())
    private var handle:ArchiveScreenHandle?=null;private var state:ArchiveScreenSnapshot?=null;private var rendering=true;private var attached=false;private var closing=false
    private var collector:Job?=null;private var delivery:LatestDelivery<ArchiveScreenSnapshot>?=null
    private val dialogs=mutableSetOf<AlertDialog>();private val fields=linkedMapOf<String,EditText>()
    private lateinit var format:Spinner;private lateinit var creationFormat:Spinner;private lateinit var unsupported:Spinner;private lateinit var metadata:Spinner;private lateinit var previewFormat:Spinner
    private lateinit var unversioned:CheckBox;private lateinit var preserveMode:CheckBox;private lateinit var preserveTime:CheckBox;private lateinit var acknowledge:CheckBox
    private lateinit var password:SecretConnectionField;private lateinit var notice:TextView;private lateinit var status:TextView;private lateinit var rows:TextRows<NativeArchiveRow>
    private val back=android.window.OnBackInvokedCallback{closeScreen()}
    private fun track(d:AlertDialog,release:()->Unit={}){dialogs+=d;d.setOnDismissListener{dialogs-=d;release()}}
    private fun confirm(title:String,text:String,positive:String="Confirm",release:()->Unit={},action:()->Unit){
        if(dialogs.isNotEmpty()){release();return}
        AlertDialog.Builder(this).setTitle(title).setMessage(text).setNegativeButton("Cancel",null).setPositiveButton(positive){_,_->action()}.show().also{track(it,release)}
    }
    private fun queued(result:Outcome<ArchiveActionHandle>){when(result){is Outcome.Failed->notice.text="${result.failure.code}: ${result.failure.message}";is Outcome.Success->handle?.let{model.states.value[it]?.let(::render)}}}
    private fun outcome(result:Outcome<Unit>){when(result){is Outcome.Failed->notice.text="${result.failure.code}: ${result.failure.message}";is Outcome.Success->notice.text="Exact requested model change acknowledged"}}
    private fun group(parent:LinearLayout,title:String,expanded:Boolean=false):WrapFlow {
        val body=WrapFlow(this).apply{visibility=if(expanded)View.VISIBLE else View.GONE}
        parent.full(control(title){body.visibility=if(body.visibility==View.VISIBLE)View.GONE else View.VISIBLE});parent.full(body);return body
    }
    private fun field(parent:WrapFlow,key:String,hint:String,value:String,max:Int):EditText=EditText(this).apply{
        this.hint=hint;contentDescription=hint;tag="archive_$key";setText(value);textSize=10.5f;isSaveEnabled=false;setSingleLine();minWidth=dp(150);maxWidth=dp(260);setTextColor(color(R.color.wrap_fg));setHintTextColor(color(R.color.wrap_muted))
        filters=arrayOf(InputFilter{_,a,b,dest,c,d->if(dest.length.toLong()-(d-c)+(b-a)>max){if(::notice.isInitialized)notice.text="Field bound reached; insertion rejected";dest.subSequence(c,d)}else null})
        addTextChangedListener(object:TextWatcher{override fun beforeTextChanged(s:CharSequence?,a:Int,b:Int,c:Int){};override fun onTextChanged(s:CharSequence?,a:Int,b:Int,c:Int){saveForm()};override fun afterTextChanged(s:Editable?){}})
        fields[key]=this;parent.addView(this)
    }
    private fun spinner(parent:WrapFlow,title:String,values:List<String>,initial:Int)=Spinner(this).apply{
        contentDescription=title;isSaveEnabled=false;adapter=ArrayAdapter(this@ArchiveActivity,android.R.layout.simple_spinner_dropdown_item,values);setSelection(initial)
        onItemSelectedListener=object:AdapterView.OnItemSelectedListener{override fun onNothingSelected(p:AdapterView<*>?){};override fun onItemSelected(p:AdapterView<*>?,v:View?,position:Int,id:Long){saveForm()}};parent.addView(this)
    }
    private fun check(parent:WrapFlow,title:String,initial:Boolean)=CheckBox(this).apply{
        text=title;textSize=10f;isChecked=initial;isSaveEnabled=false;setTextColor(color(R.color.wrap_muted));setOnCheckedChangeListener{_,_->saveForm()};parent.addView(this)
    }
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState);theme.applyStyle(R.style.WrapTokens,true);window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        handle=runCatching{(savedInstanceState?.getString(EXTRA_HANDLE)?:intent.getStringExtra(EXTRA_HANDLE))?.let(::ArchiveScreenHandle)}.getOrNull()
        val initial=handle?.let{model.states.value[it]};state=initial;val form=initial?.form?:ArchiveForm()
        val sheet=column().apply{setBackgroundColor(color(R.color.wrap_panel));setPadding(dp(10),dp(7),dp(10),dp(7))}
        val header=line();header.addView(label("Archives",11.5f),LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f));header.addView(control("✕"){closeScreen()});sheet.full(header)
        val controls=column();val container=group(controls,"Container",true)
        format=spinner(container,"Explicit input/nested format",ArchiveFormat.entries.map{it.name},form.format.ordinal)
        password=SecretConnectionField(this,128,true).apply{hint="Archive password (not retained in views)";contentDescription=hint;textSize=10.5f;tag="archive_password";setTextColor(color(R.color.wrap_fg));setHintTextColor(color(R.color.wrap_muted));minWidth=dp(170);maxWidth=dp(270);blocked={notice.text="Password bound128 reached; insertion rejected"};container.addView(this)}
        unversioned=check(container,"Explicit unversioned/weak staging risk",form.unversioned)
        container.addView(control("Open chosen container…"){openContainer()}.apply{tag="archive_open"})
        val browse=group(controls,"Browse / selection")
        browse.addView(control("Parent (archive boundary)"){withSession{h,s->queued(model.parent(h,s))}})
        browse.addView(control("Select checked produced rows"){val h=handle?:return@control;queued(model.select(h,this.form().selectedRows))})
        browse.addView(control("Select entire current snapshot…"){withSession{h,s->confirm("Select this whole snapshot?","This includes undisplayed descendants up to actual service limits. Selection alone does not stage or publish. Links/specials remain unsupported; no nested archives are opened."){queued(model.selectAll(h,s))}}})
        previewFormat=spinner(browse,"Read-only prefix encoding",ArchivePreviewFormat.entries.map{it.name},form.previewFormat.ordinal)
        field(browse,"preview","Observed prefix cap (1..65536; hex≤43690)",form.previewMaximum,12)
        val create=group(controls,"Create")
        val formats=ArchiveFormat.entries.filter{it!=ArchiveFormat.SEVEN_Z}
        creationFormat=spinner(create,"Creation format",formats.map{it.name},formats.indexOf(form.creationFormat).coerceAtLeast(0))
        field(create,"output","New archive basename",form.outputName,255)
        acknowledge=check(create,"Accept generated owner/mode/mtime; regular inputs only",form.creationLossesAcknowledged)
        create.addView(control("Generate private archive…"){createArchive()}.apply{tag="archive_create"})
        val extract=group(controls,"Extract")
        field(extract,"tree","NEW output directory basename",form.extractionName,255)
        unsupported=spinner(extract,"Unsupported entries",UnsupportedExtractionPolicy.entries.map{it.name},form.unsupported.ordinal)
        metadata=spinner(extract,"Metadata losses",ExtractionMetadataPolicy.entries.map{it.name},form.metadata.ordinal)
        preserveMode=check(extract,"Preserve original target mode",form.preserveMode)
        preserveTime=check(extract,"Preserve reported/explicitly-lossy mtime",form.preserveTime)
        extract.addView(control("Stage chosen selection…"){extractSelection()}.apply{tag="archive_extract"})
        val custody=group(controls,"Output / publication / custody")
        custody.addView(control("Refresh actual owners / admissions / jobs"){handle?.let{queued(model.refresh(it))}})
        custody.addView(control("Previous report page"){moveReportPage(false)})
        custody.addView(control("Next report page"){moveReportPage(true)})
        custody.addView(label("Tap an actual output to explicitly Copy to the earlier chosen bound destination. No automatic submit/CHECKED, merge, atomic extraction or crash cache adoption.",9.5f,R.color.wrap_muted))
        controls.full(label("ZIP/7z/TAR/TAR.GZ/TAR.XZ read; ZIP/TAR variants create. Password only for encrypted ZIP/7z reading and ZIP creation. Audited7z COPY/LZMA/LZMA2/AES subset; other methods explicitly refuse. No RAR/multipart/in-place edits/encrypted7z creation.",9.5f,R.color.wrap_muted))
        sheet.full(ScrollView(this).apply{addView(controls)},dp(250))
        notice=label("Choose an exact prepared source/session. Opening stages the entire container; reading a prefix first materializes the whole member. Staging is separate from publication. No automatic replay/download/budget reset.",9.5f,R.color.wrap_muted).apply{tag="archive_notice"};sheet.full(notice)
        status=label(size=10f,tone=R.color.wrap_muted).apply{tag="archive_status"};sheet.full(status)
        rows=TextRows(this,{it.description()},{activate(it)});sheet.weight(ListView(this).apply{adapter=rows;tag="archive_rows";dividerHeight=dp(1)})
        sheet.setOnApplyWindowInsetsListener{v,insets->val bars=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime());v.setPadding(dp(10)+bars.left,dp(7)+bars.top,dp(10)+bars.right,dp(7)+bars.bottom);insets}
        setContentView(sheet);sheet.requestApplyInsets();onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,back);rendering=false
        if(initial==null)notice.text="Prepared screen unavailable. Return and prepare explicitly; no Intent path/live session is reconstructed." else render(initial)
    }
    private fun form():ArchiveForm {
        val previous=handle?.let{model.states.value[it]?.form}?:ArchiveForm()
        return previous.copy(format=ArchiveFormat.entries[format.selectedItemPosition.coerceAtLeast(0)],creationFormat=ArchiveFormat.entries.filter{it!=ArchiveFormat.SEVEN_Z}[creationFormat.selectedItemPosition.coerceAtLeast(0)],
            outputName=fields.getValue("output").text.toString(),extractionName=fields.getValue("tree").text.toString(),unversioned=unversioned.isChecked,
            unsupported=UnsupportedExtractionPolicy.entries[unsupported.selectedItemPosition.coerceAtLeast(0)],metadata=ExtractionMetadataPolicy.entries[metadata.selectedItemPosition.coerceAtLeast(0)],preserveMode=preserveMode.isChecked,preserveTime=preserveTime.isChecked,
            previewMaximum=fields.getValue("preview").text.toString(),previewFormat=ArchivePreviewFormat.entries[previewFormat.selectedItemPosition.coerceAtLeast(0)],creationLossesAcknowledged=acknowledge.isChecked)
    }
    private fun saveForm(){if(!rendering)handle?.let{outcomeSilently(model.setForm(it,form()))}}
    private fun outcomeSilently(result:Outcome<Unit>){if(result is Outcome.Failed&&::notice.isInitialized)notice.text=result.failure.message}
    private fun consent(form:ArchiveForm)=if(form.unversioned)ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING else ArchiveConsent.EXPLICIT_STAGING
    private fun costs(s:ArchiveScreenSnapshot):String {
        val l=s.limits
        return "Compressed staging output ≤${l.compressedBytes} bytes (unknown/changed input can consume one extra bounded read up to64KiB before service refusal; transport/provider overhead is outside this content accounting); member ≤${l.memberBytes}; expanded ledger ${l.expandedBytes}; cache ${l.cacheBytes}; entries ${l.entries}; depth ${l.depth}; ratio ${l.ratio}; shared session work ${l.workBytes}; lifetime deadline ${l.milliseconds}ms; decoder estimate ${l.decoderMemoryKiB}KiB; KDF ${l.kdfByteRounds} byte-rounds. Counters/deadline persist across retries; no hard CPU/heap/transport-byte promise."
    }
    private fun openContainer(){val h=handle?:return;val s=state?:return;val source=s.source?:run{notice.text="Parent must supply the exact original SourceObject; no raw path input.";return};val frozen=form();model.setForm(h,frozen)
        val pass=password.capture().takeIf{it.isNotEmpty()};password.clearOwnedView()
        confirm("Stage this entire container?","${displayIdentity(source.location)}\n${frozen.format} · ${consent(frozen)}\n${costs(s)}\nAll original available source checks retained; weak staging is never immutable identity. No format/password retry or download on rebind.","Open",release={pass?.fill('\u0000')}){queued(model.open(h,ArchiveOpenOptions(frozen.format,consent(frozen)),pass))}
    }
    private fun createArchive(){val h=handle?:return;val s=state?:return;val frozen=form();model.setForm(h,frozen)
        if(!frozen.creationLossesAcknowledged){notice.text="Acknowledge generated metadata losses explicitly; source owner/mode/mtime and recursive/empty directories are not preserved.";return}
        val plan=ArchiveCreationPlan(s.creation.toList(),frozen.creationFormat,frozen.outputName,consent(frozen),true)
        val pass=password.capture().takeIf{it.isNotEmpty()};password.clearOwnedView()
        confirm("Generate this new private archive?","${plan.format} · ${visible(plan.outputName)} · ${plan.inputs.size} exact regular sources (tap CREATE INPUT rows to review/rename)\n${costs(s)}\nInput names/evidence/password are frozen. Generated format metadata may differ from every input owner/mode/mtime. Password encryption only for ZIP. This stages bytes only; no destination touched or Copy submitted.","Generate",release={pass?.fill('\u0000')}){queued(model.create(h,plan,pass))}
    }
    private fun extractSelection(){val h=handle?:return;val s=state?:return;val frozen=form();model.setForm(h,frozen);val selection=s.selections.singleOrNull{it.id==frozen.selection}?:run{notice.text="Select an actual issued selection row first.";return}
        val options=ExtractionOptions(frozen.unsupported,frozen.metadata,frozen.preserveMode,frozen.preserveTime)
        confirm("Stage a NEW private extraction tree?","${visible(frozen.extractionName)} · ${selection.locations.size} chosen roots\n${selection.locations.joinToString("\n"){displayIdentity(it)}}\n${costs(s)}\nUnsupported ${options.unsupported}; metadata ${options.metadata}; mode ${options.preservePosixMode}, mtime ${options.preserveModificationTime}. Skipped ancestors suppress their descendants; ownership/special bits not restored. ZIP DOS zone/precision may be synthetic. Report exact skips/losses/staged SHA; no merge, publication or atomic extraction claim.","Stage tree"){queued(model.extract(h,selection.id,frozen.extractionName,options,consent(frozen)))}
    }
    private fun withSession(action:(ArchiveScreenHandle,String)->Unit){val h=handle?:return;val s=state?:return;val chosen=s.form.session?.takeIf{id->s.sessions.any{it.session==id}}?:s.sessions.lastOrNull()?.session;if(chosen==null){notice.text="Choose an actual opened session first";return};action(h,chosen)}
    private fun details(title:String,text:String){AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("Close",null).show().also(::track)}
    private fun activate(row:NativeArchiveRow){if(dialogs.isNotEmpty())return;val h=handle?:return
        when(row){
            is NativeArchiveRow.Member->{val produced=row.row;val choices=if(produced.entry.metadata.type.valueOrNull()==EntryType.DIRECTORY)arrayOf("Open exact directory","Toggle selection","Details")else arrayOf("Read-only bounded prefix…","Materialize entire member…","Open as nested container…","Toggle selection","Details")
                AlertDialog.Builder(this).setTitle(visible(produced.entry.rawName)).setItems(choices){_,index->main.post{when(choices[index]){
                    "Open exact directory"->queued(model.list(h,produced.handle))
                    "Toggle selection"->{val current=form();val chosen=if(produced.handle in current.selectedRows)current.selectedRows.filter{it!=produced.handle}else current.selectedRows+produced.handle;outcome(model.setForm(h,current.copy(selectedRows=chosen)))}
                    "Read-only bounded prefix…"->{val frozen=form();val maximum=frozen.previewMaximum.toIntOrNull();if(maximum==null){notice.text="Invalid explicit prefix cap"}else confirm("Materialize WHOLE member before prefix?","${displayIdentity(produced.entry.location)}\nDeclared member ${produced.entry.metadata.sizeBytes.valueOrNull()} bytes. Entire decode/staging/cache charge is independent from observed prefix cap $maximum (${frozen.previewFormat}); ${costs(state!!)}\nNo reopen/budget reset. Text is explicit UTF8, incomplete codepoint is not replaced; choose hex for binary. Read-only, no archive save.","Materialize and preview"){queued(model.preview(h,produced.handle,maximum,frozen.previewFormat,true))}}
                    "Materialize entire member…"->confirm("Materialize the WHOLE member?","${displayIdentity(produced.entry.location)}\n${costs(state!!)}\nRegisters a private output, not a save into archive or publication."){queued(model.materialize(h,produced.handle))}
                    "Open as nested container…"->{val frozen=form();val pass=password.capture().takeIf{it.isNotEmpty()};password.clearOwnedView();confirm("Explicit separate nested acquisition?","${displayIdentity(produced.entry.location)}\nParent first materializes entire member, charging its existing persistent ledger/deadline. Child restages private bytes and owns a NEW separate bounded ledger/deadline. This is not one shared tree budget or parent reset. ${costs(state!!)}\nExplicit format ${frozen.format}; no recursive auto-open.","Open child",release={pass?.fill('\u0000')}){queued(model.nested(h,produced.handle,ArchiveOpenOptions(frozen.format,consent(frozen)),pass))}}
                    else->details("Exact observed member",ListingField.entries.joinToString("\n"){"$it: ${fieldText(produced.entry,it,ViewSettings())}"}+"\n${displayIdentity(produced.entry.location)}\nNo durable archive object/revision identity")
                }}}.show().also(::track)
            }
            is NativeArchiveRow.Session->{AlertDialog.Builder(this).setTitle("Exact session").setItems(arrayOf("Use this session","Close this session…","Acquisition details")){_,index->main.post{when(index){0->outcome(model.setForm(h,form().copy(session=row.view.session,selectedRows=emptyList())));1->confirm("Close this session?","No archive output/job is released. Child sessions have their own snapshots; closing a parent never fabricates a filesystem parent."){queued(model.closeSession(h,row.view.session))};else->details("Original acquisition observations",row.view.acquisitions.joinToString("\n"){displayIdentity(it.location)}+"\n${costs(state!!)}")}}}.show().also(::track)}
            is NativeArchiveRow.Selection->{AlertDialog.Builder(this).setTitle("Exact selection").setItems(arrayOf("Use issued selection","Release selection","Details")){_,index->main.post{when(index){0->outcome(model.setForm(h,form().copy(selection=row.value.id)));1->outcome(model.releaseSelection(h,row.value.id));else->details("Selection roots",row.value.locations.joinToString("\n"){displayIdentity(it)})}}}.show().also(::track)}
            is NativeArchiveRow.Input->{val input=EditText(this).apply{setText(row.input.rawName);filters=arrayOf(InputFilter{_,a,b,dest,c,d->if(dest.length.toLong()-(d-c)+(b-a)>4096)dest.subSequence(c,d)else null});isSaveEnabled=false};AlertDialog.Builder(this).setTitle("Exact source: ${displayIdentity(row.input.source.location)}").setView(input).setNegativeButton("Cancel",null).setPositiveButton("Set raw member name"){_,_->outcome(model.renameCreationInput(h,row.input,input.text.toString()))}.show().also(::track)}
            is NativeArchiveRow.Resource->{val resource=row.value;if(resource.kind==OwnedArchiveKind.SESSION){queued(model.discoverSession(h,resource.id));return};outputMenu(h,resource.id,resource.submissionHeld)}
            is NativeArchiveRow.Admission->outputMenu(h,row.value.id,true)
            is NativeArchiveRow.Cleanup->confirm("Retry same concrete cleanup?","${row.description()}\nNo pathname adoption or submitted-output shortcut. Unexpected nodes/identity/races may retain attention."){queued(model.retryCleanup(h,row.value.id))}
            is NativeArchiveRow.Reader->confirm("Retry the exact retained reader close?",row.description()+"\nOnly an acknowledged successful close removes this owner; no path deletion."){queued(model.retryReaderCleanup(h,row.value.id))}
            is NativeArchiveRow.Action->{if(row.value.active)confirm("Cancel this actual action?","Cancellation is not rollback. Actual owners/admissions/job IDs remain inspectable; no automatic retry."){outcome(model.requestCancel(h,row.value.id))}else details("Actual action",row.description())}
            is NativeArchiveRow.Job->details("Actual final-object receipts",row.value.items.joinToString("\n\n"){i->"${i.id.value}: ${i.state}\n${i.destination?.let(::displayIdentity)}\n${i.verification?.let{v->"Final SHA256 ${v.digest.hex} · ${v.readBackBytes} bytes\n${displayIdentity(v.destination.location)}"}?:"No final readback receipt"}\n${i.failures.joinToString{it.code.name}}\n${i.metadataLosses.joinToString()}"}+"\nShowing ${row.value.items.size}/${row.value.totalItems}; job state ${row.value.state}")
            else->details("Actual extraction report",row.description())
        }
    }
    private fun outputMenu(h:ArchiveScreenHandle,output:String,held:Boolean){
        val choices=if(held)arrayOf("Reconcile actual job","Release only exact completed job…","Show extraction report")else arrayOf("Explicit bound Copy…","Release unsubmitted output…","Show extraction report")
        AlertDialog.Builder(this).setTitle("Exact output $output").setItems(choices){_,index->main.post{when(choices[index]){
            "Reconcile actual job"->queued(model.reconcile(h,output))
            "Release only exact completed job…"->confirm("Release completed private input?","Requires unique exact durable job and ALL items completed. Unknown/releasing/reconstructed cache stays retained; no blind cleanup."){queued(model.releaseOutput(h,output,true))}
            "Release unsubmitted output…"->confirm("Release this unsubmitted owner?","Attempted/submitted/poisoned output refuses cleanup. Close failure retains concrete ownership."){queued(model.releaseOutput(h,output))}
            "Show extraction report"->queued(model.report(h,output))
            else->{val binding=state?.destination;if(binding==null)notice.text="An earlier explicitly chosen DirectoryBinding is required; no path text or automatic identity capture."else confirm("Submit ONE actual bound Copy?","${displayIdentity(binding.parent.location)}\nChosen anchor ${displayIdentity(binding.anchor.location)} · ${binding.descendants.size} direct descendants. Actual runtime policy ${state!!.policy}; no automatic CHECKED/OBSERVED. Default CONDITIONAL can refuse. This is a separate publication into a NEW name, not atomic tree extraction or directory merge. Inputs stay held through unknown admission/job outcomes.","Submit Copy"){queued(model.submitCopy(h,output,binding))}}
        }}}.show().also(::track)
    }
    private fun moveReportPage(next:Boolean){
        val h=handle?:return;val s=state?:return
        val page=s.nativeReport?.let{Triple(it.output,it.offset,maxOf(it.totalEntries,it.totalSkipped,it.totalLosses))}
            ?:s.report?.let{Triple(it.output,it.offset,maxOf(it.totalEntries,it.totalSkipped,it.totalLosses))}?:return
        val offset=if(next)page.second+ArchiveScreenModel.REPORT_PAGE else (page.second-ArchiveScreenModel.REPORT_PAGE).coerceAtLeast(0)
        if(next&&offset>=page.third)notice.text="Last actual report page"else queued(model.report(h,page.first,offset))
    }
    private fun render(next:ArchiveScreenSnapshot){
        val previous=state;state=next
        status.text="${if(next.runtimeAvailable)"Original runtime"else"Unavailable"} · ${next.actions.count{it.active}} actions · ${next.resources.size} actual owners · policy ${next.policy}\n${if(next.poisoned)"ADMISSION POISONED: retained, no reset"else if(next.blocked)"Retained admission/cache blocks new work"else"Staging is separate from publication"}"
        next.failure?.let{notice.text="${it.code}: ${it.message}"}
        if(previous?.preview!==next.preview&&next.preview!=null)details("Read-only ${if(next.preview.complete)"EOF observed"else"PARTIAL / cap"} · ${next.preview.observedBytes} source bytes",displayIdentity(next.preview.location)+"\n"+visible(next.preview.text))
        val selected=next.form.session?.let{id->next.sessions.singleOrNull{it.session==id}}?:next.sessions.lastOrNull()
        val nativeReportRows=next.nativeReport?.let{p->p.entries.map{NativeArchiveRow.NativeTarget(it)}+p.skipped.map{NativeArchiveRow.Skip(it)}+p.losses.map{NativeArchiveRow.Loss(it)}+p.sourceOrigins.map{NativeArchiveRow.Origin(it)}}.orEmpty()
        rows.update(next.sessions.map{NativeArchiveRow.Session(it)}+selected?.rows.orEmpty().map{NativeArchiveRow.Member(it,it.handle in next.form.selectedRows)}+next.creation.map{NativeArchiveRow.Input(it)}+next.selections.map{NativeArchiveRow.Selection(it)}+next.resources.map{NativeArchiveRow.Resource(it)}+next.admissions.map{NativeArchiveRow.Admission(it)}+next.cleanup.map{NativeArchiveRow.Cleanup(it)}+next.readerAttention.map{NativeArchiveRow.Reader(it)}+next.jobs.map{NativeArchiveRow.Job(it)}+next.report?.let{p->p.entries.map{NativeArchiveRow.Entry(it)}+p.skipped.map{NativeArchiveRow.Skip(it)}+p.losses.map{NativeArchiveRow.Loss(it)}}.orEmpty()+nativeReportRows+next.actions.asReversed().map{NativeArchiveRow.Action(it)})
        next.report?.let{p->notice.text="Actual report page ${p.offset}: entries ${p.entries.size}/${p.totalEntries}; skips ${p.skipped.size}/${p.totalSkipped}; metadata losses ${p.losses.size}/${p.totalLosses}; ${p.regularBytes} regular bytes. Tap output for report; no publication inferred."}
        next.nativeReport?.let{p->notice.text="Prepared tree ${visible(p.rootName)} · page ${p.offset}: target intents ${p.entries.size}/${p.totalEntries}; skips ${p.skipped.size}/${p.totalSkipped}; known source losses ${p.losses.size}/${p.totalLosses}; ${p.regularBytes} regular bytes. Original provenance retained; target metadata and publication are separate results."}
    }
    override fun onStart(){super.onStart();attached=true;val h=handle?:return;delivery=LatestDelivery({task->main.post{task()}},{next->if(attached&&!isDestroyed&&!isFinishing)render(next)});val target=delivery!!;collector=io.launch{model.states.collect{it[h]?.let(target::offer)}}}
    override fun onStop(){attached=false;delivery?.close();delivery=null;collector?.cancel();collector=null;dialogs.toList().forEach{it.dismiss()};if(::password.isInitialized)password.clearOwnedView();super.onStop()}
    override fun onSaveInstanceState(outState:Bundle){handle?.let{outState.putString(EXTRA_HANDLE,it.value)};super.onSaveInstanceState(outState)}
    private fun closeScreen(){if(closing)return;val h=handle;if(h==null){finish();return};confirm("Close this screen?","Cancel/join this screen's actions. Application sessions/outputs/jobs stay retained; release individual owners explicitly. Failed concrete reader cleanup blocks screen release."){closing=true;password.clearOwnedView();io.launch{val result=model.close(h);main.post{closing=false;if(result is Outcome.Success)finish()else outcome(result)}}}}
    override fun onDestroy(){delivery?.close();collector?.cancel();dialogs.toList().forEach{it.dismiss()};if(::password.isInitialized)password.clearOwnedView();onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back);io.cancel();super.onDestroy()}
}
