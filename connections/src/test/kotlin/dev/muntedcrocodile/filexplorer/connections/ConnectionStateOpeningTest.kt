// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.connections

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.*
import java.nio.file.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** NEW holder against actual private FS/descriptors and separate-process record locks.
 * No current Connections factory integration, crypto, network or runtime proof yet. */
class ConnectionStateOpeningTest {
    private class Fixture:AutoCloseable {
        val parent=Files.createTempDirectory("fx-connections-m0-")
        val directory=Files.createDirectory(parent.resolve("connections"))
        val native=CopyOnWriteArrayList<FileChannel>()
        fun actual(path:Path,options:Set<OpenOption>)=FileChannel.open(path,options).also{native.add(it)}
        fun owner(io:ConnectionOpeningIo,claims:ConnectionStateClaims=ConnectionStateClaims())=ConnectionStateOpeningOwner(io,claims)
        fun begin(owner:ConnectionStateOpeningOwner)=owner.begin().also{it.attachService(Any());it.attachState(Any());it.claimDirectory(directory)}
        override fun close(){native.forEach{it.close()};parent.toFile().deleteRecursively()} // exact fixture delegates only; no ledger upgrade
    }
    private fun lockBlocked(path:Path):Boolean {
        val source="import fcntl,sys\nf=open(sys.argv[1],'r+b')\ntry:\n fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB);print('ACQUIRED')\nexcept BlockingIOError:\n print('BLOCKED')\n"
        val child=ProcessBuilder("/usr/bin/python3","-c",source,path.toString()).redirectErrorStream(true).start()
        try{assertTrue(child.waitFor(5,TimeUnit.SECONDS));assertEquals(0,child.exitValue());return child.inputStream.bufferedReader().readText().trim()=="BLOCKED"}
        finally{if(child.isAlive){child.destroy();if(!child.waitFor(1,TimeUnit.SECONDS)){child.destroyForcibly();check(child.waitFor(5,TimeUnit.SECONDS))}}}
    }
    @Test fun canonicalDuplicateRefusesBeforeDescriptorAndPreservesSeparateProcessExclusion(){
        Fixture().use{f->
            val claims=ConnectionStateClaims();val calls=AtomicInteger()
            val io=object:ConnectionOpeningIo{override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit){calls.incrementAndGet();capture(f.actual(path,options))}}
            val first=f.begin(f.owner(io,claims));first.acquirePrimary(f.directory.resolve("owner.lock"));first.completed()
            assertTrue(lockBlocked(f.directory.resolve("owner.lock")));val before=calls.get()
            val duplicate=f.owner(io,claims).begin();duplicate.attachService(Any());duplicate.attachState(Any())
            try{duplicate.claimDirectory(f.parent.resolve("unused/../connections"));fail()}catch(expected:ConnectionException){assertEquals(ConnectionCode.LOCKED,expected.code)}
            assertEquals(before,calls.get());assertEquals(ConnectionOpeningClose.RELEASED,duplicate.closeLocal())
            assertTrue(lockBlocked(f.directory.resolve("owner.lock")));assertEquals(ConnectionOpeningClose.RELEASED,first.closeLocal())
            assertFalse(lockBlocked(f.directory.resolve("owner.lock")))
        }
    }
    @Test fun unexpectedJvmOverlapRetainsDuplicateDescriptorInsteadOfUnlockingOriginal(){
        Fixture().use{f->
            val path=f.directory.resolve("owner.lock");val original=f.actual(path,setOf(StandardOpenOption.CREATE,StandardOpenOption.WRITE));original.tryLock()!!
            val closes=AtomicInteger();val io=object:ConnectionOpeningIo{
                override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit)=capture(f.actual(path,options))
                override fun close(actual:FileChannel){closes.incrementAndGet();actual.close()}
            }
            val owner=f.owner(io);val opening=f.begin(owner)
            try{opening.acquirePrimary(path);fail()}catch(expected:ConnectionException){assertEquals(ConnectionCode.LOCKED,expected.code)}
            repeat(3){assertEquals(ConnectionOpeningClose.HELD,opening.closeLocal())}
            assertEquals(0,closes.get());assertEquals(1,owner.inspect().single().resources)
            assertTrue(owner.inspect().single().failure);assertTrue(lockBlocked(path))
        }
    }
    @Test fun auxiliaryCloseFaultBeforeAndAfterNativeRetainsPrimaryAndNeverRetries(){
        for(after in listOf(false,true))Fixture().use{f->
            val attempts=AtomicInteger();var primary:FileChannel?=null;val primaryCloses=AtomicInteger()
            val io=object:ConnectionOpeningIo{
                override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit){val actual=f.actual(path,options);if(path.fileName.toString()=="owner.lock")primary=actual;capture(actual)}
                override fun close(actual:FileChannel){if(actual===primary){primaryCloses.incrementAndGet();actual.close()}else{attempts.incrementAndGet();if(after)actual.close();throw IOException("Owned aux fault")}}
            }
            val owner=f.owner(io);val opening=f.begin(owner);opening.acquirePrimary(f.directory.resolve("owner.lock"))
            try{opening.force(f.directory);fail()}catch(_:IOException){}
            repeat(3){assertEquals(ConnectionOpeningClose.HELD,opening.closeLocal())}
            assertEquals(1,attempts.get());assertEquals(0,primaryCloses.get());assertEquals(1,owner.inspect().single().uncertainResources)
            assertTrue(lockBlocked(f.directory.resolve("owner.lock")))
        }
    }
    @Test fun finalNativeCloseFaultBeforeAfterNeverNoopUpgradesOrClaimsKernelLockHeld(){
        for(after in listOf(false,true))Fixture().use{f->
            val attempts=AtomicInteger();val io=object:ConnectionOpeningIo{
                override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit)=capture(f.actual(path,options))
                override fun close(actual:FileChannel){attempts.incrementAndGet();if(after)actual.close();throw IOException("Owned primary fault")}
            }
            val claims=ConnectionStateClaims();val owner=f.owner(io,claims);val opening=f.begin(owner);opening.acquirePrimary(f.directory.resolve("owner.lock"));opening.completed()
            repeat(3){assertEquals(ConnectionOpeningClose.HELD,opening.closeLocal())}
            assertEquals(1,attempts.get());assertEquals(ConnectionOpeningExclusion.UNKNOWN,opening.snapshot().exclusion)
            assertEquals(!after,lockBlocked(f.directory.resolve("owner.lock"))) // post-effect fault already released OS lock!
            val duplicate=f.owner(io,claims).begin();duplicate.attachService(Any());duplicate.attachState(Any())
            try{duplicate.claimDirectory(f.directory);fail()}catch(expected:ConnectionException){assertEquals(ConnectionCode.LOCKED,expected.code)}
        }
    }
    @Test fun capturedAcquisitionFailureRetainsActualPartialObjectsAndOriginalCancellation(){
        Fixture().use{f->
            val primary=CancellationException("Owned primary cancellation");val closes=AtomicInteger()
            lateinit var opening:ConnectionStateOpening
            val io=object:ConnectionOpeningIo{
                override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit){
                    assertTrue(opening.snapshot().partialService&&opening.snapshot().partialState)
                    capture(f.actual(path,options));throw primary
                }
                override fun close(actual:FileChannel){closes.incrementAndGet();actual.close()}
            }
            val owner=f.owner(io);opening=f.begin(owner)
            try{opening.acquirePrimary(f.directory.resolve("owner.lock"));fail()}catch(actual:CancellationException){assertSame(primary,actual)}
            assertSame(primary,opening.originalFailureForTest());assertEquals(ConnectionOpeningClose.HELD,opening.closeLocal())
            assertEquals(1,owner.inspect().single().resources);assertEquals(0,closes.get())
        }
    }
    @Test fun callerCancellationIsNeverReplacedByAuxiliaryCloseFailure(){
        Fixture().use{f->
            val cancellation=CancellationException("Owned action cancellation");var ownerChannel:FileChannel?=null
            val io=object:ConnectionOpeningIo{
                override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit){val c=f.actual(path,options);if(path.fileName.toString()=="owner.lock")ownerChannel=c;capture(c)}
                override fun close(actual:FileChannel){if(actual!==ownerChannel)throw IOException("Secondary close fault");actual.close()}
            }
            val owner=f.owner(io);val opening=f.begin(owner);opening.acquirePrimary(f.directory.resolve("owner.lock"))
            try{opening.query(f.directory,setOf(StandardOpenOption.READ)){throw cancellation};fail()}catch(actual:CancellationException){assertSame(cancellation,actual)}
            assertSame(cancellation,opening.originalFailureForTest());assertEquals(ConnectionOpeningClose.HELD,opening.closeLocal())
            assertEquals(1,owner.inspect().single().uncertainResources)
        }
    }
    private open class Delegate(val actual:FileChannel):FileChannel(){
        override fun read(dst:ByteBuffer)=actual.read(dst)
        override fun read(dsts:Array<out ByteBuffer>,offset:Int,length:Int)=actual.read(dsts,offset,length)
        override fun read(dst:ByteBuffer,position:Long)=actual.read(dst,position)
        override fun write(src:ByteBuffer)=actual.write(src)
        override fun write(srcs:Array<out ByteBuffer>,offset:Int,length:Int)=actual.write(srcs,offset,length)
        override fun write(src:ByteBuffer,position:Long)=actual.write(src,position)
        override fun position()=actual.position()
        override fun position(newPosition:Long):FileChannel{actual.position(newPosition);return this}
        override fun size()=actual.size()
        override fun truncate(size:Long):FileChannel{actual.truncate(size);return this}
        override fun force(metaData:Boolean)=actual.force(metaData)
        override fun transferTo(position:Long,count:Long,target:WritableByteChannel)=actual.transferTo(position,count,target)
        override fun transferFrom(src:ReadableByteChannel,position:Long,count:Long)=actual.transferFrom(src,position,count)
        override fun map(mode:MapMode,position:Long,size:Long)=actual.map(mode,position,size)
        override fun lock(position:Long,size:Long,shared:Boolean)=actual.lock(position,size,shared)
        override fun tryLock(position:Long,size:Long,shared:Boolean)=actual.tryLock(position,size,shared)
        override fun implCloseChannel()=actual.close()
    }
    @Test fun boundedReadAndWriteRejectZeroProgressBeforeSpinning(){
        for(mode in listOf("read","write"))Fixture().use{f->
            Files.write(f.directory.resolve("profiles.bin"),byteArrayOf(1));val calls=AtomicInteger()
            val io=object:ConnectionOpeningIo{
                override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit){val c=f.actual(path,options)
                    capture(if(path.fileName.toString()=="owner.lock")c else object:Delegate(c){
                        override fun read(dst:ByteBuffer):Int{calls.incrementAndGet();return 0}
                        override fun write(src:ByteBuffer):Int{calls.incrementAndGet();return 0}
                    })
                }
            }
            val opening=f.begin(f.owner(io));opening.acquirePrimary(f.directory.resolve("owner.lock"))
            try{if(mode=="read")opening.readBounded(f.directory.resolve("profiles.bin"),8)else opening.writeNew(f.directory.resolve("profiles.pending"),byteArrayOf(1));fail()}catch(_:IOException){}
            assertEquals(1,calls.get());assertEquals(ConnectionOpeningClose.RELEASED,opening.closeLocal())
        }
    }
    @Test fun snapshotsRemainResponsiveWhileActualNativeCloseIsBlocked(){
        Fixture().use{f->
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val io=object:ConnectionOpeningIo{
                override fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit)=capture(f.actual(path,options))
                override fun close(actual:FileChannel){entered.countDown();check(release.await(5,TimeUnit.SECONDS));actual.close()}
            }
            val owner=f.owner(io);val opening=f.begin(owner);opening.acquirePrimary(f.directory.resolve("owner.lock"));opening.completed()
            val executor=Executors.newFixedThreadPool(2)
            try{val close=executor.submit<ConnectionOpeningClose>{opening.closeLocal()};assertTrue(entered.await(2,TimeUnit.SECONDS))
                val view=executor.submit<ConnectionOpeningSnapshot>{owner.inspect().single()}.get(1,TimeUnit.SECONDS)
                assertTrue(view.primaryCloseAttempted);assertEquals(ConnectionOpeningPhase.CLOSING,view.phase)
                release.countDown();assertEquals(ConnectionOpeningClose.RELEASED,close.get(2,TimeUnit.SECONDS));assertTrue(owner.inspect().isEmpty())
            }finally{release.countDown();executor.shutdownNow();check(executor.awaitTermination(5,TimeUnit.SECONDS))}
        }
    }
}
