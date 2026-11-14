package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

class EditorReservationContextTest {
    private class Denial:AbstractCoroutineContextElement(Key),NegativeRetirementContext {
        companion object Key:CoroutineContext.Key<Denial>
    }
    private class Positive:AbstractCoroutineContextElement(Key){
        companion object Key:CoroutineContext.Key<Positive>
    }
    @Test fun actualThreadInvocationAndIndependentTaskCopyOnlyFrozenNegatives()=runBlocking {
        assertEquals(EmptyCoroutineContext,currentEditorReservationNegatives())
        val original=SupervisorJob();val independent=SupervisorJob()
        val denial=Denial()
        try{
            val frozen=withContext(original+Dispatchers.Default+Positive()+denial){
                val current=EditorInputProducerContext(currentCoroutineContext().negativeRetirementContext())
                withContext(current){
                    val subset=currentEditorReservationNegatives()
                    assertSame(denial,subset[Denial]);assertSame(current,subset[EditorInputProducerContext])
                    assertNull(subset[Job]);assertNull(subset[ContinuationInterceptor]);assertNull(subset[Positive])
                    runBlocking(NonCancellable){assertSame(subset,currentEditorReservationNegatives())}
                    subset
                }
            }
            original.cancelAndJoin()
            CoroutineScope(independent+Dispatchers.Default).async(context=frozen){
                currentCoroutineContext().ensureActive()
                assertSame(denial,currentEditorReservationNegatives()[Denial])
                assertNull(currentEditorReservationNegatives()[Job])
                assertNull(currentEditorReservationNegatives()[ContinuationInterceptor])
                assertNull(currentEditorReservationNegatives()[Positive])
                runBlocking(NonCancellable){assertSame(denial,currentEditorReservationNegatives()[Denial])}
            }.await()
            assertEquals(EmptyCoroutineContext,currentEditorReservationNegatives())
        }finally{original.cancelAndJoin();independent.cancelAndJoin()}
    }
}
