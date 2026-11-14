package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.NegativeRetirementContext
import dev.muntedcrocodile.filexplorer.core.negativeRetirementContext
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Synchronous handoff for the actual explicit reservation invocation only.
 * Empty outside that invocation; never a job/dispatcher/positive capability,
 * admission/closure proof or permission to omit independent owner self-guards. */
fun currentEditorReservationNegatives():CoroutineContext =
    EditorInputProducerContext.onThread()?.negatives ?: EmptyCoroutineContext

internal class EditorInputProducerContext(parent:CoroutineContext):ThreadContextElement<EditorInputProducerContext?>,
    AbstractCoroutineContextElement(Key),NegativeRetirementContext {
    companion object Key:CoroutineContext.Key<EditorInputProducerContext>{
        private val active=ThreadLocal<EditorInputProducerContext?>()
        fun onThread()=active.get()
    }
    // Defensive filtering also keeps accidental wider constructor input negative-only.
    val negatives:CoroutineContext=parent.negativeRetirementContext()+this
    override fun updateThreadContext(context:CoroutineContext)=active.get().also{active.set(this)}
    override fun restoreThreadContext(context:CoroutineContext,oldState:EditorInputProducerContext?){active.set(oldState)}
}
