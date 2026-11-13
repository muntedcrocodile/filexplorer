package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections
import java.util.IdentityHashMap

enum class ArchiveNativePhase { OPENING, OPEN, CLOSING, CLOSED }
class ArchiveNativeCustodyFact internal constructor(val id:String,val phase:ArchiveNativePhase,
    origins:List<ArchiveSourceOrigin>,val pendingCodecs:Int,val independentOutputs:Int,val nestedSessions:Int){
    val origins:List<ArchiveSourceOrigin> = Collections.unmodifiableList(ArrayList(origins))
    override fun toString()="ArchiveNativeCustodyFact(phase=$phase, codecs=$pendingCodecs, outputs=$independentOutputs)"
}
class ArchiveNativeCustodySnapshot internal constructor(entries:List<ArchiveNativeCustodyFact>,val truncated:Boolean){
    val entries:List<ArchiveNativeCustodyFact> = Collections.unmodifiableList(ArrayList(entries))
}

/** Native source/codec/output composition. There is no Path/File opener or legacy
 * fallback. Original source provenance survives the positive private staging object. */
internal class NativeArchiveSession private constructor(private val delegate:FileWorkspace,
    private val pool:ArchivePrivateContents,private val staged:ArchiveStagedSource,
    override val format:ArchiveFormat,private val password:CharArray?,override val container:Location,
    private val ancestors:List<ArchiveSourceOrigin> = emptyList()):ArchiveSession(),AsyncContentClose {
    private val mutex=Mutex();private val lock=Any();private val content=ArchiveContentOwners()
    private val id=java.util.UUID.randomUUID().toString()
    private val outputs=IdentityHashMap<NativePrivateArchiveOutput,Unit>()
    private val children=IdentityHashMap<NativeArchiveSession,Unit>()
    private val ownedChildren=IdentityHashMap<NativeNestedArchiveSession,Unit>()
    private val treeStages=IdentityHashMap<ArchivePrivateTreeStage,Unit>()
    private var codecs:OwnedArchiveCodecs?=null;private var sourceSeal:PrivateContentSeal?=null
    private var rows:List<ArchiveMember> = emptyList();private var ready=false;private var stopped=false;private var disposed=false
    private var expanded=0L;private var expandedPoisoned=false
    private val budget=staged.budget
    internal fun positivelyClosed()=synchronized(lock){disposed}
    internal fun fact():ArchiveNativeCustodyFact=synchronized(lock){ArchiveNativeCustodyFact(id,
        if(disposed)ArchiveNativePhase.CLOSED else if(stopped)ArchiveNativePhase.CLOSING else if(ready)ArchiveNativePhase.OPEN else ArchiveNativePhase.OPENING,
        sourceOrigins,codecs?.pendingCount()?:0,outputs.size+treeStages.size,children.size+ownedChildren.size)}
    override val sourceOrigins:List<ArchiveSourceOrigin> get()=Collections.unmodifiableList(ancestors+staged.origin)
    override val acquisitionChain:List<ArchiveAcquisition> get()=sourceOrigins.map{when(it){
        is ArchiveSourceOrigin.Strict->ArchiveAcquisition(it.request.source.location,it.request.source.expected)
        is ArchiveSourceOrigin.Observed->ArchiveAcquisition(it.request.source.location,it.request.source.expected.evidence)
        is ArchiveSourceOrigin.Member->ArchiveAcquisition(it.member.location,null)
    }}
    companion object {
        suspend fun openStrict(workspace:FileWorkspace,pool:ArchivePrivateContents,limits:ArchiveLimits,
            request:StrictReadRequest,format:ArchiveFormat,consent:ArchiveConsent,password:CharArray?,retain:(ArchiveSession)->Unit):ArchiveSession {
            val frozen=request.owned();return opening(workspace,pool,format,password,retain){capture->
                ArchiveSources(workspace,pool,limits).stageStrict(frozen,consent,capture)
            }
        }
        suspend fun openObserved(workspace:FileWorkspace,pool:ArchivePrivateContents,limits:ArchiveLimits,
            request:ObservedReadRequest,format:ArchiveFormat,consent:ArchiveConsent,password:CharArray?,retain:(ArchiveSession)->Unit):ArchiveSession {
            val frozen=request.owned();return opening(workspace,pool,format,password,retain){capture->
                ArchiveSources(workspace,pool,limits).stageObserved(frozen,consent,capture)
            }
        }
        private suspend fun opening(workspace:FileWorkspace,pool:ArchivePrivateContents,format:ArchiveFormat,password:CharArray?,
            retain:(ArchiveSession)->Unit,stage:suspend((ArchiveStagedSource)->Unit)->ArchiveStagedSource):ArchiveSession {
            val pass=ownedPassword(password);var original:NativeArchiveSession?=null
            try{
                stage{source->
                    val location=when(val origin=source.origin){is ArchiveSourceOrigin.Strict->origin.request.source.location;is ArchiveSourceOrigin.Observed->origin.request.source.location;is ArchiveSourceOrigin.Member->origin.member.location}
                    NativeArchiveSession(workspace,pool,source,format,pass,location).also{original=it;retain(it)}
                }
                val actual=checkNotNull(original);actual.initialize();currentCoroutineContext().ensureActive();return actual
            }catch(primary:Throwable){
                val actual=original
                if(actual==null)pass?.fill('\u0000')else{
                    actual.abort()
                    withContext(NonCancellable+Dispatchers.IO){try{if(actual.closeAndJoin() is Outcome.Failed)primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
                        catch(_:Throwable){primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}}
                }
                archiveFailure(primary)
            }
        }
    }
    private fun check(operation:Budget){if(synchronized(lock){stopped||disposed})reject(ArchiveCode.CLOSED);operation.check()}
    private fun actualCodecs()=checkNotNull(codecs)
    private fun bounds(operation:Budget):PrivateSeekBounds {
        val size=checkNotNull(sourceSeal).sizeBytes
        // Immutable non-refundable upper bound on each actual native seek borrow.
        // Whole-session work/deadline and producer aggregate caps still apply.
        return PrivateSeekBounds(minOf(operation.limits.workBytes,maxOf(65536L,size*2+65536)),1_000_000,1_000_000,operation.deadlineNanos)
    }
    private suspend fun initialize()=withContext(Dispatchers.IO){mutex.withLock{
        val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation)
        val (producer,seal)=staged.artifact().sealedActual();sourceSeal=seal
        val input=OwnedArchiveCodecs(producer,seal,operation.limits);codecs=input
        val found=ArrayList<ArchiveMember>();val keys=java.util.TreeMap<String,Boolean>();var declared=0L
        fun add(name:String,directory:Boolean,size:Long,supported:Boolean,metadata:EntryMetadata){
            check(operation);val parts=safeName(name,operation.limits)
            if(found.size>=operation.limits.entries||size<0||size>operation.limits.memberBytes||directory&&size!=0L||!directory&&name.endsWith('/'))reject(ArchiveCode.LIMIT)
            val key=java.text.Normalizer.normalize(parts.joinToString("/"),java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT)
            operation.check(name.length.toLong()*parts.size)
            if(keys.containsKey(key)||!directory&&keys.ceilingKey("$key/")?.startsWith("$key/")==true)reject(ArchiveCode.UNSAFE)
            var slash=key.indexOf('/');while(slash>=0){if(keys[key.substring(0,slash)]==false)reject(ArchiveCode.UNSAFE);slash=key.indexOf('/',slash+1)}
            if(size>operation.limits.expandedBytes-declared||declared+size>maxOf(1L,seal.sizeBytes)*operation.limits.ratio)reject(ArchiveCode.LIMIT)
            keys[key]=directory;declared+=size
            found+=ArchiveMember(found.size,Location.Archive(container,name),directory,size,supported,metadata)
        }
        when(format){
            ArchiveFormat.ZIP->input.zip(bounds(operation),operation){zip,_->
                val entries=zip.entries
                while(entries.hasMoreElements()){
                    val entry=entries.nextElement();val name=if(entry.generalPurposeBit.usesUTF8ForNames())strictUtf8(entry.rawName)else String(entry.rawName,java.nio.charset.Charset.forName("CP437"))
                    if(name!=entry.name||entry.compressedSize<0||entry.size>maxOf(1L,entry.compressedSize)*operation.limits.ratio)reject(ArchiveCode.UNSAFE)
                    val type=entry.unixMode and 0xf000
                    val mode=if(entry.platform==org.apache.commons.compress.archivers.zip.ZipArchiveEntry.PLATFORM_UNIX&&entry.unixMode!=0)Metadata.Reported(PosixMode(entry.unixMode and 0xfff))else unknown()
                    val extended=(entry.getExtraField(org.apache.commons.compress.archivers.zip.X000A_NTFS.HEADER_ID) as? org.apache.commons.compress.archivers.zip.X000A_NTFS)?.modifyFileTime
                        ?: (entry.getExtraField(org.apache.commons.compress.archivers.zip.X5455_ExtendedTimestamp.HEADER_ID) as? org.apache.commons.compress.archivers.zip.X5455_ExtendedTimestamp)?.modifyFileTime
                    val modified=extended?.let{Metadata.Reported(it.toInstant())}?:if(entry.time!=-1L)Metadata.Synthetic(java.time.Instant.ofEpochMilli(entry.time),"ZIP DOS local timestamp interpreted by library in ${java.time.ZoneId.systemDefault().id}; original zone/precision unavailable")else unknown()
                    add(name,entry.isDirectory||type==0x4000,entry.size,!entry.isUnixSymlink&&type in setOf(0,0x8000,0x4000),EntryMetadata(mode=mode,modified=modified))
                }
            }
            ArchiveFormat.SEVEN_Z->input.seven(bounds(operation),operation,password){seven,_->for(entry in seven.entries){
                val attributes=if(entry.hasWindowsAttributes)entry.windowsAttributes else 0;val type=(attributes ushr 16) and 0xf000
                if(entry.name?.contains('\ufffd')==true)reject(ArchiveCode.UNSAFE)
                val mode=if(entry.hasWindowsAttributes&&type!=0)Metadata.Reported(PosixMode((attributes ushr 16) and 0xfff))else unknown()
                val modified=if(entry.hasLastModifiedDate)Metadata.Reported(entry.lastModifiedTime.toInstant())else unknown()
                add(entry.name?:reject(ArchiveCode.UNSAFE),entry.isDirectory,entry.size,!entry.isAntiItem&&attributes and 0x400==0&&type in setOf(0,0x8000,0x4000),EntryMetadata(mode=mode,modified=modified))
            }}
            else->input.tar(bounds(operation),operation,format){tar->while(true){val entry=tar.nextEntry?:break
                add(entry.name,entry.isDirectory,entry.size,entry.linkFlag.toInt() in setOf(0,48,53),EntryMetadata(mode=Metadata.Reported(PosixMode(entry.mode and 0xfff)),modified=Metadata.Reported(entry.lastModifiedTime.toInstant())))
            };tar.verifyEnd()}
        }
        rows=found.toList();ready=true
    }}
    override fun reserveContentOwner()=content.reserve()
    override fun inspectContentOwners(limit:Int)=content.inspect(limit)
    override suspend fun validateOpen()=mutex.withLock{check(budget.forOperation(currentCoroutineContext()[Job]));if(!ready)reject(ArchiveCode.ATTENTION)}
    override suspend fun readerAllowance(wanted:Int)=mutex.withLock{budget.forOperation(currentCoroutineContext()[Job]).reserveRead(wanted)}
    override suspend fun readerWork(bytes:Long)=mutex.withLock{budget.forOperation(currentCoroutineContext()[Job]).check(bytes)}
    override suspend fun workspace():ArchiveWorkspace=mutex.withLock{
        val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation);if(!ready)reject(ArchiveCode.ATTENTION)
        ArchiveWorkspace.build(this,delegate,rows,operation)
    }
    override suspend fun list(emit:suspend(ArchiveMember)->Unit)=mutex.withLock{
        val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation);if(!ready)reject(ArchiveCode.ATTENTION)
        for(row in rows){check(operation);emit(row)}
    }
    override suspend fun selectForExtraction(locations:List<Location.Archive>):ArchiveSelection{
        val frozen=ArrayList<Location.Archive>();val iterator=locations.iterator()
        while(iterator.hasNext()){if(frozen.size>=budget.limits.entries)reject(ArchiveCode.LIMIT);frozen+=iterator.next()}
        if(frozen.isEmpty()||frozen.distinct().size!=frozen.size)reject(ArchiveCode.INVALID)
        return workspace().selection(frozen)
    }
    internal suspend fun prepareNativeExtraction(selection:ArchiveSelection,outputName:String,options:ExtractionOptions):NativeExtractionPlan {
        val owned=options.copy()
        return withContext(Dispatchers.IO){mutex.withLock{
            val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation);if(!ready)reject(ArchiveCode.ATTENTION)
            NativeExtractionPlan.freeze(this@NativeArchiveSession,rows,selection,outputName,owned,operation)
        }}
    }
    override fun verifiesPreparedTreeSourceSettlement(stage:ArchivePrivateTreeStage,
        actual:ArchivePreparedTreeSourceSettlement):Outcome<Unit> = synchronized(lock){
        if(treeStages.containsKey(stage))Outcome.Failed(Failure(FailureCode.CONFLICT,"Original source still owns this tree index"))
        else stage.verifySourceDetached(this,actual)
    }
    override suspend fun detachPreparedTreeSource(stage:ArchivePrivateTreeStage,
        retainOpaqueSettlement:(ArchivePreparedTreeSourceSettlement)->Unit):Outcome<ArchivePreparedTreeSourceSettlement>{
        if(currentCoroutineContext().deniesArchiveRetirement())
            return failed("Owned operation cannot detach its original tree source") // Refuse BEFORE own dependency/mutex/cancellation.
        currentCoroutineContext().ensureActive()
        return mutex.withLock{
            synchronized(lock){
                if(stopped||disposed||!treeStages.containsKey(stage))
                    return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Original source tree membership is unavailable"))
            }
            val actual=when(val reserved=stage.reserveSourceDetach(this)){
                is Outcome.Failed->return@withLock reserved
                is Outcome.Success->reserved.value
            }
            try{
                withContext(ArchiveProducerContext.issued()){
                    retainOpaqueSettlement(actual) // Original actual token retained BEFORE index publication/delivery.
                }
                currentCoroutineContext().ensureActive()
                synchronized(lock){
                    if(stopped||disposed||treeStages.remove(stage)==null){
                        stage.sourceDetachFailed()
                        return@withLock failed("Original tree source index remains held")
                    }
                    when(val committed=stage.commitSourceDetach(this,actual)){
                        is Outcome.Failed->{treeStages[stage]=Unit;stage.sourceDetachFailed();return@withLock committed}
                        is Outcome.Success->Unit
                    }
                }
                Outcome.Success(actual)
            }catch(primary:Throwable){
                // Callback or cancelled delivery cannot turn the captured pending
                // token into proof. Keep the original actual source index held.
                stage.sourceDetachFailed();throw primary
            }
        }
    }
    /** Native private preparation only. The result has no source/Copy authority;
     * actual catalog admission and target metadata publication remain separate. */
    override suspend fun stageNativeTree(selection:ArchiveSelection,outputName:String,options:ExtractionOptions,
        actualTrees:ArchivePrivateTrees,retainStage:(ArchivePrivateTreeStage)->Unit):ArchivePrivateTreeStage {
        if(!actualTrees.usesOriginalPool(pool))reject(ArchiveCode.INVALID)
        val plan=prepareNativeExtraction(selection,outputName,options)
        return mutex.withLock{
            val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation)
            if(expandedPoisoned||plan.regularBytes>operation.limits.expandedBytes-expanded)reject(ArchiveCode.LIMIT)
            expanded+=plan.regularBytes // Original aggregate expansion; no refund on error/cancellation.
            actualTrees.produce(plan,operation,sourceOrigins,{actual->synchronized(lock){treeStages[actual]=Unit};retainStage(actual)}){
                val size=checkNotNull(sourceSeal).sizeBytes
                val bound=PrivateSeekBounds(minOf(this.operation.limits.workBytes,maxOf(65536L,size*8+65536)),1_000_000,1_000_000,this.operation.deadlineNanos)
                decodeNativeTreeMembers(actualCodecs(),plan.files,format,password,bound,this.operation,::retainCodec,
                    {check();this@NativeArchiveSession.check(this.operation)},{expandedPoisoned=true},::sink)
            }
        }
    }
    override suspend fun extract(selection:ArchiveSelection,outputName:String,options:ExtractionOptions,consent:ArchiveConsent):PrivateExtractionTree=reject(ArchiveCode.UNSUPPORTED)
    override suspend fun extractAll(outputName:String,options:ExtractionOptions,consent:ArchiveConsent):PrivateExtractionTree=reject(ArchiveCode.UNSUPPORTED)
    override suspend fun extractionContext(selection:ArchiveSelection):ExtractionContext=reject(ArchiveCode.UNSUPPORTED) // Native tree owner is separate unfinished work, never legacy Path fallback.
    override suspend fun materialize(member:ArchiveMember,rawOutputName:String):PrivateArchiveOutput=materializeOriginal(member,rawOutputName,{})
    override suspend fun materializeOwned(member:ArchiveMember,rawOutputName:String,retainOutput:(PrivateArchiveOutput)->Unit):PrivateArchiveOutput=
        materializeOriginal(member,rawOutputName,retainOutput)
    private suspend fun materializeOriginal(member:ArchiveMember,rawOutputName:String,retainOutput:(PrivateArchiveOutput)->Unit):PrivateArchiveOutput=mutex.withLock{
        val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation)
        if(!ready||rows.getOrNull(member.ordinal)!==member||member.directory||!member.supported)reject(ArchiveCode.UNSUPPORTED)
        if(expandedPoisoned||member.size>operation.limits.expandedBytes-expanded)reject(ArchiveCode.LIMIT)
        expanded+=member.size // no refund on failed/cancelled decode.
        var output:NativePrivateArchiveOutput?=null;var decoded:NativeDecodedMember?=null;var retentionFailure:Throwable?=null
        try{
            withContext(ArchiveProducerContext.issued()){
                pool.produce(rawOutputName,member.size,operation.limits.workBytes,operation,{artifact->
                    NativePrivateArchiveOutput(delegate,artifact,{sourceOrigins}).also{
                        output=it;synchronized(lock){outputs[it]=Unit}
                        try{retainOutput(it)}catch(primary:Throwable){retentionFailure=primary;throw primary}
                        // SAME actual wrapper, map first, BEFORE Native producer/CREATE.
                        operation.check() // Cancellation can still race later start; never a no-effect reservation.
                    }
                }){
                    val dependency=inputOpening()
                    decoded=decodeNativeMember(actualCodecs(),member,format,password,bounds(operation),operation,dependency::codec,
                        {check(operation)},{expandedPoisoned=true}){b,o,n->write(b,o,n)}
                    dependency.settle().required()
                }
            }
            val actualOutput=checkNotNull(output)
            val observed=actualOutput.sealedDecoded();val expected=checkNotNull(decoded)
            if(observed.first!=expected.sizeBytes||observed.second!=expected.sha256)reject(ArchiveCode.SOURCE_FAILED)
            currentCoroutineContext().ensureActive();checkNotNull(output)
        }catch(primary:Throwable){
            // Original actual output remains held if any input/codec/native effect is
            // uncertain. Only typed positive disposition may remove it from this map.
            withContext(NonCancellable+Dispatchers.IO){output?.let{actual->
                try{if(actual.closeAndJoin() is Outcome.Success)synchronized(lock){outputs.remove(actual)}
                    else primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
                catch(_:Throwable){primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
            }}
            if(retentionFailure!=null)throw primary // Root custody failures are not corrupt archive data.
            archiveFailure(primary)
        }
    }
    override suspend fun openNested(member:ArchiveMember,nestedFormat:ArchiveFormat,consent:ArchiveConsent,password:CharArray?):ArchiveSession {
        val pass=ownedPassword(password);var child:NativeArchiveSession?=null;var intermediate:NativePrivateArchiveOutput?=null
        try{
            if(sourceOrigins.size>=budget.limits.depth)reject(ArchiveCode.LIMIT)
            // Explicit operation; no new source/cost/interpretation inferred. The actual
            // same output owner is transferred, never re-opened by a copied Location.
            val output=materialize(member,"nested.container") as NativePrivateArchiveOutput;intermediate=output
            val source=output.transferToNested(member,budget)
            val actual=NativeArchiveSession(delegate,pool,source,nestedFormat,pass,member.location,sourceOrigins)
            child=actual
            synchronized(lock){children[actual]=Unit;check(outputs.remove(output)!=null)}
            actual.initialize();currentCoroutineContext().ensureActive();return actual
        }catch(primary:Throwable){
            withContext(NonCancellable+Dispatchers.IO){
                val actual=child
                if(actual!=null){
                    try{if(actual.closeAndJoin() is Outcome.Success)synchronized(lock){children.remove(actual)}
                        else primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
                    catch(_:Throwable){primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
                }else{
                    pass?.fill('\u0000')
                    intermediate?.let{output->try{if(output.closeAndJoin() is Outcome.Success)synchronized(lock){outputs.remove(output)}
                        else primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}catch(_:Throwable){primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}}
                }
            }
            archiveFailure(primary)
        }
    }
    override suspend fun openNestedOwned(member:ArchiveMember,nestedFormat:ArchiveFormat,consent:ArchiveConsent,password:CharArray?,retainSession:(ArchiveSession)->Unit):ArchiveSession {
        val pass=ownedPassword(password);var opening:NativeNestedArchiveSession?=null
        try{
            mutex.withLock{
                val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation)
                if(!ready||rows.getOrNull(member.ordinal)!==member||member.directory||!member.supported)reject(ArchiveCode.UNSUPPORTED)
                if(sourceOrigins.size>=budget.limits.depth)reject(ArchiveCode.LIMIT)
            }
            val actual=NativeNestedArchiveSession(member.location,nestedFormat,sourceOrigins,acquisitionChain,pass);opening=actual
            synchronized(lock){if(stopped||disposed)reject(ArchiveCode.CLOSED)
                ownedChildren.keys.removeAll{it.positivelyClosed()}
                if(ownedChildren.size+children.size>=32)reject(ArchiveCode.LIMIT)
                ownedChildren[actual]=Unit}
            return actual.open(retainSession){
                val output=this@NativeArchiveSession.materializeOwned(member,"nested.container"){captureOutput(it as NativePrivateArchiveOutput)} as NativePrivateArchiveOutput
                currentCoroutineContext().ensureActive()
                val source=output.transferToNested(member,budget);captureSource(source)
                synchronized(lock){check(outputs.remove(output)!=null)}
                currentCoroutineContext().ensureActive();claimChildConstruction()
                val child=NativeArchiveSession(delegate,pool,source,nestedFormat,pass,member.location,this@NativeArchiveSession.sourceOrigins)
                captureChild(child) // Actual inner owner BEFORE initialize/opaque codec builder.
                child.initialize()
            }
        }catch(primary:Throwable){
            val actual=opening
            if(actual==null)pass?.fill('\u0000')else withContext(NonCancellable){withContext(Dispatchers.IO){
                try{if(actual.closeAndJoin() is Outcome.Success)synchronized(lock){ownedChildren.remove(actual)}
                    else primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
                catch(_:Throwable){primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
            }}
            throw primary
        }
    }
    override fun abort(){synchronized(lock){stopped=true};content.stop();codecs?.abort();staged.abort();synchronized(lock){outputs.keys.toList()}.forEach{it.abort()};synchronized(lock){children.keys.toList()}.forEach{it.abort()};synchronized(lock){ownedChildren.keys.toList()}.forEach{it.abort()};synchronized(lock){treeStages.keys.toList()}.forEach{it.abort()}}
    override suspend fun closeAndJoin():Outcome<Unit>{
        if(synchronized(lock){disposed})return Outcome.Success(Unit)
        if(currentCoroutineContext().deniesArchiveRetirement())
            return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Owned archive operation cannot retire its session"))
        abort()
        return withContext(NonCancellable+Dispatchers.IO){mutex.withLock{
            try{content.requireQuiescent()}catch(_:Throwable){return@withLock failed("Actual archive readers remain held")}
            if(codecs?.pendingCount()!=0&&codecs!=null)return@withLock failed("Actual archive codec owners remain held")
            // Returned outputs have independent users/jobs. They are never disposed by
            // session shutdown. Already positive-disposed outputs can be forgotten.
            for(actual in synchronized(lock){outputs.keys.toList()}){
                if(actual.disposed())synchronized(lock){outputs.remove(actual)}
            }
            if(synchronized(lock){outputs.isNotEmpty()})return@withLock failed("Original archive outputs remain independently owned")
            synchronized(lock){treeStages.keys.removeAll{it.positivelyDisposed()}}
            if(synchronized(lock){treeStages.isNotEmpty()})return@withLock failed("Original native archive trees require actual disposition acknowledgement")
            for(actual in synchronized(lock){children.keys.toList()})if(actual.positivelyClosed())synchronized(lock){children.remove(actual)}
            if(synchronized(lock){children.isNotEmpty()})return@withLock failed("Actual explicitly opened nested sessions remain owned")
            synchronized(lock){ownedChildren.keys.removeAll{it.positivelyClosed()}}
            if(synchronized(lock){ownedChildren.isNotEmpty()})return@withLock failed("Actual nested opening owners remain held")
            val result=staged.closeAndJoin();if(result is Outcome.Success){password?.fill('\u0000');synchronized(lock){disposed=true}}
            result
        }}
    }
    override fun close(){if(synchronized(lock){disposed})return;abort();reject(ArchiveCode.ATTENTION)}
    private fun failed(message:String)=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,message))
    private fun <T> Outcome<T>.required():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ContentCloseException(failure)}
    override fun toString()="NativeArchiveSession([actual original owners])"
}

