package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.NegativeRetirementContext
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Denial only. Actual helper actors must not join their own Application scope,
 * including synchronous callbacks that replace the coroutine context with NC. */
internal class ApplicationHelperOperation:ThreadContextElement<ApplicationHelperOperation?>,
    AbstractCoroutineContextElement(Key),NegativeRetirementContext {
    companion object Key:CoroutineContext.Key<ApplicationHelperOperation>{
        private val current=ThreadLocal<ApplicationHelperOperation?>()
        fun onThread()=current.get()
    }
    override fun updateThreadContext(context:CoroutineContext)=current.get().also{current.set(this)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:ApplicationHelperOperation?){current.set(oldState)}
}
