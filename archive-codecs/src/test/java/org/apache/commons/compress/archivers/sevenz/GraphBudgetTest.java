package org.apache.commons.compress.archivers.sevenz;

import org.junit.Test;
import static org.junit.Assert.*;

public class GraphBudgetTest {
    private SevenZReadBudget budget(long kdf,int memory) {return new SevenZReadBudget(new SevenZReadBudget.Limits(1024,1024,100000,kdf,1000,32,2,memory,2,60000),()->{});}
    private Archive archive(Coder[] coders,BindPair[] pairs) {
        Folder folder=new Folder();folder.coders=coders;folder.bindPairs=pairs;folder.packedStreams=new long[]{0};
        folder.totalInputStreams=coders.length;folder.totalOutputStreams=coders.length;folder.unpackSizes=new long[coders.length];java.util.Arrays.fill(folder.unpackSizes,16);
        Archive archive=new Archive();archive.packPos=0;archive.packSizes=new long[]{16};archive.folders=new Folder[]{folder};return archive;
    }
    @Test public void aggregateCoderWorkIsRefusedBeforeAnyHashExecutes()throws Exception {
        SevenZReadBudget budget=budget(100,1024);
        Coder aes=new Coder(new byte[]{6,(byte)0xf1,7,1},1,1,new byte[]{3,0});
        try(SevenZReadBudget.ArchiveLease lease=budget.openArchive()) {
            try{budget.archive(archive(new Coder[]{aes,aes},new BindPair[]{new BindPair(1,0)}),100,false,lease,2);fail();}
            catch(SevenZReadBudget.LimitException expected){}
        }
        assertEquals(0,budget.getKdfExecutions());assertEquals(0,budget.getKdfRoundsCompleted());assertEquals(0,budget.getMemoryReserved());
    }
    @Test public void disconnectedGraphAndUnauditedMethodsRefuseBeforeDecode()throws Exception {
        SevenZReadBudget budget=budget(1000,1024);Coder copy=new Coder(new byte[]{0},1,1,null);
        try(SevenZReadBudget.ArchiveLease lease=budget.openArchive()) {
            try{budget.archive(archive(new Coder[]{copy,copy},new BindPair[]{new BindPair(1,1)}),100,false,lease,0);fail();}catch(SevenZReadBudget.UnsupportedException expected){}
            try{budget.archive(archive(new Coder[]{new Coder(new byte[]{4},1,1,null)},new BindPair[]{}),100,false,lease,0);fail();}catch(SevenZReadBudget.UnsupportedException expected){}
        }
        assertEquals(0,budget.getMemoryReserved());
    }
    @Test public void dictionaryPlusMetadataAndHeaderReservationsAreAggregate()throws Exception {
        SevenZReadBudget budget=budget(1000,1024);
        Coder dictionary=new Coder(new byte[]{0x21},1,1,new byte[]{16}); // 1MiB dictionary, plus overhead
        try(SevenZReadBudget.ArchiveLease lease=budget.openArchive()) {
            try{budget.archive(archive(new Coder[]{dictionary},new BindPair[]{}),100,false,lease,0);fail();}catch(SevenZReadBudget.LimitException expected){}
        }
        assertEquals(0,budget.getMemoryReserved());assertEquals(0,budget.getKdfExecutions());
    }
}
