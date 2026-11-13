package org.apache.commons.compress.archivers.sevenz;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class ExternalKdfReservationTest {
    private SevenZReadBudget budget(long work,long kdf) {
        return new SevenZReadBudget(new SevenZReadBudget.Limits(1024,1024,work,kdf,100,1024,100,1024,256,60000),()->{});
    }
    @Test public void sameViewsShareExternalAndActualSevenZKdfWithoutInventingExecutionFacts() throws Exception {
        SevenZReadBudget root=budget(10000,2000), view=root.forOperation(()->{});
        view.reserveExternalKdfUpperBound(1000);
        assertEquals(1000,root.getKdfByteRoundsReserved());assertEquals(1000,root.getWorkBytes());
        assertEquals(0,root.getKdfExecutions());assertEquals(0,root.getKdfRoundsCompleted());
        root.reserveKdf(0,0,0); // actual 7z reservation: (0+0+8)*1 =8.
        assertEquals(1008,view.getKdfByteRoundsReserved());assertEquals(1,root.getKdfExecutions());
        try {view.reserveExternalKdfUpperBound(1000);fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(1008,root.getKdfByteRoundsReserved());assertEquals(1008,root.getWorkBytes());
        view.reserveExternalKdfUpperBound(992);assertEquals(2000,root.getKdfByteRoundsReserved());
        try {root.reserveKdf(0,0,0);fail();}catch(SevenZReadBudget.LimitException expected){}
    }
    @Test public void overflowingOrWorkExhaustingReservationCannotResetOrRefundLedger() throws Exception {
        SevenZReadBudget root=budget(20,Long.MAX_VALUE);
        root.reserveExternalKdfUpperBound(10);
        try {root.reserveExternalKdfUpperBound(Long.MAX_VALUE);fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(10,root.getKdfByteRoundsReserved());
        try {root.reserveExternalKdfUpperBound(11);fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(20,root.getWorkBytes());assertEquals(10,root.getKdfByteRoundsReserved());
        try {root.reserveExternalKdfUpperBound(1);fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(20,root.getWorkBytes());
    }
    @Test public void cancelledOperationRefusesBeforeReservationAndOriginalSharedViewIsUnchanged() throws Exception {
        SevenZReadBudget root=budget(100,100);IOException original=new IOException("Controlled checkpoint cancellation");
        SevenZReadBudget cancelled=root.forOperation(()->{throw original;});
        try {cancelled.reserveExternalKdfUpperBound(10);fail();}catch(IOException actual){assertSame(original,actual);}
        assertEquals(0,root.getWorkBytes());assertEquals(0,root.getKdfByteRoundsReserved());
        root.reserveExternalKdfUpperBound(10);assertEquals(10,cancelled.getKdfByteRoundsReserved());
    }
}
