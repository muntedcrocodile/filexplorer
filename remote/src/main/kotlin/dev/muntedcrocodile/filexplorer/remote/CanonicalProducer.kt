package dev.muntedcrocodile.filexplorer.remote

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Immutable NEGATIVE context only. It can refuse retirement, never grant admission,
 * resource ownership, a namespace witness or permission to retire an actual issuer.
 * Unlike Job ancestry it survives withContext(NonCancellable). Nested independent
 * producer tasks retain the parent negative chain to prevent dependency self-joins.
 */
internal class CanonicalProducer private constructor(
    private val manager:Any?,private val owner:Any?,private val previous:CanonicalProducer?,
    private val depth:Int,private val unresolved:Boolean,
):AbstractCoroutineContextElement(Key){
    companion object Key:CoroutineContext.Key<CanonicalProducer>{
        fun issued(manager:Any,owner:Any,previous:CanonicalProducer?):CanonicalProducer =
            if(previous?.unresolved==true || (previous?.depth?:0)>=64)CanonicalProducer(null,null,null,1,true)
            else CanonicalProducer(manager,owner,previous,(previous?.depth?:0)+1,false)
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
