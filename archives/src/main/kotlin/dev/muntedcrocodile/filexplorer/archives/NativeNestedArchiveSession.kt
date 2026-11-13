package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Collections

/** Actual nested opening owner, not an after-return lease. It exists before the
 * intermediate CREATE and owns its actual task/output/source/inner session. */
internal class NativeNestedArchiveSession(override val container:Location.Archive,override val format:ArchiveFormat,
    origins:List<ArchiveSourceOrigin>,acquisition:List<ArchiveAcquisition>,private val password:CharArray?):ArchiveSession(),AsyncContentClose {
    private val lock=Any();private val closure=Mutex()
    private val scopeJob=SupervisorJob();private val scope=CoroutineScope(scopeJob+Dispatchers.IO)
    private val originalOrigins=Collections.unmodifiableList(ArrayList(origins))
    private val originalAcquisition=Collections.unmodifiableList(ArrayList(acquisition))
    private var task:Deferred<Unit>?=null;private var taskReserved=false;private var entered=false
    private var stopped=false;private var closed=false;private var ready=false
    private var output:NativePrivateArchiveOutput?=null;private var source:ArchiveStagedSource?=null
    private var constructionClaimed=false;private var child:NativeArchiveSession?=null
    private var unknown:Failure?=null
    internal fun positivelyClosed()=synchronized(lock){closed}
    override val sourceOrigins:List<ArchiveSourceOrigin> get()=synchronized(lock){child}?.sourceOrigins?:originalOrigins
    override val acquisitionChain:List<ArchiveAcquisition> get()=synchronized(lock){child}?.acquisitionChain?:originalAcquisition
    private fun actual():NativeArchiveSession=synchronized(lock){if(!ready||stopped||closed)reject(ArchiveCode.ATTENTION);checkNotNull(child)}
    internal fun captureOutput(actual:NativePrivateArchiveOutput)=synchronized(lock){check(output==null);output=actual}
    internal fun captureSource(actual:ArchiveStagedSource)=synchronized(lock){check(source==null);source=actual}
    internal fun claimChildConstruction()=synchronized(lock){check(!constructionClaimed&&source!=null);constructionClaimed=true}
    internal fun captureChild(actual:NativeArchiveSession)=synchronized(lock){check(child==null&&constructionClaimed);child=actual}
    internal suspend fun open(retain:(ArchiveSession)->Unit,action:suspend NativeNestedArchiveSession.()->Unit):ArchiveSession {
        val negative=currentCoroutineContext().negativeRetirementContext()+ArchiveProducerContext.issued()
        val actual=synchronized(lock){check(!taskReserved);if(stopped)reject(ArchiveCode.CLOSED)
            scope.async(negative,start=CoroutineStart.LAZY){
                synchronized(lock){entered=true};currentCoroutineContext().ensureActive()
                action();currentCoroutineContext().ensureActive()
                synchronized(lock){if(stopped)reject(ArchiveCode.CLOSED);check(child!=null);ready=true}
            }.also{task=it;taskReserved=true}
        }
        var receiverFailure=false
        try{
            withContext(ArchiveProducerContext.issued()){
                try{retain(this@NativeNestedArchiveSession)}catch(primary:Throwable){receiverFailure=true;throw primary}
            }
            currentCoroutineContext().ensureActive();synchronized(lock){if(stopped)reject(ArchiveCode.CLOSED)}
            actual.start();actual.await();currentCoroutineContext().ensureActive();return this
        }catch(primary:Throwable){
            abort()
            withContext(NonCancellable){withContext(Dispatchers.IO){
                try{if(closeAndJoin() is Outcome.Failed)primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
                catch(_:Throwable){primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}
            }}
            if(receiverFailure)throw primary
            archiveFailure(primary)
        }
    }
    private fun stop(cancelActual:Boolean){
        val held=synchronized(lock){stopped=true;Triple(task,output,child) to source}
        if(cancelActual){held.first.first?.cancel();held.first.second?.abort();held.first.third?.abort();held.second?.abort()}
    }
    override fun abort()=stop(true)
    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun closeAndJoin():Outcome<Unit>{
        if(positivelyClosed())return Outcome.Success(Unit)
        val actual=synchronized(lock){task};var caller=currentCoroutineContext()[Job];var depth=0
        while(caller!=null&&depth++<64){
            if(caller===actual){stop(false);return failed("Nested producer cannot join its own dependency")}
            caller=caller.parent
        }
        if(caller!=null||currentCoroutineContext().deniesArchiveRetirement()){
            stop(false);return failed("Owned operation cannot retire nested session")
        }
        abort()
        return withContext(NonCancellable){withContext(Dispatchers.IO){closure.withLock{
            if(positivelyClosed())return@withLock Outcome.Success(Unit)
            synchronized(lock){unknown}?.let{return@withLock Outcome.Failed(it)}
            try{
                actual?.join();scope.cancel();scopeJob.join()
                val inner=synchronized(lock){child}
                val staged=synchronized(lock){source};val pending=synchronized(lock){output}
                val result=when{
                    inner!=null->inner.closeAndJoin()
                    synchronized(lock){constructionClaimed}->hold("Original nested constructor did not return a captured child")
                    staged!=null->staged.closeAndJoin()
                    pending!=null->pending.closeAndJoin()
                    synchronized(lock){entered}->hold("Original nested materialization opening remains unconfirmed")
                    else->Outcome.Success(Unit) // Registered LAZY task/scope joined without entering its body; no acquisition permitted.
                }
                if(result is Outcome.Success){password?.fill('\u0000');synchronized(lock){closed=true;ready=false}}
                result
            }catch(_:Throwable){hold("Original nested task/resource retirement remains unconfirmed")}
        }}}
    }
    private fun failed(message:String)=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,message))
    private fun hold(message:String):Outcome.Failed=synchronized(lock){
        if(unknown==null)unknown=Failure(FailureCode.AMBIGUOUS_OUTCOME,message)
        Outcome.Failed(unknown!!)
    }
    override fun close(){if(positivelyClosed())return;abort();reject(ArchiveCode.ATTENTION)}
    override fun reserveContentOwner()=actual().reserveContentOwner()
    override fun inspectContentOwners(limit:Int):Outcome<ArchiveContentCustodySnapshot> =
        synchronized(lock){child}?.inspectContentOwners(limit)?:Outcome.Failed(Failure(FailureCode.CONFLICT,"Actual nested source acquisition is pending"))
    override suspend fun detachPreparedTreeSource(stage:ArchivePrivateTreeStage,retainOpaqueSettlement:(ArchivePreparedTreeSourceSettlement)->Unit)=
        actual().detachPreparedTreeSource(stage,retainOpaqueSettlement)
    override fun verifiesPreparedTreeSourceSettlement(stage:ArchivePrivateTreeStage,actual:ArchivePreparedTreeSourceSettlement):Outcome<Unit> =
        synchronized(lock){child}?.verifiesPreparedTreeSourceSettlement(stage,actual)
            ?:Outcome.Failed(Failure(FailureCode.CONFLICT,"Original nested source is not captured"))
    override suspend fun selectForExtraction(locations:List<Location.Archive>)=actual().selectForExtraction(locations)
    override suspend fun stageNativeTree(selection:ArchiveSelection,outputName:String,options:ExtractionOptions,
        actualTrees:ArchivePrivateTrees,retainStage:(ArchivePrivateTreeStage)->Unit)=actual().stageNativeTree(selection,outputName,options,actualTrees,retainStage)
    override suspend fun extract(selection:ArchiveSelection,outputName:String,options:ExtractionOptions,consent:ArchiveConsent)=actual().extract(selection,outputName,options,consent)
    override suspend fun extractAll(outputName:String,options:ExtractionOptions,consent:ArchiveConsent)=actual().extractAll(outputName,options,consent)
    override suspend fun extractionContext(selection:ArchiveSelection)=actual().extractionContext(selection)
    override suspend fun workspace()=actual().workspace()
    override suspend fun validateOpen()=actual().validateOpen()
    override suspend fun readerAllowance(wanted:Int)=actual().readerAllowance(wanted)
    override suspend fun readerWork(bytes:Long)=actual().readerWork(bytes)
    override suspend fun list(emit:suspend(ArchiveMember)->Unit)=actual().list(emit)
    override suspend fun materialize(member:ArchiveMember,rawOutputName:String)=actual().materialize(member,rawOutputName)
    override suspend fun materializeOwned(member:ArchiveMember,rawOutputName:String,retainOutput:(PrivateArchiveOutput)->Unit)=actual().materializeOwned(member,rawOutputName,retainOutput)
    override suspend fun openNested(member:ArchiveMember,nestedFormat:ArchiveFormat,consent:ArchiveConsent,password:CharArray?)=actual().openNested(member,nestedFormat,consent,password)
    override suspend fun openNestedOwned(member:ArchiveMember,nestedFormat:ArchiveFormat,consent:ArchiveConsent,password:CharArray?,retainSession:(ArchiveSession)->Unit)=
        actual().openNestedOwned(member,nestedFormat,consent,password,retainSession)
    override fun toString()="NativeNestedArchiveSession([actual original opening])"
}
