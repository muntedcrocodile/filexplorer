package dev.muntedcrocodile.filexplorer.core

import kotlin.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class NegativeRetirementContextTest {
    private class Negative:AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:CoroutineContext.Key<Negative>}
    private class Positive:AbstractCoroutineContextElement(Key){companion object Key:CoroutineContext.Key<Positive>}
    @Test fun independentWorkerCopyRetainsOnlyNegativeElementsAndOriginalReferences(){
        val negative=Negative();val positive=Positive()
        val original=positive+negative
        val copied=original.negativeRetirementContext()
        assertSame(negative,copied[Negative]);assertNull(copied[Positive])
        assertSame(positive,original[Positive]);assertSame(negative,original[Negative])
        assertEquals(EmptyCoroutineContext,positive.negativeRetirementContext())
        assertEquals(EmptyCoroutineContext,EmptyCoroutineContext.negativeRetirementContext())
    }
}
