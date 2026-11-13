// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.IdentityHashMap

/** Concrete actual namespace issuer member. Type/facts alone never authorize the App's
 * mapping registry; that registry must resolve its OWN actual factory/cohort membership. */
class SftpWitnessFactory private constructor(private val issuer:SftpNamespaceOwner,
    private val scope:SftpWitnessScope,private val profile:SftpProfile) {
    private enum class Stage { RESERVED, NO_ISSUER, CHECKING, ISSUER_STARTED, CONSTRUCTING, RETURNED, HELD }
    private class Slot(val opening:SftpClientOpening) {
        var stage=Stage.RESERVED;var actual:SftpConnection?=null;var required:SftpNamespaceOwner.Required?=null
        var primary:Throwable?=null;val producerDone=CompletableDeferred<Unit>()
    }
    private val gate=Any()
    private val openings=SftpClientOpenings(64)
    private val slots=IdentityHashMap<SftpClientOpening,Slot>()
    private val clients=IdentityHashMap<SftpConnection,Slot>()
    private var backend:SftpStorageBackend?=null
    private var stopped=false
    internal fun requireActive()=synchronized(gate){check(!stopped)}
    internal fun stopIfEmpty()=synchronized(gate){check(slots.isEmpty());stopped=true}
    internal fun bindBackend(actual:SftpStorageBackend) {
        issuer.requireFactory(this,scope,profile)
        synchronized(gate){check(!stopped&&(backend==null||backend===actual));backend=actual}
    }
    internal fun reserveOpening(actualBackend:SftpStorageBackend):SftpClientOpening {
        synchronized(gate){check(!stopped&&backend===actualBackend);check(slots.size<64)
            return openings.reserve().also{slots[it]=Slot(it)}}
    }
    internal fun inspectOpenings(actualBackend:SftpStorageBackend):List<SftpClientOpening.Facts> {
        synchronized(gate){check(backend===actualBackend)}
        return openings.inspect()
    }
    internal fun open(profile:SftpProfile,released:(SftpConnection)->Unit,held:SftpOwnedCustody,
        actualOpening:SftpClientOpening,capture:(SftpConnection)->Unit):SftpConnection {
        val slot=synchronized(gate){check(backend!=null);checkNotNull(slots[actualOpening]).also{check(it.stage==Stage.RESERVED);it.stage=Stage.CHECKING}}
        openings.requireMember(actualOpening)
        try {
            issuer.requireFactory(this,scope,profile)
            synchronized(gate){slot.stage=Stage.ISSUER_STARTED}
            val required=issuer.reserveConnection(scope,profile)
            synchronized(gate){slot.required=required;slot.stage=Stage.CONSTRUCTING}
            val actual=SftpConnection.witnessedOwned(profile,released,required,held,actualOpening,{c->
                val dual=checkNotNull(required.dual)
                c.requireWitnessedOwned(required,checkNotNull(dual.state),actualOpening,dual.custody)
                synchronized(gate){check(slot.actual==null);slot.actual=c;clients[c]=slot}
                capture(c) // factory owns SAME actual before backend consumer can fail
            })
            synchronized(gate){check(slot.actual===actual);slot.stage=Stage.RETURNED}
            return actual
        } catch(primary:Throwable) {
            synchronized(gate){if(slot.primary==null)slot.primary=primary
                // Keep exact no-issuer-start provenance, not a missing-reference inference.
                if(slot.stage!=Stage.CHECKING)slot.stage=Stage.HELD}
            throw primary
        } finally {slot.producerDone.complete(Unit)}
    }
    /** Attribution only. No claim that a historical/current mapping is usable. */
    internal fun verifyClient(actualBackend:SftpStorageBackend,actual:SftpConnection):Outcome<Unit> = result {
        val slot=synchronized(gate){check(backend===actualBackend);checkNotNull(clients[actual])}
        openings.requireMember(slot.opening)
        val required=checkNotNull(slot.required);val dual=checkNotNull(required.dual)
        check(slot.actual===actual)
        actual.requireWitnessedOwned(required,checkNotNull(dual.state),slot.opening,dual.custody)
    }
    /** Current witness for the exact central allocator client. Startup/identity failure
     * is refusal; no nullable legacy path, cached last report or copied facts substitute. */
    internal fun resolveClientReport(actualBackend:SftpStorageBackend,actual:SftpConnection):Outcome<SftpNamespaceReport> = try {
        when(val checked=verifyClient(actualBackend,actual)){
            is Outcome.Failed->checked
            is Outcome.Success->{
                val slot=synchronized(gate){checkNotNull(clients[actual])}
                actual.requireCanonicalOwnedWitness()
                Outcome.Success(issuer.reportForClient(checkNotNull(slot.required),actual))
            }
        }
    }catch(cancel:CancellationException){throw cancel}
     catch(_:Exception){Outcome.Failed(Failure(FailureCode.CHANGED,"Actual client namespace witness unavailable"))}
    /** Actual backend anchor -> SAME client -> SAME issuer report. Still requires the
     * Application's original cohort/route registry; this is not mapped-tab authority. */
    fun anchorReport(actualBackend:SftpStorageBackend,actualAnchor:SftpCanonicalAnchor):Outcome<SftpNamespaceReport> = try {
        resolveClientReport(actualBackend,actualBackend.anchorClient(actualAnchor))
    }catch(cancel:CancellationException){throw cancel}
     catch(_:Exception){Outcome.Failed(Failure(FailureCode.DENIED,"Foreign or retired canonical anchor"))}
    internal suspend fun retireClient(actualBackend:SftpStorageBackend,actual:SftpConnection):Outcome<Unit> {
        val slot=try{synchronized(gate){check(backend===actualBackend);checkNotNull(clients[actual])}}
            catch(_:Exception){return refused()}
        return retireOpening(actualBackend,slot.opening)
    }
    /** Original producer must finish; absence of c/Required never certifies unknown IO.
     * Known pre-issuer refusal may retire its untouched opening. Opaque partial failure
     * remains held until actual joint retirement is available, never replayed/evicted. */
    internal suspend fun retireOpening(actualBackend:SftpStorageBackend,actualOpening:SftpClientOpening):Outcome<Unit> = try {
        val slot=synchronized(gate){check(backend===actualBackend);checkNotNull(slots[actualOpening])}
        val untouched=synchronized(gate){if(slot.stage==Stage.RESERVED){slot.stage=Stage.NO_ISSUER;true}else false}
        if(untouched)slot.producerDone.complete(Unit)
        slot.producerDone.await()
        val noIssuer=synchronized(gate){slot.stage==Stage.CHECKING||slot.stage==Stage.NO_ISSUER}
        if(!noIssuer&&synchronized(gate){slot.stage!=Stage.RETURNED||slot.actual==null||slot.required==null})
            throw IOException("Factory issuer/partial construction outcome held")
        val facts=if(noIssuer){actualOpening.requestClose();actualOpening.awaitRetirement()}
            else actualOpening.awaitRetirement()
        if(facts.phase!=SftpClientOpening.Phase.RETIRED)throw IOException("Factory opening still held")
        openings.retire(actualOpening)
        synchronized(gate){check(slots.remove(actualOpening)===slot);slot.actual?.let{check(clients.remove(it)===slot)}}
        Outcome.Success(Unit)
    } catch(cancel:CancellationException){throw cancel}
      catch(_:Exception){refused()}
    internal fun hasChildren():Boolean=synchronized(gate){slots.isNotEmpty()}
    private fun result(action:()->Unit):Outcome<Unit> = try{action();Outcome.Success(Unit)}catch(_:Exception){refused()}
    private fun refused()=Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual witnessed client/opening remains held or foreign"))
    internal companion object {
        fun issued(owner:SftpNamespaceOwner,scope:SftpWitnessScope,profile:SftpProfile)=SftpWitnessFactory(owner,scope,profile)
    }
}
