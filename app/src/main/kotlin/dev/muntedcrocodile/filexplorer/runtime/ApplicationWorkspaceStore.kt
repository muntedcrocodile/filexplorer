package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.PrivateIoMember
import dev.muntedcrocodile.filexplorer.workspace.*
import java.util.IdentityHashMap

/** Native store primary belongs to the Application. Controller.close releases only
 * its actual registered view, never claims that the native owner lock was closed. */
internal class ApplicationWorkspaceStore(private val owner:ApplicationInfrastructure) {
    private val monitor=Any();private val serial=Any()
    private var store:GateWorkspaceStore?=null
    private var opening:GateWorkspaceOpening?=null
    @Volatile private var phase="NEW"
    private var primaryFailure:Throwable?=null
    private val views=IdentityHashMap<View,View>()
    private inner class View(val generation:ApplicationInfrastructure.Generation):WorkspaceStore {
        var closed=false
        override fun load():WorkspaceRecord?=operation(this){it.load()}
        override fun commit(record:WorkspaceRecord)=operation(this){it.commit(record)}
        override fun close()=synchronized(serial){synchronized(monitor){
            if(!closed){check(views.remove(this)===this);closed=true}
        }}
    }
    fun reopenReady()=synchronized(monitor){views.isEmpty()&&(phase=="NEW"||(phase=="OPEN"&&opening?.snapshot()?.phase=="OPEN"))}
    fun snapshot()=synchronized(monitor){opening}?.snapshot()
    internal fun preparePrimary(actual:ApplicationInfrastructure.Borrow,
        factory:(PrivateIoMember,(GateWorkspaceOpening)->Unit)->GateWorkspaceStore)=synchronized(serial){
        owner.verifyBorrow(actual);check(phase in setOf("NEW","OPEN"))
        if(phase=="NEW"){
            phase="OPENING"
            try{
                val original=factory(actual.privateDirectories.getValue("workspace")){partial->synchronized(monitor){check(opening==null);opening=partial}}
                store=original // Actual returned owner retained BEFORE live binding validation.
                owner.verifyStore(actual.generation,original.binding,original);phase="OPEN"
            }catch(primary:Throwable){primaryFailure=primary;phase="HELD";throw primary}
        }
        val original=checkNotNull(store);owner.verifyStore(actual.generation,original.binding,original)
    }
    fun borrow(actual:ApplicationInfrastructure.Borrow,
        factory:(PrivateIoMember,(GateWorkspaceOpening)->Unit)->GateWorkspaceStore,
        retain:(WorkspaceStore)->Unit):WorkspaceStore=synchronized(serial){
        preparePrimary(actual,factory)
        val view=synchronized(monitor){check(views.size<16);View(actual.generation).also{views[it]=it}}
        retain(view) // before any controller/cancellable return can lose the reference
        view
    }
    private fun <T> operation(actual:View,action:(GateWorkspaceStore)->T):T=synchronized(serial){
        owner.verifyGeneration(actual.generation)
        synchronized(monitor){check(views[actual]===actual&&!actual.closed&&phase=="OPEN")}
        action(checkNotNull(store))
    }
    fun requireGenerationReleased(actual:ApplicationInfrastructure.Generation)=synchronized(monitor){
        check(views.keys.none{it.generation===actual}){"Original workspace view remains held"}
    }
    fun close():Outcome<Unit> = synchronized(serial){
        if(phase=="NEW"||phase=="CLOSED"){phase="CLOSED";return@synchronized Outcome.Success(Unit)}
        if(phase!="OPEN"||synchronized(monitor){views.isNotEmpty()})return@synchronized held()
        try{checkNotNull(store).close();phase="CLOSED";Outcome.Success(Unit)}
        catch(primary:Throwable){primaryFailure=primary;phase="HELD";held()}
    }
    private fun held()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original Application workspace store remains held"))
}
