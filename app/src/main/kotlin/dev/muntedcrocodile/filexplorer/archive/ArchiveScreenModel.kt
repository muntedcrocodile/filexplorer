package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID

/** Retains actual runtime owners across both dispatch and enclosing withServices await.
 * Construction is inert. All action inputs are frozen before a lazy IO job is admitted. */
class ArchiveScreenModel(private val owner:ApplicationRuntimeOwner) {
    companion object { const val MAX_SCREENS=4;const val MAX_ACTIONS=8;const val MAX_HISTORY=32;const val MAX_ROWS=2000;const val MAX_ROW_UNITS=2097152L;const val MAX_SELECTED=256;const val MAX_PREVIEW=65536;const val REPORT_PAGE=100 }
    private class Screen(val runtime:ApplicationRuntime,var state:ArchiveScreenSnapshot) {
        val actions=linkedMapOf<ArchiveActionHandle,Action>()
        val selections=linkedMapOf<ArchiveSelectionHandle,ArchiveSelection>()
        val readers=linkedMapOf<ArchiveReaderCleanupHandle,Pair<ArchiveReaderAttention,ContentReader>>()
        var generation=0L;@Volatile var closing=false;lateinit var observer:Job
    }
    private class Action(val screen:Screen,var state:ArchiveActionSnapshot,val input:AutoCloseable?,val localCleanup:(suspend(Action)->Unit)?=null) { val admittedSession=screen.state.form.session;val admittedSelection=screen.state.form.selection; lateinit var job:Job;var recorded=false }
    private class Failed(val failure:Failure):Exception()
    private class Bound:Exception()
    private val lock=Any();private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val screens=linkedMapOf<ArchiveScreenHandle,Screen>();private var opening=0;private var active=0;private var readerOpenings=0;private var closed=false
    private val mutable=MutableStateFlow<Map<ArchiveScreenHandle,ArchiveScreenSnapshot>>(emptyMap())
    val states:StateFlow<Map<ArchiveScreenHandle,ArchiveScreenSnapshot>> = mutable.asStateFlow()
    private fun id()=UUID.randomUUID().toString()
    private fun failure(code:FailureCode,message:String)=Failure(code,message)
    private fun <T> value(result:Outcome<T>):T=when(result){is Outcome.Success->result.value;is Outcome.Failed->throw Failed(result.failure.copy(message="Requested archive operation refused; original state retained"))}
    private fun publish(){mutable.value=java.util.Collections.unmodifiableMap(screens.mapValues{it.value.state})}
    private fun update(s:Screen,change:(ArchiveScreenSnapshot)->ArchiveScreenSnapshot)=synchronized(lock){if(screens[s.state.id]===s){s.state=change(s.state);publish()}}
    private fun action(a:Action,change:(ArchiveActionSnapshot)->ArchiveActionSnapshot)=synchronized(lock){a.state=change(a.state);update(a.screen){it.copy(actions=frozen(a.screen.actions.values.map{it.state}))}}
    /** No archive content acquisition. Preparation records the chosen original source/binding. */
    suspend fun prepare(source:SourceObject?=null,creation:List<CreationSource> = emptyList(),destination:DirectoryBinding?=null):Outcome<ArchiveScreenHandle> {
        val input:SourceObject?;val sources:List<CreationSource>;val binding:DirectoryBinding?
        try { input=source?.ownedArchiveSource();sources=frozen(frozen(creation,MAX_SELECTED).map{require(it.rawName.length in 1..4096);it.copy(source=it.source.ownedArchiveSource())});require(sources.sumOf{archiveSourceUnits(it.source)+it.rawName.length}<=MAX_ROW_UNITS);binding=destination?.ownedArchiveBinding() }
        catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT,"Bounded original sources and explicit binding required"))}
        currentCoroutineContext().ensureActive()
        synchronized(lock){if(closed||screens.size+opening>=MAX_SCREENS)return Outcome.Failed(failure(FailureCode.UNSUPPORTED,"Close an owned archive screen first"));opening++}
        try { return withContext(Dispatchers.IO){
            val configuration=owner.state.value.configuration?:RuntimeConfiguration()
            val runtime=value(owner.open(configuration))
            synchronized(lock){
                if(closed)return@synchronized Outcome.Failed(failure(FailureCode.DISCONNECTED,"Archive screens closed"))
                val handle=ArchiveScreenHandle(id());val s=Screen(runtime,ArchiveScreenSnapshot(handle,configuration.archives,configuration.jobs.mutationGuarantee,source=input,creation=sources,destination=binding))
                s.observer=scope.launch(start=CoroutineStart.LAZY){
                    try { runtime.withServices{awaitCancellation()} }
                    catch(_:CancellationException){if(!s.closing)update(s){it.copy(runtimeAvailable=false,failure=failure(FailureCode.DISCONNECTED,"Original runtime stopped; reopen explicitly"))}}
                    catch(_:Exception){if(!s.closing)update(s){it.copy(runtimeAvailable=false,failure=failure(FailureCode.DISCONNECTED,"Original runtime unavailable"))}}
                }
                screens[handle]=s;publish();s.observer.start();Outcome.Success(handle)
            }
        } }catch(e:CancellationException){throw e}catch(_:Exception){return Outcome.Failed(failure(FailureCode.IO,"Requested private runtime unavailable; no alternate store"))}
        finally{synchronized(lock){opening--}}
    }
    fun setForm(handle:ArchiveScreenHandle,form:ArchiveForm):Outcome<Unit> {
        val selected=try{require(form.creationFormat!=ArchiveFormat.SEVEN_Z&&form.outputName.length in 1..255&&form.extractionName.length in 1..255&&form.previewMaximum.length<=12&&form.selectedRows.size<=MAX_SELECTED);form.copy(selectedRows=frozen(form.selectedRows,MAX_SELECTED))}
        catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT,"Archive form bound reached"))}
        return synchronized(lock){val s=screens[handle]?:return@synchronized Outcome.Failed(failure(FailureCode.NOT_FOUND,"Screen unavailable"));if(s.closing)return@synchronized Outcome.Failed(failure(FailureCode.DISCONNECTED,"Screen closing"));update(s){it.copy(form=selected)};Outcome.Success(Unit)}
    }
    fun renameCreationInput(handle:ArchiveScreenHandle,original:CreationSource,rawName:String):Outcome<Unit> = synchronized(lock){
        val s=screens[handle]?:return@synchronized Outcome.Failed(failure(FailureCode.NOT_FOUND,"Screen unavailable"))
        val index=s.state.creation.indexOf(original)
        if(s.closing||index<0||rawName.length !in 1..4096)return@synchronized Outcome.Failed(failure(FailureCode.CHANGED,"Original selected source/name unavailable"))
        val replacement=frozen(s.state.creation.mapIndexed{i,v->if(i==index)v.copy(rawName=rawName)else v})
        if(replacement.sumOf{it.rawName.length+archiveSourceUnits(it.source)}>MAX_ROW_UNITS)return@synchronized Outcome.Failed(failure(FailureCode.UNSUPPORTED,"Creation source bound reached"))
        update(s){it.copy(creation=replacement)};Outcome.Success(Unit)
    }
    private fun submit(handle:ArchiveScreenHandle,kind:ArchiveActionKind,freeze:()->AutoCloseable?={null},localCleanup:(suspend(Action)->Unit)?=null,work:suspend RuntimeServices.(Action)->Unit):Outcome<ArchiveActionHandle> = synchronized(lock){
        val s=screens[handle]?:return@synchronized Outcome.Failed(failure(FailureCode.NOT_FOUND,"Exact archive screen unavailable"))
        if(closed||s.closing||(!s.state.runtimeAvailable&&localCleanup==null))return@synchronized Outcome.Failed(failure(FailureCode.DISCONNECTED,"Original archive runtime unavailable"))
        if(active>=MAX_ACTIONS||s.actions.values.any{it.state.active})return@synchronized Outcome.Failed(failure(FailureCode.CONFLICT,"Wait for or cancel the current archive action"))
        if(s.actions.size>=MAX_HISTORY){val old=s.actions.entries.firstOrNull{!it.value.state.active&&it.value.state.phase!=ArchiveActionPhase.NEEDS_ATTENTION};if(old==null)return@synchronized Outcome.Failed(failure(FailureCode.UNSUPPORTED,"Retained archive attention bound reached"));s.actions.remove(old.key)}
        val input=try{freeze()}catch(_:Exception){return@synchronized Outcome.Failed(failure(FailureCode.INVALID_INPUT,"Invalid bounded archive inputs"))}
        val a=Action(s,ArchiveActionSnapshot(ArchiveActionHandle(id()),kind),input,localCleanup)
        a.job=scope.launch(start=CoroutineStart.LAZY){execute(a,work)};active++;s.actions[a.state.id]=a;action(a){it}
        a.job.invokeOnCompletion{input?.close();synchronized(lock){active--;if(!a.recorded&&a.job.isCancelled)action(a){it.copy(phase=ArchiveActionPhase.CANCELLED)};action(a){it.copy(active=false)}}}
        a.job.start();Outcome.Success(a.state.id)
    }
    private fun record(a:Action,change:(ArchiveActionSnapshot)->ArchiveActionSnapshot={it}) { synchronized(lock){a.recorded=true;action(a){change(it).copy(phase=ArchiveActionPhase.SUCCEEDED)}} }
    private fun failed(a:Action,e:Exception) {
        synchronized(lock){
            if(a.recorded){if(a.state.phase==ArchiveActionPhase.SUCCEEDED)update(a.screen){it.copy(failure=failure(FailureCode.IO,"Actual action result retained; follow-up display failed. Refresh custody explicitly"))};return}
            a.recorded=true
            val code=(e as? ArchiveException)?.code
            val f=when(e){is Failed->e.failure;is RuntimeUnavailable->failure(FailureCode.DISCONNECTED,"Original runtime unavailable");is IllegalArgumentException->failure(FailureCode.INVALID_INPUT,"Invalid frozen archive request");else->failure(FailureCode.IO,"Archive operation failed; inspect actual retained owners before retry")}
            val attention=a.state.kind==ArchiveActionKind.SUBMIT||code==ArchiveCode.ATTENTION||f.code==FailureCode.AMBIGUOUS_OUTCOME
            action(a){it.copy(phase=if(attention)ArchiveActionPhase.NEEDS_ATTENTION else ArchiveActionPhase.FAILED,code=code,failure=if(code==null)f else null)}
        }
    }
    private suspend fun execute(a:Action,work:suspend RuntimeServices.(Action)->Unit) {
        try {
            action(a){it.copy(phase=ArchiveActionPhase.RUNNING)}
            // Exact retained CLOSE only: no new read/service borrowing/reopen after runtime stop.
            if(a.localCleanup!=null){a.localCleanup(a);record(a);return}
            a.screen.runtime.withServices {
                try { work(a);if(!a.recorded)record(a) }
                catch(e:CancellationException){throw e}catch(e:Exception){failed(a,e);throw e}
            }
        }catch(_:CancellationException){if(!synchronized(lock){a.recorded})action(a){it.copy(phase=if(it.kind==ArchiveActionKind.SUBMIT)ArchiveActionPhase.NEEDS_ATTENTION else ArchiveActionPhase.CANCELLED,failure=failure(FailureCode.CANCELLED,"Cancelled; actual registered owners/admissions remain discoverable"))}}
        catch(e:Exception){failed(a,e)}
    }
    private fun chosen(s:Screen,row:ArchiveRowHandle):ArchiveRow = synchronized(lock){
        val view=s.state.sessions.singleOrNull{it.session==row.session&&it.generation==row.generation}?:throw Failed(failure(FailureCode.CHANGED,"Producing archive listing changed"))
        view.rows.singleOrNull{it.handle==row}?:throw Failed(failure(FailureCode.CHANGED,"Exact produced row unavailable"))
    }
    private suspend fun RuntimeServices.member(session:String,location:Location.Archive):ArchiveMember=archives.withSession(session){
        var found:ArchiveMember?=null;list{if(it.location==location)found=it};found?:throw ArchiveException(ArchiveCode.INVALID)
    }
    private fun rowUnits(e:DirectoryEntry):Long {
        fun units(m:Metadata<*>):Long=64+(if(m is Metadata.Synthetic)m.explanation.length.toLong()else 0)+when(val raw=m.valueOrNull()){is String->raw.length.toLong();is Principal->raw.name?.length?.toLong()?:0;else->64}
        val m=e.metadata
        return archiveSourceUnits(SourceObject(e.location,e.evidence))+e.rawName.length+listOf(m.type,m.mode,m.linkCount,m.owner,m.group,m.sizeBytes,m.modified,m.accessed,m.changed,m.created,m.symlinkTarget,m.resolvedLocalPath,m.inode,m.device,m.allocatedBlocks).sumOf(::units)
    }
    private suspend fun RuntimeServices.attach(s:Screen,session:String,parent:String?=null,admitted:String?=s.state.form.session) {
        val info=archives.withSession(session){Triple(format,container,frozen(acquisitionChain))}
        val root=archives.withView(session){(it as ArchiveWorkspace).root}
        synchronized(lock){if(s.state.sessions.none{it.session==session})update(s){it.copy(sessions=frozen(it.sessions+ArchiveBrowseSnapshot(session,info.first,root,root,++s.generation,acquisitions=info.third,parentSession=parent)),form=if(it.form.session==admitted)it.form.copy(session=session)else it.form)}}
    }
    private suspend fun RuntimeServices.listInto(s:Screen,session:String,location:Location.Archive) {
        val original=s.state.sessions.singleOrNull{it.session==session}?:throw ArchiveException(ArchiveCode.INVALID)
        val generation=synchronized(lock){++s.generation};val rows=ArrayList<ArchiveRow>();var units=0L;var incomplete:Failure?=null
        fun publishRows(complete:Boolean){update(s){state->state.copy(sessions=frozen(state.sessions.map{if(it.session==session)original.copy(location=location,generation=generation,rows=frozen(rows),complete=complete,failure=incomplete)else it}))}}
        publishRows(false)
        try {
            archives.withView(session){view->
                value(view.inspect(location))
                val result=view.list(location){event->when(event){
                    is ListingEvent.Entries->{for(entry in event.entries){currentCoroutineContext().ensureActive();val cost=rowUnits(entry);if(rows.size>=MAX_ROWS||cost>MAX_ROW_UNITS-units)throw Bound();units+=cost;rows+=ArchiveRow(ArchiveRowHandle(session,generation,rows.size),entry.copy(metadata=entry.metadata.copy(),evidence=entry.evidence.copy()))};publishRows(false)}
                    is ListingEvent.Incomplete->{incomplete=event.failure.copy(message="Archive listing incomplete")}
                    is ListingEvent.Totals->Unit
                }}
                if(result is Outcome.Failed)incomplete=result.failure.copy(message="Archive listing stopped")
            }
            publishRows(incomplete==null)
        }catch(_:Bound){incomplete=failure(FailureCode.UNSUPPORTED,"Display bound reached; retained rows are partial");publishRows(false)}
        catch(e:CancellationException){incomplete=failure(FailureCode.CANCELLED,"Listing cancelled; retained rows are partial");publishRows(false);throw e}
        catch(e:Exception){incomplete=failure(FailureCode.IO,"Listing failed; retained rows are partial");publishRows(false);throw e}
    }
    private fun strong(source:SourceObject)=!source.expected.objectToken.isNullOrBlank()&&!source.expected.revisionToken.isNullOrBlank()
    fun open(handle:ArchiveScreenHandle,options:ArchiveOpenOptions,password:CharArray?=null):Outcome<ArchiveActionHandle> {
        val source=synchronized(lock){screens[handle]?.state?.source}?:return Outcome.Failed(failure(FailureCode.NOT_FOUND,"Original chosen SourceObject required"))
        val maximum=synchronized(lock){screens[handle]?.state?.limits?.compressedBytes}?:return Outcome.Failed(failure(FailureCode.NOT_FOUND,"Screen unavailable"))
        val declared=source.expected.sizeBytes.valueOrNull()
        if(declared!=null&&(declared<0||declared>maximum))return Outcome.Failed(failure(FailureCode.UNSUPPORTED,"Original observed container size exceeds staging budget; no content read started"))
        return submit(handle,ArchiveActionKind.OPEN,freeze={require(strong(source)||options.consent==ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING);ArchivePassword(password)}){a->
            val actual=value(files.inspect(source.location));if(actual.location!=source.location||actual.evidence!=source.expected)throw ArchiveException(ArchiveCode.SOURCE_FAILED)
            val pass=(a.input as ArchivePassword).copy()
            val acquired=try{archives.open(source.location,source.expected,options.format,options.consent,pass)}finally{pass?.fill('\u0000')}
            record(a){it.copy(session=acquired)};attach(a.screen,acquired,admitted=a.admittedSession);listInto(a.screen,acquired,a.screen.state.sessions.single{it.session==acquired}.root)
        }
    }
    fun discoverSession(handle:ArchiveScreenHandle,session:String)=submit(handle,ArchiveActionKind.LIST){a->
        require(archives.ownedResources().any{it.id==session&&it.kind==OwnedArchiveKind.SESSION});attach(a.screen,session);listInto(a.screen,session,a.screen.state.sessions.single{it.session==session}.root)
    }
    fun list(handle:ArchiveScreenHandle,row:ArchiveRowHandle)=submit(handle,ArchiveActionKind.LIST){a->val selected=chosen(a.screen,row);require(selected.entry.metadata.type.valueOrNull()==EntryType.DIRECTORY);listInto(a.screen,row.session,selected.entry.location as Location.Archive)}
    fun parent(handle:ArchiveScreenHandle,session:String)=submit(handle,ArchiveActionKind.PARENT){a->
        val view=a.screen.state.sessions.single{it.session==session}
        when(val p=archives.withView(session){value(it.parent(view.location))}){is ParentNavigation.Available->listInto(a.screen,session,p.location as Location.Archive);is ParentNavigation.Boundary->throw Failed(failure(FailureCode.UNSUPPORTED,"Explicit archive root boundary; no fabricated container parent"))}
    }
    fun select(handle:ArchiveScreenHandle,rows:List<ArchiveRowHandle>):Outcome<ArchiveActionHandle> {
        val frozen=rows.take(MAX_SELECTED+1).toList()
        return submit(handle,ArchiveActionKind.SELECT,freeze={require(frozen.size in 1..MAX_SELECTED&&frozen.distinct().size==frozen.size);null}){a->
            val selected=frozen.map{chosen(a.screen,it)};val session=selected.first().handle.session;require(selected.all{it.handle.session==session})
            storeSelection(a,session,archives.selectForExtraction(session,selected.map{it.entry.location as Location.Archive}))
        }
    }
    fun selectAll(handle:ArchiveScreenHandle,session:String)=submit(handle,ArchiveActionKind.SELECT){a->
        val root=a.screen.state.sessions.single{it.session==session}.root;storeSelection(a,session,archives.selectForExtraction(session,listOf(root)))
    }
    private fun storeSelection(a:Action,session:String,selection:ArchiveSelection) {synchronized(lock){require(a.screen.selections.size<8);val id=ArchiveSelectionHandle(id());a.screen.selections[id]=selection;update(a.screen){it.copy(selections=frozen(it.selections+ArchiveSelectionSnapshot(id,session,frozen(selection.locations))),form=if(it.form.selection==a.admittedSelection)it.form.copy(selection=id)else it.form)};record(a){it.copy(selection=id)}}}
    fun releaseSelection(handle:ArchiveScreenHandle,selection:ArchiveSelectionHandle):Outcome<Unit> = synchronized(lock){
        val s=screens[handle]?:return@synchronized Outcome.Failed(failure(FailureCode.NOT_FOUND,"Screen unavailable"));if(s.selections.remove(selection)==null)return@synchronized Outcome.Failed(failure(FailureCode.NOT_FOUND,"Selection unavailable"));update(s){it.copy(selections=frozen(it.selections.filter{v->v.id!=selection}))};Outcome.Success(Unit)
    }
    fun extract(handle:ArchiveScreenHandle,selection:ArchiveSelectionHandle,outputName:String,options:ExtractionOptions,consent:ArchiveConsent):Outcome<ArchiveActionHandle> {
        val frozenOptions=options.copy()
        val selected=synchronized(lock){val screen=screens[handle];val chosen=screen?.selections?.get(selection);val session=screen?.state?.selections?.singleOrNull{it.id==selection}?.session;if(chosen!=null&&session!=null)chosen to session else null}
            ?:return Outcome.Failed(failure(FailureCode.NOT_FOUND,"Original issued selection unavailable"))
        return submit(handle,ArchiveActionKind.EXTRACT,freeze={require(outputName.length in 1..255);null}){a->
        val output=archives.extract(selected.second,selected.first,outputName,frozenOptions,consent);record(a){it.copy(output=output)};reportInto(a.screen,output,0)
        }
    }
    fun create(handle:ArchiveScreenHandle,plan:ArchiveCreationPlan,password:CharArray?=null):Outcome<ArchiveActionHandle> {
        val input=try{plan.owned()}catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT,"Bounded regular sources and explicit generated-metadata loss acknowledgement required"))}
        return submit(handle,ArchiveActionKind.CREATE,freeze={require(strongSources(input)||input.consent==ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING);ArchivePassword(password)}){a->
            val pass=(a.input as ArchivePassword).copy();val output=try{archives.create(input.inputs,input.format,input.outputName,input.consent,pass)}finally{pass?.fill('\u0000')}
            record(a){it.copy(output=output)}
        }
    }
    private fun strongSources(plan:ArchiveCreationPlan)=plan.inputs.all{strong(it.source)}
    fun nested(handle:ArchiveScreenHandle,row:ArchiveRowHandle,options:ArchiveOpenOptions,password:CharArray?=null)=submit(handle,ArchiveActionKind.NESTED,freeze={ArchivePassword(password)}){a->
        val selected=chosen(a.screen,row)
        fun depth(location:Location):Int=if(location is Location.Archive)1+depth(location.container)else 0
        require(depth(selected.entry.location)<8)
        val member=member(row.session,selected.entry.location as Location.Archive);val pass=(a.input as ArchivePassword).copy()
        val child=try{archives.openNested(row.session,member,options.format,options.consent,pass)}finally{pass?.fill('\u0000')}
        record(a){it.copy(session=child)};attach(a.screen,child,row.session,a.admittedSession);listInto(a.screen,child,a.screen.state.sessions.single{it.session==child}.root)
    }
    fun materialize(handle:ArchiveScreenHandle,row:ArchiveRowHandle)=submit(handle,ArchiveActionKind.MATERIALIZE){a->
        val selected=chosen(a.screen,row);val output=archives.materialize(row.session,member(row.session,selected.entry.location as Location.Archive));record(a){it.copy(output=output)}
    }
    private suspend fun RuntimeServices.reportInto(s:Screen,output:String,offset:Int) {
        require(offset>=0)
        when(val native=archives.nativeTreeReport(output)){
            is Outcome.Success->{
                val report=native.value
                val entries=frozen(report.targetMetadata.drop(offset).take(REPORT_PAGE))
                val skipped=frozen(report.skipped.drop(offset).take(REPORT_PAGE));val losses=frozen(report.knownSourceLosses.drop(offset).take(REPORT_PAGE))
                val origins=frozen(report.sourceOrigins,8)
                require(entries.sumOf{(it.archiveLocation?.memberPath?.length?:0).toLong()+it.archiveMetadata.toString().length+4096}+
                    skipped.sumOf{it.location.memberPath.length.toLong()+1024}+losses.sumOf{it.location.memberPath.length.toLong()+1024}+
                    origins.sumOf{when(it){is ArchiveSourceOrigin.Strict->archiveSourceUnits(it.request.source)
                        is ArchiveSourceOrigin.Observed->it.request.source.expected.toString().length.toLong()+it.request.source.location.toString().length
                        is ArchiveSourceOrigin.Member->archiveSourceUnits(it.privateSource)+it.member.location.memberPath.length}}<=MAX_ROW_UNITS)
                update(s){it.copy(report=null,nativeReport=ArchiveNativeReportPage(output,offset,report.targetMetadata.size,
                    report.skipped.size,report.knownSourceLosses.size,report.rootName,entries,skipped,losses,report.regularBytes,report.options.copy(),origins))}
                return
            }
            is Outcome.Failed->if(native.failure.code!=FailureCode.UNSUPPORTED)throw Failed(native.failure)
        }
        // Only an explicit legacy Unsupported selects the historical report path.
        // Unknown/malformed Native knowledge cannot become a legacy success.
        val report=archives.extractionReport(output)
        val entries=frozen(report.entries.drop(offset).take(REPORT_PAGE));val skipped=frozen(report.skipped.drop(offset).take(REPORT_PAGE));val losses=frozen(report.metadataLosses.drop(offset).take(REPORT_PAGE))
        require(entries.sumOf{it.location.memberPath.length.toLong()+2048}+skipped.sumOf{it.location.memberPath.length.toLong()+1024}+losses.sumOf{it.location.memberPath.length.toLong()+1024}<=MAX_ROW_UNITS)
        update(s){it.copy(report=ArchiveReportPage(output,offset,report.entries.size,report.skipped.size,report.metadataLosses.size,entries,skipped,losses,report.regularBytes,report.options,frozen(report.acquisitionChain)),nativeReport=null)}
    }
    fun report(handle:ArchiveScreenHandle,output:String,offset:Int=0)=submit(handle,ArchiveActionKind.REFRESH){a->reportInto(a.screen,output,offset)}
    /** Whole member materialization consent is independent of this prefix read cap. */
    fun preview(handle:ArchiveScreenHandle,row:ArchiveRowHandle,maxObservedBytes:Int,format:ArchivePreviewFormat,
        confirmWholeMemberMaterialization:Boolean)=submit(handle,ArchiveActionKind.PREVIEW,freeze={
        require(confirmWholeMemberMaterialization&&maxObservedBytes in 1..MAX_PREVIEW)
        require(format!=ArchivePreviewFormat.HEX||maxObservedBytes<=43690)
        require(screens.values.sumOf{it.readers.size}+readerOpenings<4);readerOpenings++
        AutoCloseable{synchronized(lock){readerOpenings--}}
    }){a->
        val selected=chosen(a.screen,row);require(selected.entry.metadata.type.valueOrNull()==EntryType.REGULAR_FILE)
        val output=object:ByteArrayOutputStream(){fun wipe(){buf.fill(0);reset()}};var reader:ContentReader?=null;var primary:Throwable?=null;var eof=false
        try {
            archives.withView(row.session){view->
                try {
                    reader=value(view.openRead(selected.entry.location,selected.entry.evidence,0))
                    val buffer=ByteArray(minOf(8192,maxObservedBytes))
                    while(output.size()<maxObservedBytes){
                        currentCoroutineContext().ensureActive();val allowed=minOf(buffer.size,maxObservedBytes-output.size())
                        val n=reader!!.read(buffer,0,allowed)
                        if(n != -1&&n !in 1..allowed)throw ArchiveException(ArchiveCode.SOURCE_FAILED)
                        if(n == -1){eof=true;break};output.write(buffer,0,n)
                    }
                }catch(t:Throwable){primary=t;throw t}
                finally {
                    withContext(NonCancellable+Dispatchers.IO){
                        try{reader?.closeContent()}catch(closeFailure:Exception){
                            val held=reader!!;val id=ArchiveReaderCleanupHandle(id())
                            synchronized(lock){val attention=ArchiveReaderAttention(id,row.session,selected.entry.location as Location.Archive);a.screen.readers[id]=attention to held;update(a.screen){it.copy(readerAttention=frozen(a.screen.readers.values.map{it.first}))}}
                            val safe=ArchiveException(ArchiveCode.ATTENTION)
                            if(primary!=null)primary!!.addSuppressed(safe)else if(closeFailure is CancellationException){closeFailure.addSuppressed(safe);throw closeFailure}else throw safe
                        }
                    }
                }
            }
            val bytes=output.toByteArray()
            val text=try{when(format){
                ArchivePreviewFormat.HEX->bytes.joinToString(" "){"%02x".format(it)}
                ArchivePreviewFormat.UTF8->{
                    val decoder=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                    val result=java.nio.CharBuffer.allocate(bytes.size+1)
                    val decoded=decoder.decode(ByteBuffer.wrap(bytes),result,eof);if(decoded.isError)throw ArchiveException(ArchiveCode.UNSUPPORTED)
                    if(eof){val flushed=decoder.flush(result);if(flushed.isError)throw ArchiveException(ArchiveCode.UNSUPPORTED)}
                    result.flip();result.toString()
                }
            }}finally{bytes.fill(0)}
            update(a.screen){it.copy(preview=ArchivePreview(row,selected.entry.location as Location.Archive,format,output.size(),text,eof))}
        }finally{output.wipe()}
    }
    fun retryReaderCleanup(handle:ArchiveScreenHandle,cleanup:ArchiveReaderCleanupHandle)=submit(handle,ArchiveActionKind.RETRY_CLEANUP,localCleanup={a->
        val concrete=synchronized(lock){a.screen.readers[cleanup]}?:throw ArchiveException(ArchiveCode.INVALID)
        withContext(NonCancellable+Dispatchers.IO){try{concrete.second.closeContent()}catch(e:CancellationException){e.addSuppressed(ArchiveException(ArchiveCode.ATTENTION));throw e}catch(_:Exception){throw ArchiveException(ArchiveCode.ATTENTION)}}
        synchronized(lock){a.screen.readers.remove(cleanup);update(a.screen){it.copy(readerAttention=frozen(a.screen.readers.values.map{it.first}))}}
    }){ }
    fun submitCopy(handle:ArchiveScreenHandle,output:String,binding:DirectoryBinding):Outcome<ArchiveActionHandle> {
        val chosen=try{binding.ownedArchiveBinding()}catch(_:Exception){return Outcome.Failed(failure(FailureCode.INVALID_INPUT,"Exact chosen destination binding required"))}
        return submit(handle,ArchiveActionKind.SUBMIT,freeze={require(UUID.fromString(output).toString()==output);null}){a->action(a){it.copy(output=output)};val actual=value(archives.submitCopy(output,chosen.parent.location,chosen));record(a){it.copy(output=output,job=actual)}}
    }
    fun reconcile(handle:ArchiveScreenHandle,output:String)=submit(handle,ArchiveActionKind.RECONCILE){a->archives.reconcile(output).let(::value);custody(a.screen)}
    fun releaseOutput(handle:ArchiveScreenHandle,output:String,completed:Boolean=false)=submit(handle,ArchiveActionKind.RELEASE){a->value(if(completed)archives.releaseCompleted(output)else archives.releaseUnsubmitted(output));record(a){it.copy(output=output)};custody(a.screen)}
    fun retryCleanup(handle:ArchiveScreenHandle,cleanup:ArchiveCleanupId)=submit(handle,ArchiveActionKind.RETRY_CLEANUP){a->value(archives.retryCleanup(cleanup));custody(a.screen)}
    fun closeSession(handle:ArchiveScreenHandle,session:String)=submit(handle,ArchiveActionKind.CLOSE_SESSION){a->
        require(archives.ownedResources().any{it.id==session&&it.kind==OwnedArchiveKind.SESSION});archives.closeSession(session)
        synchronized(lock){val removed=a.screen.state.selections.filter{it.session==session}.map{it.id};removed.forEach{a.screen.selections.remove(it)};update(a.screen){it.copy(sessions=frozen(it.sessions.filter{v->v.session!=session}),selections=frozen(it.selections.filter{v->v.session!=session}))}}
        record(a){it.copy(session=session)};custody(a.screen)
    }
    private suspend fun RuntimeServices.custody(s:Screen) {
        val resources=frozen(archives.ownedResources());val admissions=frozen(archives.retained().map{r->r.copy(request=r.request.copy(sources=frozen(r.request.sources),expectedDestinationDirectory=r.request.expectedDestinationDirectory?.ownedArchiveBinding()))})
        val ids=admissions.mapNotNull{it.job}.toSet();val actualJobs=value(files.jobs()).filter{it.id in ids}
        var units=0L
        val jobs=frozen(actualJobs.map{j->
            val items=frozen(j.items.take(128).map{i->
                units+=1024+(i.destination?.let{archiveSourceUnits(SourceObject(it,ObjectEvidence(null,null)))}?:0)+i.failures.sumOf{it.message.length.toLong()}+i.metadataLosses.sumOf{it.length.toLong()}
                require(units<=4194304)
                ArchiveItemReport(i.id,i.state,i.destination,i.checkpoint?.verification,frozen(i.failures.map{it.copy()}),frozen(i.metadataLosses))
            });ArchiveJobReport(j.id,j.state,j.items.size,items)
        })
        val cleanup=frozen(archives.cleanupAttention())
        update(s){it.copy(resources=resources,admissions=admissions,cleanup=cleanup,jobs=jobs,blocked=archives.reconciliationRequired,poisoned=archives.retentionPoisoned)}
    }
    fun refresh(handle:ArchiveScreenHandle)=submit(handle,ArchiveActionKind.REFRESH){a->custody(a.screen)}
    fun requestCancel(handle:ArchiveScreenHandle,id:ArchiveActionHandle):Outcome<Unit> = synchronized(lock){
        val a=screens[handle]?.actions?.get(id)?:return@synchronized Outcome.Failed(failure(FailureCode.NOT_FOUND,"Actual action unavailable"));a.job.cancel();action(a){it.copy(cancellationRequested=true)};Outcome.Success(Unit)
    }
    suspend fun cancel(handle:ArchiveScreenHandle,id:ArchiveActionHandle):Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){val a=synchronized(lock){screens[handle]?.actions?.get(id)}?:return@withContext Outcome.Failed(failure(FailureCode.NOT_FOUND,"Actual action unavailable"));requestCancel(handle,id);a.job.join();Outcome.Success(Unit)}
    /** Screen release never silently releases Application sessions/outputs or submitted jobs. */
    suspend fun close(handle:ArchiveScreenHandle):Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){
        val s=synchronized(lock){screens[handle]?.also{it.closing=true}}?:return@withContext Outcome.Failed(failure(FailureCode.NOT_FOUND,"Screen unavailable"))
        synchronized(lock){s.actions.values.map{it.job}}.also{it.forEach{job->job.cancel()};it.joinAll()}
        if(synchronized(lock){s.readers.isNotEmpty()}){s.closing=false;return@withContext Outcome.Failed(failure(FailureCode.AMBIGUOUS_OUTCOME,"Concrete reader cleanup still held; inspect/retry before releasing this screen"))}
        s.observer.cancelAndJoin()
        synchronized(lock){screens.remove(handle);publish()};Outcome.Success(Unit)
    }
}
