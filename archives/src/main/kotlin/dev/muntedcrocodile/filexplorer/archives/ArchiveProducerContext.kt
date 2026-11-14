package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.NegativeRetirementContext
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Denial only. An actual independent archive producer installs this marker before
 * any retention callback. It survives synchronous runBlocking(NC) on that same
 * thread; task inheritance copies only the existing negative context subset. */
internal class ArchiveProducerContext private constructor():AbstractCoroutineContextElement(Key),
    ThreadContextElement<Boolean?>,NegativeRetirementContext {
    companion object Key:CoroutineContext.Key<ArchiveProducerContext>{
        private val active=ThreadLocal<Boolean?>()
        fun issued()=ArchiveProducerContext()
        fun onThread()=active.get()==true
    }
    override fun updateThreadContext(context:CoroutineContext):Boolean?=active.get().also{active.set(true)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:Boolean?){if(oldState==null)active.remove()else active.set(oldState)}
}

/** Root must check this before NC or joining ANY dependency. False grants no close,
 * graph, job, capability, membership or successful-settlement authority. */
fun hasArchiveRetirementDependencyOnCurrentThread():Boolean=ArchiveProducerContext.onThread()

internal fun CoroutineContext.deniesArchiveRetirement():Boolean =
    hasArchiveRetirementDependencyOnCurrentThread()||fold(false){denied,element->denied||element is NegativeRetirementContext}

/** Synchronous foreign retention callback: denial only, no Job/scope allocation. */
internal inline fun <T> withArchiveProducerOnThread(action:()->T):T {
    val marker=ArchiveProducerContext.issued();val context=kotlin.coroutines.EmptyCoroutineContext
    val previous=marker.updateThreadContext(context)
    try{return action()}finally{marker.restoreThreadContext(context,previous)}
}
