package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import java.util.IdentityHashMap

/** Native metadata primary is Application-owned; a file generation gets only its
 * actual registered view. Original actors stay reachable independently of UI delivery. */
internal class ApplicationArchiveStore(private val owner:ApplicationInfrastructure) {
    private val monitor=Any();private val construction=Any()
    private var store:GateArchiveAdmissions?=null
    private var opening:GateArchiveAdmissionOpening?=null
    @Volatile private var phase="NEW"
    private var primaryFailure:Throwable?=null
    private val views=IdentityHashMap<View,View>()
    private val actors=IdentityHashMap<RuntimeArchives,View>()
    private val recoveries=IdentityHashMap<RecoveryView,RecoveryView>()
    /** Exact original Native metadata owner, not a reopened generation or arbitrary
     * ArchiveAdmissionStore implementation. No view operation grants data authority. */
    internal inner class RecoveryView internal constructor(private val original:GateArchiveAdmissions):ArchiveAdmissionStore {
        private var closed=false
        internal fun issuedBy(actual:ApplicationArchiveStore)=this@ApplicationArchiveStore===actual&&original===store
        private fun <T> read(action:(GateArchiveAdmissions)->T):T {
            synchronized(monitor){check(issuedBy(this@ApplicationArchiveStore)&&recoveries[this]===this&&!closed&&phase=="OPEN")}
            return action(original)
        }
        private fun <T> write(action:(GateArchiveAdmissions)->T)=synchronized(construction){read(action)}
        override val blocked:Boolean get()=read{it.blocked}
        override val poisoned:Boolean get()=read{it.poisoned}
        override val records:List<ArchiveAdmission> get()=read{it.records}
        override fun commit(next:List<ArchiveAdmission>)=write{it.commit(next)}
        override fun upsert(record:ArchiveAdmission)=write{it.upsert(record)}
        override fun removeExact(record:ArchiveAdmission)=write{it.removeExact(record)}
        override fun recognizesRemoval(actual:ArchiveAdmissionRemoval)=read{it.recognizesRemoval(actual)}
        override fun retireRemoval(actual:ArchiveAdmissionRemoval)=write{it.retireRemoval(actual)}
        override fun close()=synchronized(construction){synchronized(monitor){if(!closed){check(recoveries.remove(this)===this);closed=true}}}
    }
    internal fun reserveRecovery(actual:ApplicationArchiveTrees,expected:ArchiveAdmissionStore,retain:(RecoveryView)->Unit):RecoveryView {
        check(actual===owner.residentJobs.archiveTreeInputs&&actual.ownsRecoveryStore(expected))
        val view=synchronized(construction){
            check(phase=="OPEN"&&store!=null)
            check((expected is View&&expected.issuedBy(this))||(expected is RecoveryView&&expected.issuedBy(this)))
            synchronized(monitor){check(recoveries.isEmpty());RecoveryView(checkNotNull(store)).also{recoveries[it]=it}}
        }
        retain(view) // Actual registry membership BEFORE callback/Engine/metadata work; outside monitors.
        return view
    }
    private inner class View(val generation:ApplicationInfrastructure.Generation,val jobs:ApplicationResidentJobs.Lease):ArchiveAdmissionStore {
        var closed=false
        fun issuedBy(actual:ApplicationArchiveStore)=this@ApplicationArchiveStore===actual
        override val blocked:Boolean get()=observe(this){it.blocked}
        override val poisoned:Boolean get()=observe(this){it.poisoned}
        override val records:List<ArchiveAdmission> get()=observe(this){it.records}
        override fun commit(next:List<ArchiveAdmission>)=operation(this){it.commit(next)}
        override fun upsert(record:ArchiveAdmission)=operation(this){it.upsert(record)}
        override fun removeExact(record:ArchiveAdmission)=operation(this){it.removeExact(record)}
        override fun recognizesRemoval(actual:ArchiveAdmissionRemoval)=observe(this){it.recognizesRemoval(actual)}
        override fun retireRemoval(actual:ArchiveAdmissionRemoval)=operation(this){it.retireRemoval(actual)}
        override fun close()=synchronized(construction){synchronized(monitor){
            if(!closed){check(actors.values.none{it===this}){"Original archive actor remains held"};check(views.remove(this)===this);closed=true}
        }}
    }
    fun snapshot()=synchronized(monitor){opening}?.snapshot()
    fun reopenReady()=synchronized(monitor){views.isEmpty()&&actors.isEmpty()&&recoveries.isEmpty()&&(phase=="NEW"||(phase=="OPEN"&&opening?.snapshot()?.phase=="OPEN"))}
    internal fun preparePrimary(actual:ApplicationInfrastructure.Borrow)=synchronized(construction){
        owner.verifyBorrow(actual);check(phase in setOf("NEW","OPEN"));synchronized(monitor){check(recoveries.isEmpty())}
        if(phase=="NEW"){
            phase="OPENING"
            try{
                val original=GateArchiveAdmissions.open(actual.privateDirectories.getValue("archives")){partial->synchronized(monitor){check(opening==null);opening=partial}}
                store=original;owner.verifyStore(actual.generation,original.binding,original);phase="OPEN"
            }catch(primary:Throwable){primaryFailure=primary;phase="HELD";throw primary}
        }
        val original=checkNotNull(store);owner.verifyStore(actual.generation,original.binding,original)
    }
    private fun borrow(actual:ApplicationInfrastructure.Borrow,jobs:ApplicationResidentJobs.Lease):View=synchronized(construction){
        preparePrimary(actual)
        synchronized(monitor){check(views.size<16);View(actual.generation,jobs).also{views[it]=it}}
    }
    internal fun open(actual:ApplicationInfrastructure.Borrow,jobs:ApplicationResidentJobs.Lease,limits:ArchiveLimits,policy:JobPolicy,
        retain:(RuntimeArchives)->Unit):RuntimeArchives {
        owner.verifyBorrow(actual);owner.residentJobs.verifyLease(jobs,actual.generation)
        val pool=owner.residentJobs.archiveContents(actual)
        pool.setAdmissionBudget(limits.cacheBytes) // future admissions only; original held reservations remain counted
        val view=borrow(actual,jobs)
        // Constructors below are IO-free in native mode. Register the SAME returned
        // actor before any foreign callback, operation or cancellable delivery.
        val actor=RuntimeArchives(jobs.files,pool,limits,view,policy,jobs,owner.residentJobs.archiveInputs,owner.residentJobs.archiveTreeInputs)
        synchronized(monitor){check(views[view]===view&&actors.size<16);actors[actor]=view}
        owner.residentJobs.archiveInputs.attach(actor,jobs,view) // Actual private rows only; never decoded metadata adoption.
        owner.residentJobs.archiveTreeInputs.attach(actor,jobs,view)
        retain(actor)
        return actor
    }
    internal fun verifyActor(actual:RuntimeArchives,jobs:ApplicationResidentJobs.Lease,actualStore:ArchiveAdmissionStore){
        val view=synchronized(monitor){checkNotNull(actors[actual]).also{check(it===actualStore&&views[it]===it&&!it.closed&&phase=="OPEN"&&it.jobs===jobs)}}
        owner.residentJobs.verifyLease(jobs,view.generation)
    }
    internal fun retire(actual:RuntimeArchives){
        val view=synchronized(monitor){checkNotNull(actors[actual])}
        check(actual.locallyReleased()){"Actual archive actor has not completed typed retirement"}
        owner.residentJobs.archiveInputs.detach(actual)
        owner.residentJobs.archiveTreeInputs.detach(actual)
        synchronized(monitor){check(actors.remove(actual)===view)}
        view.close()
    }
    private fun <T> observe(actual:View,action:(GateArchiveAdmissions)->T):T {
        val original=synchronized(monitor){check(views[actual]===actual&&!actual.closed&&phase=="OPEN");checkNotNull(store)}
        return action(original)
    }
    private fun <T> operation(actual:View,action:(GateArchiveAdmissions)->T):T=synchronized(construction){
        owner.verifyGeneration(actual.generation);observe(actual,action)
    }
    internal fun inspectActors():List<RuntimeArchives> = synchronized(monitor){actors.keys.toList()}
    fun requireGenerationReleased(actual:ApplicationInfrastructure.Generation)=synchronized(monitor){
        check(views.keys.none{it.generation===actual}){"Original archive generation remains held"}
    }
    fun close():Outcome<Unit> = synchronized(construction){
        if(phase=="NEW"||phase=="CLOSED"){phase="CLOSED";return@synchronized Outcome.Success(Unit)}
        if(phase!="OPEN"||owner.residentJobs.archiveTreeInputs.hasAnyRows()||synchronized(monitor){views.isNotEmpty()||actors.isNotEmpty()||recoveries.isNotEmpty()})return@synchronized held()
        try{checkNotNull(store).close();phase="CLOSED";Outcome.Success(Unit)}catch(primary:Throwable){primaryFailure=primary;phase="HELD";held()}
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original Application archive resources remain held"))
}
