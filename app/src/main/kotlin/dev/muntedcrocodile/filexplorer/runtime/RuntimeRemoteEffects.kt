package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.IdentityHashMap

/** Original Root's actual lazy-delegate membership. Pure construction/install;
 * actual rows precede native issuer validation/binding. No facts/interface binds a
 * caller-created backend to an engine, and null remains historically unselected. */
internal class RuntimeRemoteEffects(private val actualRoot:Any) {
    private class Row(val owned:OwnedRemoteBackend,val issuer:JobEffectBackendIssuer){
        val close=Mutex();var member:JobEffectBackendMember?=null
        var bound=false;var failed=false;var closing=false;var physicalRetired=false
        var primary:Throwable?=null
    }
    private val monitor=Any()
    private val rows=IdentityHashMap<OwnedRemoteBackend,Row>()
    private var issuer:JobEffectBackendIssuer?=null
    fun install(actual:JobEffectBackendIssuer)=synchronized(monitor){check(issuer==null&&rows.isEmpty());issuer=actual}
    fun selected()=synchronized(monitor){issuer!=null}
    fun bind(owned:OwnedRemoteBackend){
        val actual=synchronized(monitor){
            val source=issuer?:return
            check(rows.size<64&&!rows.containsKey(owned)&&rows.keys.none{it.backend===owned.backend})
            Row(owned,source).also{rows[owned]=it}
        }
        try{
            // Both actual objects retained before native validation or trusted callbacks.
            val member=actual.issuer.register(actualRoot,owned.backend)
            synchronized(monitor){check(rows[owned]===actual);actual.member=member}
            when(val result=owned.bindJobEffects(member)){
                is Outcome.Success->synchronized(monitor){actual.bound=true}
                is Outcome.Failed->throw ContentCloseException(result.failure)
            }
        }catch(primary:Throwable){synchronized(monitor){actual.failed=true;actual.primary=primary};throw primary}
    }
    suspend fun capture(owned:OwnedRemoteBackend,requireEffect:Boolean=false):Outcome<CapturedJobEffectUse?> {
        val member=synchronized(monitor){
            if(issuer==null)return Outcome.Success(null)
            val actual=rows[owned]?:return refused(FailureCode.CHANGED)
            if(!actual.bound||actual.failed||actual.closing||actual.physicalRetired)return refused(FailureCode.DISCONNECTED)
            checkNotNull(actual.member)
        }
        return when(val captured=member.capture(owned.backend)){
            is Outcome.Failed->captured
            is Outcome.Success->if(requireEffect&&captured.value==null)refused(FailureCode.UNSUPPORTED)else captured
        }
    }
    /** This method itself invokes the original sealed canonical closer. Caller facts,
     * successful library close scheduling or a Boolean cannot certify retirement. */
    suspend fun closeAndRetire(owned:OwnedRemoteBackend):Outcome<Unit> {
        val actual=synchronized(monitor){
            if(issuer==null)null else rows[owned]?:return refused(FailureCode.CHANGED)
        }
        if(actual==null)return owned.closeAndJoin() // no library/native IO under any registry monitor
        return actual.close.withLock{
            synchronized(monitor){actual.closing=true}
            if(!actual.physicalRetired){
                val result=try{owned.closeAndJoin()}catch(cancel:CancellationException){throw cancel}
                    catch(primary:Throwable){synchronized(monitor){actual.failed=true;actual.primary=primary};return@withLock refused(FailureCode.IO)}
                if(result is Outcome.Failed)return@withLock result
                synchronized(monitor){actual.physicalRetired=true}
            }
            val member=synchronized(monitor){
                if(actual.failed)return@withLock refused(FailureCode.AMBIGUOUS_OUTCOME)
                actual.member?:return@withLock refused(FailureCode.AMBIGUOUS_OUTCOME)
            }
            val result=try{actual.issuer.retireMetadata(actualRoot,owned.backend,member)}catch(cancel:CancellationException){throw cancel}catch(primary:Throwable){
                synchronized(monitor){actual.failed=true;actual.primary=primary};return@withLock refused(FailureCode.AMBIGUOUS_OUTCOME)
            }
            if(result is Outcome.Success)synchronized(monitor){check(rows.remove(owned)===actual)}
            result
        }
    }
    private fun refused(code:FailureCode)=Outcome.Failed(Failure(code,"Original Root/backend job-effect membership unavailable or held"))
}
