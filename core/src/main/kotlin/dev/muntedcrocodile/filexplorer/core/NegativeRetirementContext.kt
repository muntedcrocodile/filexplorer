package dev.muntedcrocodile.filexplorer.core

import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** NEGATIVE lifetime context only: an actual issuer may use it to REFUSE a dependency
 * retirement. It never grants IO, JobUse, admission, disposal, namespace or ownership
 * authority. Generic independent worker scopes copy only these negative elements,
 * never the caller Job, dispatcher, credential context or positive capabilities.
 */
interface NegativeRetirementContext : CoroutineContext.Element

fun CoroutineContext.negativeRetirementContext(): CoroutineContext =
    fold(EmptyCoroutineContext as CoroutineContext) { captured, element ->
        if(element is NegativeRetirementContext) captured + element else captured
    }
