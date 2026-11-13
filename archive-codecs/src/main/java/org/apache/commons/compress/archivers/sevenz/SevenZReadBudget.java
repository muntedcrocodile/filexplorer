/* FileXplorer modification, Apache-2.0. See MODIFICATIONS.md. */
package org.apache.commons.compress.archivers.sevenz;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.tukaani.xz.LZMAInputStream;
import org.tukaani.xz.LZMA2InputStream;

/** Mandatory per-snapshot strict budget. Share this same instance across all opens and
 * retries. Charges are never refunded on failure. No global/thread-local policy or state. */
public final class SevenZReadBudget {
    @FunctionalInterface public interface Checkpoint { void check() throws IOException; }
    public static final class Limits {
        public final long packedBytes, unpackedBytes, workBytes, kdfByteRounds, ratio;
        public final int headerBytes, entries, memoryKiB, passwordBytes;
        public final long milliseconds;
        public Limits(long packedBytes, long unpackedBytes, long workBytes, long kdfByteRounds,
                      long ratio, int headerBytes, int entries, int memoryKiB, int passwordBytes, long milliseconds) {
            if (packedBytes <= 0 || packedBytes > 1073741824L || unpackedBytes <= 0 || unpackedBytes > 2147483648L ||
                workBytes <= 0 || kdfByteRounds <= 0 || ratio < 1 || ratio > 10000 || headerBytes < 1 || headerBytes > 1048576 ||
                milliseconds<1 || milliseconds>600000 || entries < 1 || entries > 10000 || memoryKiB < 1024 || memoryKiB > 65536 || passwordBytes < 0 || passwordBytes > 256)
                throw new IllegalArgumentException("Invalid strict 7z limits");
            this.packedBytes=packedBytes; this.unpackedBytes=unpackedBytes; this.workBytes=workBytes;
            this.kdfByteRounds=kdfByteRounds; this.ratio=ratio; this.headerBytes=headerBytes;
            this.entries=entries; this.memoryKiB=memoryKiB; this.passwordBytes=passwordBytes;this.milliseconds=milliseconds;
        }
    }
    public static final class LimitException extends IOException {
        public LimitException() { super("Strict 7z work or structural limit"); }
    }
    public static final class UnsupportedException extends IOException {
        public UnsupportedException() { super("Unsupported strict 7z coder or graph"); }
    }
    private static final class Shared {
        final Limits limits;
        final long deadline;
        long work, kdf, roundsCompleted, kdfExecutions, memory;
        boolean workPoisoned;
        Shared(Limits limits) { this.limits=limits;deadline=System.nanoTime()+limits.milliseconds*1000000; }
    }
    private final Shared shared;
    private final Limits limits;
    private final Checkpoint checkpoint;
    public SevenZReadBudget(Limits limits, Checkpoint checkpoint) {
        this(new Shared(java.util.Objects.requireNonNull(limits)),checkpoint);
    }
    private SevenZReadBudget(Shared shared,Checkpoint checkpoint) {
        this.shared=shared;this.limits=shared.limits;this.checkpoint=java.util.Objects.requireNonNull(checkpoint);
    }
    /** Immutable operation cancellation view. Counters, deadline and memory ledger stay shared. */
    public SevenZReadBudget forOperation(Checkpoint checkpoint) { return new SevenZReadBudget(shared,checkpoint); }
    private void checkOperation() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Strict 7z operation interrupted");
        checkpoint.check();
        if(System.nanoTime()>shared.deadline)throw new LimitException();
    }
    public void check() throws IOException {
        checkOperation();synchronized(shared){if(shared.workPoisoned)throw new LimitException();}
    }
    public long getKdfByteRoundsReserved() { synchronized(shared){return shared.kdf;} }
    public long getKdfRoundsCompleted() { synchronized(shared){return shared.roundsCompleted;} }
    public long getKdfExecutions() { synchronized(shared){return shared.kdfExecutions;} }
    public long getWorkBytes() { synchronized(shared){return shared.work;} }
    public long getMemoryReserved() { synchronized(shared){return shared.memory;} }
    static long plus(long a,long b) throws IOException { if(a<0 || b<0 || a>Long.MAX_VALUE-b)throw new LimitException(); return a+b; }
    static long times(long a,long b) throws IOException { if(a<0 || b<0 || a!=0 && b>Long.MAX_VALUE/a)throw new LimitException(); return a*b; }
    void work(long n) throws IOException { check();synchronized(shared){chargeWork(n);} }
    private void chargeWork(long n)throws IOException {
        if(shared.workPoisoned || n<0 || n>limits.workBytes-shared.work){shared.work=limits.workBytes;shared.workPoisoned=true;throw new LimitException();}
        shared.work+=n;
    }
    /** Atomically reserve at most the remaining work BEFORE calling a reader/decoder.
     * EOF, short reads and failures never refund the reservation. */
    public int reserveRead(int wanted)throws IOException {
        check();if(wanted<0)throw new IllegalArgumentException("Negative read size");if(wanted==0)return 0;
        synchronized(shared){
            if(shared.workPoisoned || shared.work==limits.workBytes){shared.workPoisoned=true;throw new LimitException();}
            int n=(int)Math.min(wanted,limits.workBytes-shared.work);shared.work+=n;return n;
        }
    }
    private void poison()throws IOException {synchronized(shared){shared.work=limits.workBytes;shared.workPoisoned=true;}throw new LimitException();}
    public void recordExternalWork(long n) throws IOException { work(n); }
    /** Reserve a caller-audited conservative KDF upper bound BEFORE a separately
     * owned codec executes it. Shares the exact original KDF/work/deadline ledger;
     * no refund on short/failed work and no invented execution/rounds-completed facts. */
    public void reserveExternalKdfUpperBound(long upperBound) throws IOException {
        if (upperBound <= 0) throw new IllegalArgumentException("Positive KDF upper bound required");
        check();
        synchronized (shared) {
            long total = plus(shared.kdf, upperBound);
            if (total > limits.kdfByteRounds) throw new LimitException();
            chargeWork(upperBound);
            shared.kdf = total;
        }
    }
    int count(long n) throws IOException { check(); if(n<0 || n>limits.entries)throw new LimitException(); return (int)n; }
    int coders(long n) throws IOException { check(); if(n<1 || n>8)throw new LimitException(); return (int)n; }
    int properties(long n) throws IOException { check(); if(n<0 || n>34)throw new LimitException(); return (int)n; }
    int header(long n) throws IOException { check(); if(n<0 || n>limits.headerBytes)throw new LimitException(); return (int)n; }
    void unpack(long n) throws IOException { check(); if(n<0 || n>limits.unpackedBytes)throw new LimitException(); }
    void range(long position,long size,long actual) throws IOException {
        check(); if(position<0 || size<0 || actual<32 || actual>limits.packedBytes || position>actual || size>actual-position)throw new LimitException();
    }
    void password(byte[] bytes) throws IOException { check(); if(bytes!=null && bytes.length>limits.passwordBytes)throw new LimitException(); }
    void reserveKdf(int power,int salt,int password) throws IOException {
        check(); if(power<0 || power>62 || salt<0 || salt>16 || password<0 || password>limits.passwordBytes)throw new LimitException();
        long cost=times(1L<<power,plus(plus(salt,password),8));
        synchronized(shared){long sum=plus(shared.kdf,cost);if(sum>limits.kdfByteRounds)throw new LimitException();chargeWork(cost);shared.kdf=sum;shared.kdfExecutions=plus(shared.kdfExecutions,1);}
    }
    void directKey(int salt,int password) throws IOException {
        check();if(salt<0 || salt>16 || password<0 || password>limits.passwordBytes)throw new LimitException();
        synchronized(shared){long sum=plus(shared.kdf,32);if(sum>limits.kdfByteRounds)throw new LimitException();chargeWork(32);shared.kdf=sum;shared.kdfExecutions=plus(shared.kdfExecutions,1);}
    }
    void progress(long rounds) throws IOException {synchronized(shared){shared.roundsCompleted=plus(shared.roundsCompleted,rounds);}check();}
    int passwordChars(long chars)throws IOException {check();if(chars<0 || times(chars,2)>limits.passwordBytes)throw new LimitException();return (int)chars;}
    final class ArchiveLease implements AutoCloseable {
        private long reserved;
        private long baseline,decoderPeak;
        private boolean closed;
        private ArchiveLease()throws IOException {baseline=plus(65536,times(limits.headerBytes,8));grow(baseline);}
        void metadata(long entries,long folders,long coders)throws IOException {
            count(entries);count(folders);
            if(coders<0 || coders>times(limits.entries,8))throw new LimitException();
            long extra=plus(times(entries,512),plus(times(folders,256),times(coders,192)));
            baseline=plus(baseline,extra);grow(plus(baseline,decoderPeak));
        }
        void decoders(long memory)throws IOException {decoderPeak=Math.max(decoderPeak,memory);grow(plus(baseline,decoderPeak));}
        void grow(long n)throws IOException {
            check();synchronized(shared){if(closed)throw new LimitException();long extra=n-reserved;if(extra>0){long total=plus(shared.memory,extra);if(total>times(limits.memoryKiB,1024))throw new LimitException();shared.memory=total;reserved=n;}}
        }
        @Override public void close(){synchronized(shared){if(!closed){shared.memory-=reserved;closed=true;}}}
    }
    ArchiveLease openArchive()throws IOException {return new ArchiveLease();}
    java.nio.channels.SeekableByteChannel channel(java.nio.channels.SeekableByteChannel input) {
        return new java.nio.channels.SeekableByteChannel() {
            public int read(java.nio.ByteBuffer b)throws IOException {
                if(!b.hasRemaining()){check();return 0;}
                int request=reserveRead(Math.min(b.remaining(),65536)),limit=b.limit();
                try{b.limit(b.position()+request);int n=input.read(b);if(n>request || n< -1)poison();checkOperation();return n;}finally{b.limit(limit);}
            }
            public int write(java.nio.ByteBuffer b)throws IOException {throw new UnsupportedException();}
            public long position()throws IOException {check();return input.position();}
            public java.nio.channels.SeekableByteChannel position(long position)throws IOException {range(position,0,input.size());input.position(position);return this;}
            public long size()throws IOException {check();long n=input.size();if(n<32 || n>limits.packedBytes)throw new LimitException();return n;}
            public java.nio.channels.SeekableByteChannel truncate(long n)throws IOException {throw new UnsupportedException();}
            public boolean isOpen(){return input.isOpen();}
            public void close()throws IOException {input.close();}
        };
    }
    /** Validate every parsed folder before decoder creation (including unused payload folders). */
    void archive(Archive archive,long actual,boolean encodedHeader,ArchiveLease lease,int passwordBytes) throws IOException {
        check();
        if(archive.folders==null || archive.packSizes==null) {
            if(archive.folders==null && archive.packSizes==null)return; throw new UnsupportedException();
        }
        count(archive.folders.length); count(archive.packSizes.length);
        if(archive.folders.length!=archive.packSizes.length)throw new UnsupportedException();
        long packed=0;for(long n:archive.packSizes)packed=plus(packed,n);
        range(plus(32,archive.packPos),packed,actual);
        if(encodedHeader && archive.folders.length!=1)throw new UnsupportedException();
        long totalUnpacked=0,totalKdf=0;
        for(int i=0;i<archive.folders.length;i++) {
            Folder folder=archive.folders[i]; coders(folder.coders.length);
            if(folder.packedStreams.length!=1 || folder.bindPairs.length!=folder.coders.length-1)throw new UnsupportedException();
            boolean[] in=new boolean[folder.coders.length],out=new boolean[folder.coders.length];
            for(BindPair p:folder.bindPairs) {
                if(p.inIndex<0 || p.inIndex>=in.length || p.outIndex<0 || p.outIndex>=out.length || in[(int)p.inIndex] || out[(int)p.outIndex])throw new UnsupportedException();
                in[(int)p.inIndex]=true;out[(int)p.outIndex]=true;
            }
            long at=folder.packedStreams[0]; Set<Long> seen=new HashSet<>();
            if(at<0 || at>=in.length || in[(int)at])throw new UnsupportedException();
            while(at>=0) {
                if(at>=in.length || !seen.add(at))throw new UnsupportedException();
                long next=-1;for(BindPair p:folder.bindPairs)if(p.outIndex==at)next=p.inIndex;at=next;
            }
            if(seen.size()!=folder.coders.length)throw new UnsupportedException();
            long memory=0;
            long folderWork=0;
            if(folder.unpackSizes.length!=folder.coders.length)throw new UnsupportedException();
            for(long size:folder.unpackSizes) { unpack(size);folderWork=plus(folderWork,size);if(size>times(Math.max(1,archive.packSizes[i]),limits.ratio))throw new LimitException(); }
            totalUnpacked=plus(totalUnpacked,folderWork); if(totalUnpacked>limits.workBytes)throw new LimitException();
            if(encodedHeader)header(folder.getUnpackSize());
            for(Coder coder:folder.coders) {
                if(coder.numInStreams!=1 || coder.numOutStreams!=1)throw new UnsupportedException();
                byte[] p=coder.properties==null?new byte[0]:coder.properties;
                long decoder=65536;
                if(Arrays.equals(coder.decompressionMethodId,new byte[]{0})) { if(p.length!=0)throw new UnsupportedException(); }
                else if(Arrays.equals(coder.decompressionMethodId,new byte[]{3,1,1})) {
                    if(p.length!=5)throw new UnsupportedException();
                    long dict=0;for(int k=0;k<4;k++)dict|=(p[k+1]&255L)<<(8*k);
                    if(dict>times(limits.memoryKiB,1024))throw new LimitException();
                    decoder=times(LZMAInputStream.getMemoryUsage((int)dict,p[0]),1024);
                } else if(Arrays.equals(coder.decompressionMethodId,new byte[]{0x21})) {
                    if(p.length!=1 || (p[0]&255)>39)throw new LimitException();
                    int v=p[0]&255;long dict=(2L|(v&1))<<(v/2+11);
                    if(dict>times(limits.memoryKiB,1024))throw new LimitException();
                    decoder=times(LZMA2InputStream.getMemoryUsage((int)dict),1024);
                } else if(Arrays.equals(coder.decompressionMethodId,new byte[]{6,(byte)0xf1,7,1})) {
                    if(p.length<2 || p.length>34)throw new UnsupportedException();
                    int a=p[0]&255,b=p[1]&255,salt=(a>>>7)+(b>>>4),iv=((a>>>6)&1)+(b&15);
                    if(salt>16 || iv>16 || p.length!=2+salt+iv)throw new UnsupportedException();
                    // Validate exponent/possible per-execution cost now, but debit only actual KDF execution.
                    int power=a&63;
                    long cost=power==63?32:times(1L<<power,plus(plus(salt,passwordBytes),8));
                    totalKdf=plus(totalKdf,cost);
                } else throw new UnsupportedException();
                memory=plus(memory,decoder);if(memory>times(limits.memoryKiB,1024))throw new LimitException();
            }
            lease.decoders(memory);
        }
        synchronized(shared){if(plus(shared.kdf,totalKdf)>limits.kdfByteRounds)throw new LimitException();}
    }
    InputStream stream(InputStream input,long maximum) {
        return new FilterInputStream(input) {
            private long count;
            @Override public int read() throws IOException {byte[] one=new byte[1];return read(one,0,1)<0?-1:one[0]&255;}
            @Override public int read(byte[] b,int o,int n)throws IOException {
                if(o<0 || n<0 || o>b.length-n)throw new IndexOutOfBoundsException();
                check();if(n==0)return 0;if(count==maximum)return -1;
                int request=reserveRead((int)Math.min(Math.min(n,65536),maximum-count));
                int got=in.read(b,o,request);if(got>request || got< -1)poison();
                if(got>0)count=plus(count,got);checkOperation();return got;
            }
            @Override public long skip(long n)throws IOException {byte[] b=new byte[65536];long done=0;while(done<n){int got=read(b,0,(int)Math.min(b.length,n-done));if(got<0)break;done+=got;}return done;}
        };
    }
}
