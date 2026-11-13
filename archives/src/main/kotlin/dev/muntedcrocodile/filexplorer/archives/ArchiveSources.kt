package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*

/** Original acquisition provenance. A sealed private Local copy never upgrades the
 * remote/source identity, makes a snapshot claim, or supplies managed-job admission. */
sealed class ArchiveSourceOrigin {
    class Strict(request:StrictReadRequest,val receipt:StrictReadReceipt?):ArchiveSourceOrigin(){
        val request=request.owned()
        override fun toString()="ArchiveSourceOrigin.Strict(receipt=${receipt!=null})"
    }
    class Observed(request:ObservedReadRequest,val receipt:ObservedReadReceipt?):ArchiveSourceOrigin(){
        val request=request.owned()
        val nonSnapshot:Boolean get()=true
        override fun toString()="ArchiveSourceOrigin.Observed(nonSnapshot=true, receipt=${receipt!=null})"
    }
    /** Explicit decoded member, not another observation of the original remote inode. */
    class Member internal constructor(val member:ArchiveMember,privateSource:SourceObject,val sha256:String):ArchiveSourceOrigin(){
        val privateSource=privateSource.copy(expected=privateSource.expected.copy())
        override fun toString()="ArchiveSourceOrigin.Member([explicit archive member])"
    }
}

/** Actual process owner retained BEFORE staging. Inspection remains available after
 * cancellation/failed delivery; it grants no reader, retry, adoption or job capability. */
class ArchiveStagedSource internal constructor(origin:ArchiveSourceOrigin,internal val budget:Budget):PreparedArchiveOutput,AsyncContentClose {
    private val lock=Any();private var original=origin
    private var actual:ArchivePrivateArtifact?=null;private var delivered=false
    val origin:ArchiveSourceOrigin get()=synchronized(lock){original}
    internal fun capture(value:ArchivePrivateArtifact)=synchronized(lock){check(actual==null);actual=value}
    internal fun strict(receipt:StrictReadReceipt)=synchronized(lock){
        val before=original as ArchiveSourceOrigin.Strict;check(before.request==receipt.request)
        original=ArchiveSourceOrigin.Strict(before.request,receipt)
    }
    internal fun observed(receipt:ObservedReadReceipt)=synchronized(lock){
        val before=original as ArchiveSourceOrigin.Observed;check(before.request==receipt.request)
        original=ArchiveSourceOrigin.Observed(before.request,receipt)
    }
    internal fun completed()=synchronized(lock){check(actual!=null);delivered=true}
    internal fun artifact():ArchivePrivateArtifact=synchronized(lock){if(!delivered)reject(ArchiveCode.ATTENTION);checkNotNull(actual)}
    override suspend fun source()=artifact().source()
    override suspend fun prepareCopy(destination:Location,binding:DirectoryBinding)=artifact().prepareCopy(destination,binding)
    override fun abort(){synchronized(lock){actual}?.abort()}
    override suspend fun closeAndJoin():Outcome<Unit> = synchronized(lock){actual}?.closeAndJoin()
        ?:Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original archive source opening has no acknowledged artifact"))
    override fun close(){synchronized(lock){actual}?.close()?:reject(ArchiveCode.ATTENTION)}
    override fun toString()="ArchiveStagedSource([original acquisition owner])"
}

/** Explicit whole-source staging through FileWorkspace owned ports ONLY. No user path,
 * protocol client, legacy reader adapter or missing-token fallback is used. The exact
 * chosen source byte cap includes the actual EOF probe; cap exhaustion is not EOF. */
