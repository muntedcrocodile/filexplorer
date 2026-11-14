package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.DurableJobEngine
import dev.muntedcrocodile.filexplorer.jobs.ManagedInputRetirement
import java.util.IdentityHashMap

/** Same native draft primary across file generations. A view is an actual registered
 * borrow, not native-lock retirement or a reconstructed managed capability. */
internal class ApplicationDraftStore(private val owner:ApplicationInfrastructure) {
    private val monitor=Any();private val construction=Any()
    private var store:GateDraftStore?=null
    private var opening:GateDraftOpening?=null
    @Volatile private var phase="NEW"
    private var failure:Throwable?=null
    private val views=IdentityHashMap<View,View>()
    private inner class View(val generation:ApplicationInfrastructure.Generation,val jobs:ApplicationResidentJobs.Lease):DraftStore {
        private var closed=false
        private var calls=0
        private suspend fun <T> call(action:suspend(GateDraftStore)->T):T {
            owner.verifyGeneration(generation)
            val actual=synchronized(monitor){check(phase=="OPEN"&&views[this]===this&&!closed&&calls<64);calls++;checkNotNull(store)}
            try{return action(actual)}finally{synchronized(monitor){check(calls>0);calls--}}
        }
        override suspend fun ids()=call{it.ids()}
        override suspend fun load(id:DraftId)=call{it.load(id)}
        override suspend fun commit(record:DraftRecord)=call{it.commit(record)}
        override fun reserveOwnedInput(expectedBytes:Long,expectedDigest:Digest,retain:(OwnedEditorInput)->Unit):Outcome<OwnedEditorInput> {
            owner.verifyGeneration(generation);owner.residentJobs.verifyLease(jobs,generation)
            val actual=synchronized(monitor){check(phase=="OPEN"&&views[this]===this&&!closed&&calls<64);calls++;checkNotNull(store)}
            try{return actual.reserveThrough(jobs,expectedBytes,expectedDigest,currentEditorReservationNegatives(),retain)}
            finally{synchronized(monitor){check(calls>0);calls--}}
        }
        override suspend fun prepareReservedOwnedInput(original:OwnedEditorInput,bytes:ByteArray)=call{it.prepareReservedThrough(jobs,original,bytes)}
        override suspend fun settleUnstartedOwnedInput(original:OwnedEditorInput,retain:(OwnedEditorInputUnstartedSettlement)->Unit)=call{it.settleUnstartedThrough(jobs,original,retain)}
        override suspend fun verifyUnstartedOwnedInputSettlement(original:OwnedEditorInput,actual:OwnedEditorInputUnstartedSettlement)=call{it.verifyUnstartedThrough(jobs,original,actual)}
        override suspend fun stage(bytes:ByteArray)=stageOwned(bytes){}
        override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit)=call{it.stageThrough(jobs.files,bytes,retain)}
        override suspend fun recoverOwnedInput(original:OwnedEditorInput,retain:(PrivateEditorInput)->Unit)=call{it.recoverThrough(jobs.files,original,retain)}
        override suspend fun validate(input:PrivateEditorInput)=call{it.validateThrough(jobs.files,input)}
        override suspend fun release(input:PrivateEditorInput)=call{it.release(input)}
        override fun managedInput(input:PrivateEditorInput):PreparedManagedInput?=synchronized(monitor){
            if(phase!="OPEN"||closed||views[this]!==this)null else store?.managedInput(input)
        }
        override fun inputPreparations()=synchronized(monitor){checkNotNull(store).inputPreparations()}
        override fun privateInputFacts()=synchronized(monitor){checkNotNull(store).privateInputFacts()}
        override fun supportsInputLedger()=true
        override suspend fun inputAuthority(inputId:String)=call{it.inputAuthority(inputId)}
        override suspend fun recordInputAuthority(authority:EditorInputAuthority)=call{it.recordInputAuthority(authority)}
        override fun close(){
            synchronized(monitor){store}?.requireLeaseSettled(jobs) // negative actual membership, before any view mutation
            synchronized(monitor){
            if(!closed){check(calls==0){"Actual draft calls remain held"};check(views.remove(this)===this);closed=true}
            }
        }
    }
    internal fun inputRetired(engine:DurableJobEngine,event:ManagedInputRetirement){
        val actual=synchronized(monitor){store};actual?.captureInputRetirement(engine,event)
    }
    fun snapshot()=synchronized(monitor){opening}?.snapshot()
    fun reopenReady()=synchronized(monitor){views.isEmpty()&&(phase=="NEW"||(phase=="OPEN"&&opening?.snapshot()?.phase=="OPEN"))}
    /** Original metadata primary before any resident worker/NativeSession can wake.
     * This opens no editor input and grants no data/source/graph admission. */
    internal fun preparePrimary(actual:ApplicationInfrastructure.Borrow)=synchronized(construction){
        owner.verifyBorrow(actual);check(phase in setOf("NEW","OPEN"))
        if(phase=="NEW"){
            phase="OPENING"
            try{
                val original=GateDraftStore.open(actual.privateDirectories.getValue("drafts")){partial->synchronized(monitor){check(opening==null);opening=partial}}
                store=original // Actual partial owner retained before validation/return.
                owner.verifyStore(actual.generation,original.binding,original);phase="OPEN"
            }catch(primary:Throwable){failure=primary;phase="HELD";throw primary}
        }
        val original=checkNotNull(store);owner.verifyStore(actual.generation,original.binding,original)
    }
    fun borrow(actual:ApplicationInfrastructure.Borrow,jobs:ApplicationResidentJobs.Lease,retain:(DraftStore)->Unit):DraftStore=synchronized(construction){
        owner.verifyBorrow(actual);owner.residentJobs.verifyLease(jobs,actual.generation)
        preparePrimary(actual)
        try{owner.residentJobs.bindDraftRetirementIssuer(jobs,checkNotNull(store))}
        catch(primary:Throwable){failure=primary;phase="HELD";throw primary}
        val view=synchronized(monitor){check(views.size<16);View(actual.generation,jobs).also{views[it]=it}}
        retain(view) // original closer BEFORE exposing store or cancellable return
        view
    }
    fun requireGenerationReleased(actual:ApplicationInfrastructure.Generation)=synchronized(monitor){check(views.keys.none{it.generation===actual})}
    fun close():Outcome<Unit> = synchronized(construction){
        if(phase=="NEW"||phase=="CLOSED"){phase="CLOSED";return@synchronized Outcome.Success(Unit)}
        if(phase!="OPEN"||synchronized(monitor){views.isNotEmpty()})return@synchronized held()
        try{checkNotNull(store).close();phase="CLOSED";Outcome.Success(Unit)}catch(primary:Throwable){failure=primary;phase="HELD";held()}
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original Application draft resources remain held"))
}
