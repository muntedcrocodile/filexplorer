package dev.muntedcrocodile.filexplorer.archives

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Negative budget accounting only, not Native/source/codec authority. */
class SharedExpansionLedgerTest {
    @Test fun concurrentOperationViewsAtomicallyReserveOnlyOriginalAllowance()=runBlocking {
        val original=Budget(ArchiveLimits(memberBytes=100,expandedBytes=100),null)
        val admitted=AtomicInteger();val refused=AtomicInteger()
        coroutineScope{repeat(20){launch(Dispatchers.Default){
            try{original.forOperation(currentCoroutineContext()[Job]).reserveExpansion(10);admitted.incrementAndGet()}
            catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code);refused.incrementAndGet()}
        }}}
        assertEquals(10,admitted.get());assertEquals(10,refused.get())
        original.reserveExpansion(0)
        try{original.forOperation(null).reserveExpansion(1);fail("No view reset")}catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
    }
    @Test fun cancelledReporterStillPoisonsAllViewsIncludingZeroByteReservations(){
        val original=Budget(ArchiveLimits(memberBytes=100,expandedBytes=100),null)
        val cancelled=Job().also{it.cancel()};val child=original.forOperation(cancelled)
        child.poisonExpansion() // No cancellation check may discard actual overrun evidence.
        for(view in listOf(original,original.forOperation(null))){
            try{view.reserveExpansion(0);fail("Poisoned zero-byte output refused")}catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
        }
    }
}