internal class NativePrivateArchiveOutput(private val workspace:FileWorkspace,private val actual:ArchivePrivateArtifact,
    private val origins:()->List<ArchiveSourceOrigin> = {emptyList()}):PrivateArchiveOutput(),AsyncContentClose {
    private val ownership=Any();private var transferred=false
    @Volatile private var positiveDisposed=false
    internal fun disposed()=positiveDisposed
    override val sourceOrigins:List<ArchiveSourceOrigin> get()=Collections.unmodifiableList(ArrayList(origins()))
    internal fun fact()=actual.fact()
    internal fun sealedDecoded()=actual.sealedActual().second.let{it.sizeBytes to it.sha256}
    internal suspend fun quiesce()=actual.quiesce()
    private fun requireOriginal(){synchronized(ownership){if(transferred)reject(ArchiveCode.ATTENTION)}}
    override suspend fun source():SourceObject{requireOriginal();return actual.source()}
    override suspend fun prepareCopy(destination:Location,binding:DirectoryBinding):OperationRequest.Copy{requireOriginal();return actual.prepareCopy(destination,binding)}
    override suspend fun <T> withManagedCopySource(retainActualBorrow:(ArchiveManagedCopySource)->Unit,action:suspend(ArchiveManagedCopySource)->T):T {
        val original=synchronized(ownership){if(transferred||positiveDisposed)reject(ArchiveCode.ATTENTION);actual.reserveManagedSource()}
        return original.use(retainActualBorrow,action)
    }
    internal fun transferToNested(member:ArchiveMember,budget:Budget):ArchiveStagedSource=synchronized(ownership){
        check(!transferred&&!positiveDisposed);val (_,seal)=actual.sealedForTransfer()
        ArchiveStagedSource(ArchiveSourceOrigin.Member(member,seal.source,seal.sha256),budget.forOperation(null)).also{
            it.capture(actual);it.completed();transferred=true
        }
    }
    internal suspend fun openStrict(owner:ArchiveContentOwners.Owner):ContentReader{
        requireOriginal()
        val (producer,seal)=actual.sealedActual();val request=StrictReadRequest(seal.source,seal.sizeBytes+1)
        owner.inputOpeningStarted();var input:OwnedStrictRead?=null
        workspace.openReadPrivateStrict(request,producer.borrowReadAdmission(request.maxObservedBytes)){reader->
            input=reader;owner.captureStrict(reader){producer.settleBorrowedRead(reader)}
        }.required()
        val reader=input?:reject(ArchiveCode.ATTENTION)
        return object:ContentReader,ArchiveEndRead{
            private var finished=false
            override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=reader.read(buffer,offset,length)
            override suspend fun verifyEnd(){
                if(finished)return
                if(reader.read(ByteArray(1),0,1) != -1)reject(ArchiveCode.SOURCE_FAILED)
                val receipt=reader.finish().required()
                if(receipt.id!=reader.id||receipt.request!=request||!receipt.eofObserved||receipt.observedBytes!=seal.sizeBytes||
                    !receipt.checks.containsAll(StrictReadCheck.entries))reject(ArchiveCode.SOURCE_FAILED)
                finished=true
            }
            override fun close(){reader.abort();reject(ArchiveCode.ATTENTION)}
        }
    }
    override fun abort(){if(!synchronized(ownership){transferred})actual.abort()}
    override suspend fun closeAndJoin():Outcome<Unit>{
        if(synchronized(ownership){transferred})return Outcome.Failed(Failure(FailureCode.CONFLICT,"Actual output is owned by its explicit nested session"))
        val result=actual.closeAndJoin();if(result is Outcome.Success)positiveDisposed=true;return result
    }
    override fun close(){requireOriginal();actual.close()}
    private fun <T> Outcome<T>.required():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ContentCloseException(failure)}
}

internal interface ArchiveEndRead {suspend fun verifyEnd()}
