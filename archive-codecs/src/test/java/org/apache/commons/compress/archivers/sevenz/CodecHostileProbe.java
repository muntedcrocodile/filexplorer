package org.apache.commons.compress.archivers.sevenz;

import java.io.*;
import java.nio.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.zip.CRC32;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

/** All potentially hostile KDF/decoder regressions execute in this killable JVM. */
public final class CodecHostileProbe {
    private static final byte[] AES={6,(byte)0xf1,7,1};
    static SevenZReadBudget.Limits limits(long kdf,int header,int entries) {return new SevenZReadBudget.Limits(1<<20,1<<20,1L<<30,kdf,1000,header,entries,32768,256,60000);}
    static byte[] fixture(String name)throws IOException {try(InputStream in=CodecHostileProbe.class.getResourceAsStream("/sevenz/"+name)){ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buf=new byte[1024];int n;while((n=in.read(buf))!=-1)out.write(buf,0,n);return out.toByteArray();}}
    static int find(byte[] bytes,byte[] pattern) {outer:for(int i=0;i<=bytes.length-pattern.length;i++){for(int j=0;j<pattern.length;j++)if(bytes[i+j]!=pattern[j])continue outer;return i;}throw new AssertionError("Pattern missing");}
    static void crc(byte[] b) {ByteBuffer h=ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);int at=32+(int)h.getLong(12),size=(int)h.getLong(20);CRC32 crc=new CRC32();crc.update(b,at,size);h.putInt(28,(int)crc.getValue());crc.reset();crc.update(b,12,20);h.putInt(8,(int)crc.getValue());}
    static SevenZFile open(Path p,SevenZReadBudget budget,String password)throws IOException {return SevenZFile.builder().setReadBudget(budget).setPassword(password).setSeekableByteChannel(FileChannel.open(p)).get();}
    static void read(SevenZFile file)throws IOException {for(SevenZArchiveEntry e:file.getEntries())try(InputStream in=file.getInputStream(e)){byte[] b=new byte[65536];while(in.read(b)!=-1){}}}
    static void assertTrue(boolean v){if(!v)throw new AssertionError();}
    static void limit(Throwing action)throws Exception {try{action.run();throw new AssertionError("Limit missing");}catch(SevenZReadBudget.LimitException expected){}}
    interface Throwing {void run()throws Exception;}
    public static void main(String[] args)throws Exception {
        Path dir=Files.createTempDirectory("codec-hostile-");Path p=dir.resolve("owned.7z");
        try {
            String mode=args[0];SevenZReadBudget budget=new SevenZReadBudget(limits(1L<<26,65536,100),()->{});
            byte[] bytes=fixture(mode.equals("decoded-header")||mode.equals("aggregate")||mode.equals("cancel")||mode.equals("isolation")||mode.equals("wrong")?"hidden-aes.7z":"plain-aes.7z");
            if(mode.equals("power")){int at=find(bytes,AES)+AES.length+1;bytes[at]=(byte)((bytes[at]&0xc0)|60);crc(bytes);}
            if(mode.equals("dictionary")){int at=find(bytes,new byte[]{0x21,0x21,1});bytes[at+2]=40;crc(bytes);}
            if(mode.equals("properties")){int at=find(bytes,AES)+AES.length;bytes[at]=35;crc(bytes);}
            if(mode.equals("overflow")) {
                int at=find(bytes,new byte[]{0,0,5,1,0x19})+3;byte[] expanded=new byte[bytes.length+8];
                System.arraycopy(bytes,0,expanded,0,at);Arrays.fill(expanded,at,at+9,(byte)0xff);System.arraycopy(bytes,at+1,expanded,at+9,bytes.length-at-1);
                bytes=expanded;ByteBuffer header=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);header.putLong(20,header.getLong(20)+8);crc(bytes);
            }
            if(mode.equals("count")){int at=find(bytes,new byte[]{0,0,5,1,0x19})+3;bytes[at]=101;crc(bytes);}
            if(mode.equals("decoded-header"))budget=new SevenZReadBudget(limits(1L<<26,64,100),()->{});
            if(mode.equals("direct63")) {
                int at=find(bytes,AES)+AES.length+1;
                int a=bytes[at]&255,b=bytes[at+1]&255,salt=(a>>>7)+(b>>>4),iv=((a>>>6)&1)+(b&15);
                byte[] pass="FixtureOnly".getBytes("UTF-16LE"),saltBytes=Arrays.copyOfRange(bytes,at+2,at+2+salt),ivBytes=new byte[16];
                System.arraycopy(bytes,at+2+salt,ivBytes,0,iv);
                Cipher cipher=Cipher.getInstance("AES/CBC/NoPadding");cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(AES256SHA256Decoder.sha256Password(pass,a&63,saltBytes),"AES"),new IvParameterSpec(ivBytes));
                byte[] compressed=cipher.doFinal(Arrays.copyOfRange(bytes,32,64)),key=new byte[32];System.arraycopy(saltBytes,0,key,0,salt);System.arraycopy(pass,0,key,salt,Math.min(pass.length,32-salt));
                cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),new IvParameterSpec(ivBytes));System.arraycopy(cipher.doFinal(compressed),0,bytes,32,32);bytes[at]=(byte)((a&0xc0)|63);crc(bytes);
            }
            Files.write(p,bytes);
            final SevenZReadBudget selected=budget;
            if(Arrays.asList("power","dictionary","properties","count","overflow","decoded-header").contains(mode)) {
                limit(()->{try(SevenZFile file=open(p,selected,"FixtureOnly")){read(file);}});
                assertTrue(selected.getKdfRoundsCompleted()==0 && selected.getKdfExecutions()==0 && selected.getMemoryReserved()==0);
            } else if(mode.equals("aggregate")) {
                for(int i=0;i<2;i++)try(SevenZFile file=open(p,budget.forOperation(()->{}),"FixtureOnly")){read(file);}
                long work=budget.getKdfByteRoundsReserved(),rounds=budget.getKdfRoundsCompleted();
                assertTrue(work==4L*(22+8)*(1L<<19) && rounds==4L*(1L<<19));
                limit(()->{try(SevenZFile file=open(p,selected.forOperation(()->{}),"FixtureOnly")){read(file);}});
                assertTrue(work==budget.getKdfByteRoundsReserved() && rounds==budget.getKdfRoundsCompleted());
            } else if(mode.equals("direct63")) {
                try(SevenZFile file=open(p,budget,"FixtureOnly")){read(file);}
                assertTrue(budget.getKdfRoundsCompleted()==0 && budget.getKdfByteRoundsReserved()==32 && budget.getKdfExecutions()==1);
            } else if(mode.equals("wrong")) {
                try(SevenZFile file=open(p,budget,"wrong")){read(file);throw new AssertionError();}catch(IOException expected){}
                long work=budget.getKdfByteRoundsReserved();assertTrue(work>0 && budget.getMemoryReserved()==0);
                try(SevenZFile file=open(p,budget.forOperation(()->{}),"FixtureOnly")){read(file);}
                assertTrue(budget.getKdfByteRoundsReserved()>work);
            } else if(mode.equals("cancel")||mode.equals("isolation")) {
                CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
                AtomicBoolean first=new AtomicBoolean(),cancelled=new AtomicBoolean();
                CancellationException reason=new CancellationException("Owned codec cancellation");
                SevenZReadBudget view=budget.forOperation(()->{
                    if(selected.getKdfRoundsCompleted()>0 && first.compareAndSet(false,true)) {
                        entered.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
                    }
                    if(cancelled.get())throw reason;
                });
                ExecutorService worker=Executors.newSingleThreadExecutor();
                try {
                    Future<?> task=worker.submit(()->{try(SevenZFile file=open(p,view,"FixtureOnly")){read(file);throw new AssertionError();}catch(CancellationException actual){assertTrue(actual==reason);}catch(IOException e){throw new RuntimeException(e);}});
                    assertTrue(entered.await(3,TimeUnit.SECONDS));long partial=budget.getKdfRoundsCompleted();assertTrue(partial>0 && partial<=1024);
                    if(mode.equals("isolation"))try(SevenZFile file=open(p,budget.forOperation(()->{}),"FixtureOnly")){read(file);}
                    cancelled.set(true);release.countDown();task.get(3,TimeUnit.SECONDS);
                    long stopped=budget.getKdfRoundsCompleted();assertTrue(stopped==partial+(mode.equals("isolation")?2L*(1L<<19):0));
                } finally {release.countDown();worker.shutdownNow();assertTrue(worker.awaitTermination(3,TimeUnit.SECONDS));}
            } else throw new AssertionError("Unknown test mode");
            assertTrue(budget.getMemoryReserved()==0);System.out.println("OK "+mode);
        } finally {Files.deleteIfExists(p);Files.delete(dir);}
    }
}
