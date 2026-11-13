// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.connections

import java.nio.file.Path
import dev.muntedcrocodile.filexplorer.storage.PrivateIoMember
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException

/** Public facts/marker implementations confer no membership. Resolve through THAT owner. */
interface ConnectionServiceLease
data class ConnectionsOpeningFacts(val id:Long,val phase:String,val resources:Int,val uncertainResources:Int,
    val primaryCloseAttempted:Boolean,val partialService:Boolean,val partialState:Boolean,val failure:Boolean,
    val exclusion:String,val serviceLeases:Int)
sealed interface ConnectionsOwnedOpen {
    data class Ready(val service:Connections,val lease:ConnectionServiceLease):ConnectionsOwnedOpen
    data class Held(val opening:ConnectionsOpeningFacts):ConnectionsOwnedOpen
    data class Refused(val code:ConnectionCode):ConnectionsOwnedOpen
}
sealed interface ConnectionServiceRelease {
    data object ReleasedReference:ConnectionServiceRelease
    data object ReleasedService:ConnectionServiceRelease
    data class HeldReferences(val opening:ConnectionsOpeningFacts):ConnectionServiceRelease
    data class HeldUnconfirmed(val opening:ConnectionsOpeningFacts):ConnectionServiceRelease
}

/** Requested-only Application store custody. Trusted private directory, never user content.
 * Registry monitors contain only bounded object admission; no IO/caller callbacks. */
class ConnectionsOwner internal constructor(private val openings:ConnectionStateOpeningOwner){
    constructor():this(ConnectionStateOpeningOwner())
    private class Lease(val service:Connections,val opening:ConnectionStateOpening):ConnectionServiceLease {var releasing=false}
    private val gate=Any();private val leases=IdentityHashMap<ConnectionServiceLease,Lease>();private var pending=0
    fun open(directory:Path,keys:CredentialKeys=AndroidKeyStoreKeys()):ConnectionsOwnedOpen=openActual(directory,keys,{},false)
    /** Actual trusted member is required; no raw UI path selects gate authority. */
    fun open(member:PrivateIoMember,directory:Path,keys:CredentialKeys=AndroidKeyStoreKeys()):ConnectionsOwnedOpen=
        openActual(directory,keys,{},false,member)
    internal fun legacy(directory:Path,keys:CredentialKeys,fault:(String)->Unit):ConnectionResult<Connections> =
        when(val result=openActual(directory,keys,fault,true)){
            is ConnectionsOwnedOpen.Ready->ConnectionResult.Success(result.service)
            is ConnectionsOwnedOpen.Held->ConnectionResult.Failed(ConnectionCode.IO)
            is ConnectionsOwnedOpen.Refused->ConnectionResult.Failed(result.code)
        }
    private fun openActual(directory:Path,keys:CredentialKeys,fault:(String)->Unit,legacy:Boolean,member:PrivateIoMember?=null):ConnectionsOwnedOpen {
        synchronized(gate){if(leases.size+pending>=64)return ConnectionsOwnedOpen.Refused(ConnectionCode.LIMIT);pending++}
        var opening:ConnectionStateOpening?=null
        try{
            val actual=openings.begin();opening=actual
            val service=Connections.construct(this,actual,directory,keys,fault,member)
            actual.completed()
            val lease=Lease(service,actual)
            synchronized(gate){leases[lease]=lease}
            if(legacy)service.bindLegacy(lease)
            return ConnectionsOwnedOpen.Ready(service,lease)
        }catch(primary:Throwable){
            val actual=opening
            actual?.failure(primary)
            val released=try{actual?.closeLocal()==ConnectionOpeningClose.RELEASED}catch(_:Throwable){false}
            if(primary is CancellationException)throw primary // original, after actual custody/cleanup
            if(primary !is Exception)throw primary
            return if(actual!=null&&!released)ConnectionsOwnedOpen.Held(facts(actual))
                else ConnectionsOwnedOpen.Refused((primary as? ConnectionException)?.code?:ConnectionCode.IO)
        }finally{synchronized(gate){pending--}}
    }
    fun inspect():List<ConnectionsOpeningFacts> = openings.inspect().map{snapshot->
        val count=synchronized(gate){leases.values.count{it.opening.id==snapshot.id}}
        snapshot.facts(count)
    }
    private fun ConnectionOpeningSnapshot.facts(count:Int)=ConnectionsOpeningFacts(id,phase.name,resources,uncertainResources,
        primaryCloseAttempted,partialService,partialState,failure,exclusion.name,count)
    internal fun facts(opening:ConnectionStateOpening):ConnectionsOpeningFacts {
        val count=synchronized(gate){leases.values.count{it.opening===opening}}
        return opening.snapshot().facts(count)
    }
    fun retain(lease:ConnectionServiceLease):ConnectionResult<ConnectionServiceLease> = result{
        synchronized(gate){
            val actual=leases[lease]?:fail(ConnectionCode.INVALID)
            if(actual.releasing||!actual.service.admissionOpen)fail(ConnectionCode.CLOSED)
            if(leases.size+pending>=64)fail(ConnectionCode.LIMIT)
            Lease(actual.service,actual.opening).also{leases[it]=it}
        }
    }
    fun resolve(lease:ConnectionServiceLease):ConnectionResult<Connections> = result{
        synchronized(gate){(leases[lease]?:fail(ConnectionCode.INVALID)).service}
    }
    internal fun otherLeases(service:Connections,excluding:ConnectionServiceLease?):Int=synchronized(gate){
        if(excluding!=null){val actual=leases[excluding]?:fail(ConnectionCode.INVALID);check(actual.service===service&&actual.releasing)}
        leases.entries.count{it.value.service===service&&it.key!==excluding}
    }
    fun release(lease:ConnectionServiceLease):ConnectionServiceRelease {
        val member=synchronized(gate){
            val actual=leases[lease]?:throw ConnectionException(ConnectionCode.INVALID)
            if(!actual.releasing&&leases.values.count{it.service===actual.service}>1){leases.remove(lease);return ConnectionServiceRelease.ReleasedReference}
            if(actual.releasing)null else actual.also{it.releasing=true}
        }
        if(member==null){val retained=synchronized(gate){leases[lease]}?:throw ConnectionException(ConnectionCode.INVALID)
            return ConnectionServiceRelease.HeldReferences(facts(retained.opening))}
        try{
            val outcome=member.service.finishClose(lease)
            if(outcome==ConnectionServiceRelease.ReleasedService)synchronized(gate){check(leases.remove(lease)===member)}
            return outcome
        }finally{synchronized(gate){if(leases[lease]===member)member.releasing=false}}
    }
    internal fun closeLegacy(lease:ConnectionServiceLease)=release(lease)
    companion object {internal val legacy=ConnectionsOwner()}
}
