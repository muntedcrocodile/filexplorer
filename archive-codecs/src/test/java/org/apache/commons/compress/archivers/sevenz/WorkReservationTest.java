package org.apache.commons.compress.archivers.sevenz;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.*;
import java.nio.*;
import java.nio.channels.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public class WorkReservationTest {
    private SevenZReadBudget budget(long work) {return new SevenZReadBudget(new SevenZReadBudget.Limits(1024,1024,work,1024,1000,32,1,1024,0,60000),()->{});}
    private static class Counter implements SeekableByteChannel {
        final AtomicInteger bytes=new AtomicInteger();boolean open=true;
        public int read(ByteBuffer b){int n=b.remaining();for(int i=0;i<n;i++)b.put((byte)0);bytes.addAndGet(n);return n;}
        public int write(ByteBuffer b){throw new UnsupportedOperationException();}
        public long position(){return bytes.get();}public SeekableByteChannel position(long n){return this;}
        public long size(){return 100;}public SeekableByteChannel truncate(long n){throw new UnsupportedOperationException();}
        public boolean isOpen(){return open;}public void close(){open=false;}
    }
    @Test public void repeatedReopensCannotReplayParentCounterexample()throws Exception {
        SevenZReadBudget root=budget(3);Counter input=new Counter();int failures=0;
        for(int i=0;i<10;i++) {
            SeekableByteChannel channel=root.forOperation(()->{}).channel(input);
            try{channel.read(ByteBuffer.allocate(2));}catch(SevenZReadBudget.LimitException expected){failures++;}
        }
        assertEquals(3,input.bytes.get());assertEquals(3,root.getWorkBytes());assertEquals(8,failures);
    }
    @Test public void decoderShortReadEofAndFailureReservationsNeverRefund()throws Exception {
        SevenZReadBudget root=budget(3);AtomicInteger calls=new AtomicInteger();
        InputStream input=new InputStream(){public int read(){throw new AssertionError();}public int read(byte[] b,int o,int n)throws IOException{calls.incrementAndGet();throw new IOException("Owned test read failure");}};
        try{root.stream(input,20).read(new byte[3]);fail();}catch(IOException expected){assertFalse(expected instanceof SevenZReadBudget.LimitException);}
        for(int i=0;i<10;i++)try{root.forOperation(()->{}).stream(input,20).read(new byte[3]);fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(1,calls.get());assertEquals(3,root.getWorkBytes());
        SevenZReadBudget eof=budget(3);
        assertEquals(-1,eof.stream(new ByteArrayInputStream(new byte[0]),20).read(new byte[3]));assertEquals(3,eof.getWorkBytes());
        try{eof.stream(new ByteArrayInputStream(new byte[0]),20).read(new byte[3]);fail();}catch(SevenZReadBudget.LimitException expected){}
    }
    @Test public void concurrentOperationViewsReserveBeforeCallingThrough()throws Exception {
        SevenZReadBudget root=budget(3);Counter input=new Counter();CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        InputStream blocking=new InputStream(){public int read(){throw new AssertionError();}public int read(byte[] b,int o,int n)throws IOException{
            entered.countDown();try{if(!release.await(3,TimeUnit.SECONDS))throw new IOException();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
            for(int i=0;i<n;i++)b[o+i]=0;return n;
        }};
        ExecutorService worker=Executors.newSingleThreadExecutor();
        try {
            Future<Integer> first=worker.submit(()->root.forOperation(()->{}).stream(blocking,20).read(new byte[2]));
            assertTrue(entered.await(3,TimeUnit.SECONDS)); // two units reserved, reader still blocked
            assertEquals(1,root.forOperation(()->{}).channel(input).read(ByteBuffer.allocate(2)));
            try{root.channel(input).read(ByteBuffer.allocate(2));fail();}catch(SevenZReadBudget.LimitException expected){}
            release.countDown();assertEquals(2,(int)first.get(3,TimeUnit.SECONDS));
            assertEquals(3,root.getWorkBytes());assertEquals(1,input.bytes.get());
        }finally{release.countDown();worker.shutdownNow();assertTrue(worker.awaitTermination(3,TimeUnit.SECONDS));}
    }
    @Test public void unaccountableOverrunPoisonsViewsAndCancellationStaysPrimary()throws Exception {
        SevenZReadBudget root=budget(10);AtomicInteger calls=new AtomicInteger();
        InputStream bad=new InputStream(){public int read(){throw new AssertionError();}public int read(byte[] b,int o,int n){calls.incrementAndGet();return n+1;}};
        try{root.stream(bad,20).read(new byte[2]);fail();}catch(SevenZReadBudget.LimitException expected){}
        try{root.forOperation(()->{}).stream(bad,20).read(new byte[2]);fail();}catch(SevenZReadBudget.LimitException expected){}
        assertEquals(1,calls.get());assertEquals(10,root.getWorkBytes());
        CancellationException reason=new CancellationException("Original operation cancelled");
        try{root.forOperation(()->{throw reason;}).check();fail();}catch(CancellationException expected){assertSame(reason,expected);}
    }
}
