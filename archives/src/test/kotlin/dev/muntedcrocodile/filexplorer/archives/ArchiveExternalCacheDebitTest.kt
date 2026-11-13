package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Actual original private pool/native files; release calls here test quota only,
 * never claim genuine engine discard/native catalog/journal acknowledgement. */
class ArchiveExternalCacheDebitTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    @Test fun sameActualDebitSharesFileBudgetSurvivesShrinkAndReleasesExactlyOnceAfterStop()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8));var debit:ArchiveExternalCacheDebit?=null
        val foreign=ArchivePrivateContents.open(f.namespaces,{})
        try{
            val source=ArchiveSources(f.files,f.pool).stageObserved(f.request(4),ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){}
            val before=source.source();val reservation=f.pool.inspect().ok().entries.single().reservedBytes
            val actual=f.pool.reserveManagedCopyBytes(1000){debit=it};assertSame(actual,debit);assertEquals(1000L,actual.reservedBytes)
            f.pool.setAdmissionBudget(reservation+999) // Held file+copy still count; no reset/cancellation.
            try{f.pool.reserveManagedCopyBytes(0){fail("No new debit while over budget")};fail("One shared allowance")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
            assertEquals(before,source.source());assertArrayEquals(byteArrayOf(3,5,8),f.bytes(f.captures.single().first))
            val other=foreign.reserveManagedCopyBytes(1){}
            assertEquals(FailureCode.INVALID_INPUT,(f.pool.releaseManagedCopyBytes(other) as Outcome.Failed).failure.code)
            foreign.releaseManagedCopyBytes(other).ok();foreign.closeAndJoin().ok()
            source.closeAndJoin().ok()
            assertEquals(FailureCode.CONFLICT,(f.pool.closeAndJoin() as Outcome.Failed).failure.code)
            f.pool.releaseManagedCopyBytes(actual).ok() // Test-controlled quota release, not a discard receipt.
            assertEquals(FailureCode.CONFLICT,(f.pool.releaseManagedCopyBytes(actual) as Outcome.Failed).failure.code)
            f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun retentionFailureStillIndexesExactDebitAndBlocksEffectsAndSuccessfulShutdown()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf());var retained:ArchiveExternalCacheDebit?=null
        val original=java.io.IOException("Controlled debit retention failure")
        try{
            val resources=f.gate.snapshot().ownedResources
            try{f.pool.reserveManagedCopyBytes(100){retained=it;throw original};fail("Retention callback failure")}
            catch(caught:java.io.IOException){assertSame(original,caught)}
            assertNotNull(retained);assertEquals(resources,f.gate.snapshot().ownedResources);assertEquals(0,f.opens)
            f.pool.setAdmissionBudget(100)
            try{f.pool.reserveManagedCopyBytes(1){fail("Held debit remains charged")};fail("No overwritten admission")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
            assertTrue(f.pool.closeAndJoin() is Outcome.Failed)
            f.pool.releaseManagedCopyBytes(retained!!).ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun zeroByteDebitsHaveBoundedIdentityCapacityAndAllocateNoNativeResources()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf());val held=ArrayList<ArchiveExternalCacheDebit>()
        try{
            val resources=f.gate.snapshot().ownedResources
            repeat(1000){f.pool.reserveManagedCopyBytes(0){held+=it}}
            try{f.pool.reserveManagedCopyBytes(0){fail("Capacity refusal before callback")};fail("Bounded actual token table")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
            assertEquals(resources,f.gate.snapshot().ownedResources);assertEquals(0,f.opens);assertTrue(f.pool.closeAndJoin() is Outcome.Failed)
            for(actual in held)f.pool.releaseManagedCopyBytes(actual).ok()
            f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
}
