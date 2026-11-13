package dev.muntedcrocodile.filexplorer.remote

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement
import dev.muntedcrocodile.filexplorer.core.NegativeRetirementContext

/** Immutable NEGATIVE context only. It can refuse retirement, never grant admission,
 * resource ownership, a namespace witness or permission to retire an actual issuer.
 * Unlike Job ancestry it survives withContext(NonCancellable). Nested independent
 * producer tasks retain the parent negative chain to prevent dependency self-joins.
 */
internal class CanonicalProducer private constructor(
    private val manager:Any?,private val owner:Any?,private val previous:CanonicalProducer?,
    private val depth:Int,private val unresolved:Boolean,
):AbstractCoroutineContextElement(Key),ThreadContextElement<CanonicalProducer?>,NegativeRetirementContext{
    companion object Key:CoroutineContext.Key<CanonicalProducer>{
        private val activeThread=ThreadLocal<CanonicalProducer?>()
        fun onThread():CanonicalProducer?=activeThread.get() // NEGATIVE synchronous callback context only
        fun issued(manager:Any,owner:Any,previous:CanonicalProducer?):CanonicalProducer =
            if(previous?.unresolved==true || (previous?.depth?:0)>=64)CanonicalProducer(null,null,null,1,true)
            else CanonicalProducer(manager,owner,previous,(previous?.depth?:0)+1,false)
    }
    override fun updateThreadContext(context:CoroutineContext):CanonicalProducer? =
        activeThread.get().also{activeThread.set(this)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:CanonicalProducer?){
        if(oldState==null)activeThread.remove()else activeThread.set(oldState)
    }
    fun deniesManager(actual:Any):Boolean {
        var value:CanonicalProducer?=this
        while(value!=null){if(value.unresolved||value.manager===actual)return true;value=value.previous}
        return false
    }
    fun deniesOwner(actual:Any):Boolean {
        var value:CanonicalProducer?=this
        while(value!=null){if(value.unresolved||value.owner===actual)return true;value=value.previous}
        return false
    }
}

/** Actual thread-backed IO adapters call this around the SAME registered action.
 * dispatch(context, Runnable) itself does not install ThreadContextElement. Null keeps
 * the exact legacy action path; a captured marker can only deny, never authorize IO.
 */
internal fun <T> withCanonicalProducerOnThread(captured:CanonicalProducer?,action:()->T):T {
    if(captured==null)return action()
    val previous=captured.updateThreadContext(kotlin.coroutines.EmptyCoroutineContext)
    try{return action()}
    finally{captured.restoreThreadContext(kotlin.coroutines.EmptyCoroutineContext,previous)}
}
