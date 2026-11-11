package org.apache.commons.compress.archivers.sevenz;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class StrictBudgetTest {
    private static SevenZReadBudget.Limits limits(long kdf) {return new SevenZReadBudget.Limits(1<<20,1<<20,1L<<30,kdf,1000,65536,100,32768,256,60000);}
    private static SevenZReadBudget budget(long kdf) {return new SevenZReadBudget(limits(kdf),()->{});}
    private static Path fixture(String name)throws IOException {
        Path p=Files.createTempFile("strict-7z-",".7z");try(InputStream in=StrictBudgetTest.class.getResourceAsStream("/sevenz/"+name)){Files.copy(in,p,StandardCopyOption.REPLACE_EXISTING);}return p;
    }
    private static SevenZFile open(Path p,SevenZReadBudget budget,String password)throws IOException {
        return SevenZFile.builder().setReadBudget(budget).setPassword(password).setSeekableByteChannel(FileChannel.open(p)).get();
    }
    @Test public void mandatoryBudgetAndSetterBoundsPrecedeAllocation()throws Exception {
        try{SevenZFile.builder().setPassword(new char[129]);fail();}catch(SevenZReadBudget.UnsupportedException expected){}
        SevenZReadBudget b=budget(1<<26);
        try{SevenZFile.builder().setReadBudget(b).setPassword(new char[129]);fail();}catch(SevenZReadBudget.LimitException expected){}
        try{SevenZFile.builder().setReadBudget(b).setPassword(new byte[257]);fail();}catch(SevenZReadBudget.LimitException expected){}
        try{SevenZFile.builder().setReadBudget(b).setPassword(new String(new char[129]));fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(0,b.getKdfExecutions());assertEquals(0,b.getMemoryReserved());
    }
    @Test public void actualHiddenAndEncodedHeaderRoundTrips()throws Exception {
        for(String name:new String[]{"plain-aes.7z","hidden-aes.7z","encoded.7z"}) {
            Path p=fixture(name);SevenZReadBudget b=budget(1L<<27);
            try(SevenZFile archive=open(p,b,name.equals("encoded.7z")?null:"FixtureOnly")) {
                int count=0;for(SevenZArchiveEntry entry:archive.getEntries()) {
                    assertNotNull(entry.getName());assertTrue(entry.getName().length()>0);
                    try(InputStream in=archive.getInputStream(entry)) {
                        ByteArrayOutputStream bytes=new ByteArrayOutputStream();byte[] buf=new byte[128];int n;
                        while((n=in.read(buf))!=-1)bytes.write(buf,0,n);
                        assertEquals("archive fixture: café 雪\n",new String(bytes.toByteArray(),"UTF-8"));
                    }count++;
                }
                assertEquals(name.equals("encoded.7z")?20:1,count);
            }finally{Files.delete(p);}
            assertEquals(0,b.getMemoryReserved());
        }
    }
    @Test public void prehashFailureAndActualPasswordByteChargesPersistAcrossViews()throws Exception {
        SevenZReadBudget b=budget(100);
        try{AES256SHA256Decoder.sha256Password(new byte[20],3,new byte[0],b);fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(0,b.getKdfRoundsCompleted());assertEquals(0,b.getKdfExecutions());
        SevenZReadBudget shared=budget(1000);
        byte[] actual=AES256SHA256Decoder.sha256Password(new byte[20],3,new byte[2],shared.forOperation(()->{}));
        assertArrayEquals(AES256SHA256Decoder.sha256Password(new byte[20],3,new byte[2]),actual);
        assertEquals(8*(20+2+8),shared.getKdfByteRoundsReserved());
        AES256SHA256Decoder.sha256Password(new byte[2],3,new byte[0],shared.forOperation(()->{}));
        assertEquals(8*30+8*10,shared.getKdfByteRoundsReserved());assertEquals(16,shared.getKdfRoundsCompleted());
        try{AES256SHA256Decoder.sha256Password(new byte[20],6,new byte[0],shared);fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(16,shared.getKdfRoundsCompleted());
    }
    @Test public void immutableOperationCancellationIsolationAndSharedMemory()throws Exception {
        SevenZReadBudget root=budget(1L<<26);AtomicBoolean cancelled=new AtomicBoolean();
        SevenZReadBudget a=root.forOperation(()->{if(cancelled.get())throw new CancellationException("owned test cancellation");});
        SevenZReadBudget b=root.forOperation(()->{});
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        ExecutorService worker=Executors.newSingleThreadExecutor();
        try {
            Future<?> first=worker.submit(()->{try{a.check();entered.countDown();release.await();a.reserveKdf(2,0,2);throw new AssertionError();}catch(CancellationException expected){}catch(Exception failure){throw new RuntimeException(failure);}});
            assertTrue(entered.await(3,TimeUnit.SECONDS));cancelled.set(true);
            b.reserveKdf(2,0,2);release.countDown();first.get(3,TimeUnit.SECONDS);
            assertEquals(40,root.getKdfByteRoundsReserved());
            SevenZReadBudget.ArchiveLease lease=b.openArchive();
            lease.decoders(20L*1024*1024);
            try(SevenZReadBudget.ArchiveLease other=root.forOperation(()->{}).openArchive()) {
                try{other.decoders(20L*1024*1024);fail();}catch(SevenZReadBudget.LimitException expected){}
            }
            lease.close();assertEquals(0,root.getMemoryReserved());
        }finally{release.countDown();worker.shutdownNow();assertTrue(worker.awaitTermination(3,TimeUnit.SECONDS));}
    }
    @Test public void threadInterruptIsPreserved()throws Exception {
        Thread.currentThread().interrupt();
        try{budget(100).check();fail();}catch(InterruptedIOException expected){assertTrue(Thread.currentThread().isInterrupted());}
        finally{Thread.interrupted();} // only the test restores its own thread for JUnit
    }
    @Test public void structuralAndArithmeticBoundsAreTyped()throws Exception {
        SevenZReadBudget b=budget(100);
        try{b.header(65537);fail();}catch(SevenZReadBudget.LimitException expected){}
        try{b.properties(35);fail();}catch(SevenZReadBudget.LimitException expected){}
        try{b.count(101);fail();}catch(SevenZReadBudget.LimitException expected){}
        try{SevenZReadBudget.plus(Long.MAX_VALUE,1);fail();}catch(SevenZReadBudget.LimitException expected){}
        try{SevenZReadBudget.times(Long.MAX_VALUE,2);fail();}catch(SevenZReadBudget.LimitException expected){}
        try{b.range(Long.MAX_VALUE,1,100);fail();}catch(SevenZReadBudget.LimitException expected){}
    }
    @Test public void hostileAndCancellationCasesRunInKillableProcesses()throws Exception {
        for(String mode:new String[]{"power","dictionary","properties","count","overflow","decoded-header","aggregate","direct63","wrong","cancel","isolation"}) {
            Process process=new ProcessBuilder(System.getProperty("java.home")+"/bin/java","-Xmx128m","-cp",System.getProperty("codec.test.classpath"),CodecHostileProbe.class.getName(),mode).redirectErrorStream(true).start();
            if(!process.waitFor(8,TimeUnit.SECONDS)){process.destroyForcibly();assertTrue(process.waitFor(3,TimeUnit.SECONDS));fail("Killable codec deadline: "+mode);}
            ByteArrayOutputStream output=new ByteArrayOutputStream();byte[] b=new byte[1024];int n;while((n=process.getInputStream().read(b))!=-1)output.write(b,0,n);
            String result=new String(output.toByteArray(),"UTF-8").trim();assertEquals(result,0,process.exitValue());assertEquals("OK "+mode,result);
        }
    }

}