class ArchiveSources(private val workspace:FileWorkspace,private val contents:ArchivePrivateContents,
    private val limits:ArchiveLimits=ArchiveLimits()) {
    suspend fun stageStrict(request:StrictReadRequest,consent:ArchiveConsent,
        retain:(ArchiveStagedSource)->Unit):ArchiveStagedSource {
        val frozen=request.owned()
        validate(frozen.source.location,frozen.maxObservedBytes,frozen.offsetBytes)
        val budget=Budget(limits,currentCoroutineContext()[Job])
        val staged=ArchiveStagedSource(ArchiveSourceOrigin.Strict(frozen,null),budget.forOperation(null));retain(staged)
        return stage(staged,frozen.maxObservedBytes,budget){
            val capture=inputOpening();var reader:OwnedStrictRead?=null
            workspace.openReadStrict(frozen){actual->
                reader=actual;capture.strict(actual) // SAME holder BEFORE any getter or delivery.
                if(actual.snapshot().request!=frozen)reject(ArchiveCode.SOURCE_FAILED)
            }.required()
            val actual=reader?:reject(ArchiveCode.ATTENTION)
            val counts=copySource(frozen.maxObservedBytes,budget,actual::read)
            val receipt=actual.finish().required()
            if(receipt.id!=actual.id||receipt.request!=frozen||receipt.observedBytes!=counts.first||receipt.readCalls!=counts.second||!receipt.eofObserved||
                !receipt.checks.containsAll(StrictReadCheck.entries))reject(ArchiveCode.SOURCE_FAILED)
            staged.strict(receipt) // Retain original receipt even if actual input close later fails.
            capture.settle().required()
        }
    }
    suspend fun stageObserved(request:ObservedReadRequest,consent:ArchiveConsent,
        retain:(ArchiveStagedSource)->Unit):ArchiveStagedSource {
        val frozen=request.owned()
        validate(frozen.source.location,frozen.maxObservedBytes,frozen.offsetBytes)
        if(consent!=ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING)reject(ArchiveCode.INVALID)
        if(!frozen.source.interpretation.accepts(frozen.source.location))reject(ArchiveCode.INVALID)
        val budget=Budget(limits,currentCoroutineContext()[Job])
        val staged=ArchiveStagedSource(ArchiveSourceOrigin.Observed(frozen,null),budget.forOperation(null));retain(staged)
        return stage(staged,frozen.maxObservedBytes,budget){
            val capture=inputOpening();var reader:OwnedObservedRead?=null
            workspace.openReadObserved(frozen){actual->
                reader=actual;capture.observed(actual)
                if(actual.snapshot().request!=frozen)reject(ArchiveCode.SOURCE_FAILED)
            }.required()
            val actual=reader?:reject(ArchiveCode.ATTENTION)
            val counts=copySource(frozen.maxObservedBytes,budget,actual::read)
            val receipt=actual.finish().required()
            if(receipt.id!=actual.id||receipt.request!=frozen||receipt.observedBytes!=counts.first||receipt.readCalls!=counts.second||!receipt.eofObserved||
                !receipt.checks.containsAll(listOf(ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ,
                    ObservedReadCheck.ACTUAL_ELIGIBILITY_ON_OWNED_READER,ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ)))reject(ArchiveCode.SOURCE_FAILED)
            if(receipt.before==null||receipt.after==null||observedPathMismatch(receipt.before!!,frozen.source)!=null||
                observedPathMismatch(receipt.after!!,frozen.source,receipt.readCalls>0)!=null)reject(ArchiveCode.SOURCE_FAILED)
            staged.observed(receipt)
            capture.settle().required()
        }
    }
    private fun validate(location:Location,cap:Long,offset:Long){
        if(location is Location.Archive||cap<=0||offset!=0L)reject(ArchiveCode.UNSUPPORTED)
    }
    private suspend fun stage(staged:ArchiveStagedSource,cap:Long,budget:Budget,
        action:suspend ArchivePrivateArtifact.Writer.()->Unit):ArchiveStagedSource {
        try{
            contents.produce("container",minOf(cap,limits.compressedBytes),limits.workBytes,budget,staged::capture,action)
            currentCoroutineContext().ensureActive();staged.completed();return staged
        }catch(primary:Throwable){
            // Actual pool retains all results independently of prompt-cancelled delivery.
            // Only the original artifact disposition may reclaim the output/slot.
            staged.abort();throw primary
        }
    }
    private suspend fun ArchivePrivateArtifact.Writer.copySource(cap:Long,budget:Budget,
        read:suspend(ByteArray,Int,Int)->Int):Pair<Long,Long>{
        val buffer=ByteArray(32768);var bytes=0L;var calls=0L
        while(true){
            budget.check()
            if(bytes>=cap)reject(ArchiveCode.LIMIT) // Never synthesize EOF at cap.
            val requested=budget.reserveRead(minOf(buffer.size.toLong(),cap-bytes).toInt())
            if(requested<=0)reject(ArchiveCode.LIMIT)
            calls++
            val n=read(buffer,0,requested)
            if(n != -1 && n !in 1..requested)reject(ArchiveCode.SOURCE_FAILED)
            if(n == -1)return bytes to calls
            budget.check(n.toLong())
            if(n.toLong()>limits.compressedBytes-bytes)reject(ArchiveCode.LIMIT)
            write(buffer,0,n);bytes+=n
        }
    }
    private fun <T> Outcome<T>.required():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ContentCloseException(failure)}
}
