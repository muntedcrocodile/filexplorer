// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import java.io.IOException
import java.nio.*
import java.nio.channels.*
import java.nio.file.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Actual private filesystem descriptors. Close hooks can fail BEFORE or AFTER the
 * owned native FileChannel/FileLock operation. Only test teardown touches raw delegates. */
class HelperJournalCustodyTest {
    private val native=mutableListOf<FileChannel>()
    private val openingOwners=mutableListOf<HelperJournalOpeningOwner>()
    private fun fixtureOwner(channels:(Path,Set<OpenOption>,java.nio.file.attribute.FileAttribute<*>?)->FileChannel)=
        HelperJournalOpeningOwner.fixture(channels=channels).also{openingOwners.add(it)}
    @After fun exactOwnedFixtureCleanup(){native.forEach{it.close()}} // no production bypass/reclassification
    private fun root()=Files.createTempDirectory("fx-helper-custody-")
    private fun actual(p:Path,o:Set<OpenOption>,a:java.nio.file.attribute.FileAttribute<*>?):FileChannel=
        (if(a==null)FileChannel.open(p,o)else FileChannel.open(p,o,a)).also{native.add(it)}
    private fun admission()=HelperJournalRecord.Open(HelperIdentity(UUID.randomUUID().toString(),UUID.randomUUID().toString()),"account","01".repeat(16),1,HelperStartStage.ADMITTED)
    private open class Delegate(val raw:FileChannel):FileChannel(){
        override fun read(dst:ByteBuffer)=raw.read(dst)
        override fun read(dsts:Array<out ByteBuffer>,offset:Int,length:Int)=raw.read(dsts,offset,length)
        override fun read(dst:ByteBuffer,position:Long)=raw.read(dst,position)
        override fun write(src:ByteBuffer)=raw.write(src)
        override fun write(srcs:Array<out ByteBuffer>,offset:Int,length:Int)=raw.write(srcs,offset,length)
        override fun write(src:ByteBuffer,position:Long)=raw.write(src,position)
        override fun position()=raw.position()
        override fun position(newPosition:Long):FileChannel{raw.position(newPosition);return this}
        override fun size()=raw.size()
        override fun truncate(size:Long):FileChannel{raw.truncate(size);return this}
        override fun force(metaData:Boolean)=raw.force(metaData)
        override fun transferTo(position:Long,count:Long,target:WritableByteChannel)=raw.transferTo(position,count,target)
        override fun transferFrom(src:ReadableByteChannel,position:Long,count:Long)=raw.transferFrom(src,position,count)
        override fun map(mode:MapMode,position:Long,size:Long)=raw.map(mode,position,size)
        override fun lock(position:Long,size:Long,shared:Boolean)=raw.lock(position,size,shared)
        override fun tryLock(position:Long,size:Long,shared:Boolean)=raw.tryLock(position,size,shared)
        override fun implCloseChannel()=raw.close()
    }
    @Test fun constructorAuxiliaryCloseFailureKeepsActualResourcesAndDoesNotReleaseExclusion(){
        for(after in listOf(false,true)){
            val closes=AtomicInteger();val primaryCloses=AtomicInteger()
            val owner=fixtureOwner(channels={p,o,a->val raw=actual(p,o,a)
                object:Delegate(raw){override fun implCloseChannel(){
                    if(p.fileName.toString()=="terminal-ssh-owner.anchor.next"){
                        closes.incrementAndGet();if(after)raw.close();throw IOException("Owned auxiliary close fault")
                    }
                    if(p.fileName.toString()=="terminal-ssh-owner.lock")primaryCloses.incrementAndGet()
                    raw.close()
                }}
            })
            val root=root();val result=owner.open(root) as HelperJournalOpenResult.Held
            assertFalse(result.opening.published);assertTrue(result.opening.logicalHeld);assertTrue(result.opening.unconfirmed>0)
            assertTrue(result.opening.actualResources>=3);assertEquals(0,primaryCloses.get());assertEquals(1,closes.get())
            repeat(2){assertEquals(result,owner.open(root));assertEquals(1,closes.get())}
            assertTrue(owner.inspection().single().hasPrimaryFailure)
        }
    }
    @Test fun postInitAuxiliaryCloseFailurePoisonsAndKeepsPrimaryAndOriginalFailure(){
        for(after in listOf(false,true)){
            var armed=false;val attempts=AtomicInteger();val primaryCloses=AtomicInteger()
            val original=IOException("Owned primary write failure")
            val owner=fixtureOwner(channels={p,o,a->val raw=actual(p,o,a)
                object:Delegate(raw){
                    override fun write(src:ByteBuffer):Int {if(armed&&p.fileName.toString()=="state-v1.next")throw original;return raw.write(src)}
                    override fun implCloseChannel(){
                        if(armed&&p.fileName.toString()=="state-v1.next"){
                            attempts.incrementAndGet();if(after)raw.close();throw IOException("Owned secondary close failure")
                        }
                        if(p.fileName.toString()=="terminal-ssh-owner.lock")primaryCloses.incrementAndGet();raw.close()
                    }
                }
            })
            val journal=(owner.open(root()) as HelperJournalOpenResult.Ready).journal;armed=true
            assertTrue(journal.transact(0,admission()) is HelperPersistResult.Uncertain)
            assertSame(original,owner.fixturePrimaryFailures().single())
            assertEquals(HelperJournalCloseResult.Held,journal.closeLocalLock())
            repeat(2){assertEquals(HelperJournalCloseResult.Held,journal.closeLocalLock());assertTrue(journal.transact(0,admission()) is HelperPersistResult.Uncertain)}
            assertEquals(1,attempts.get());assertEquals(0,primaryCloses.get());assertTrue(owner.inspection().single().logicalHeld)
        }
    }
    @Test fun lastLockReleaseOrChannelCloseFailureCannotRetryNoopIntoReleased(){
        for(target in listOf("lease","channel")) for(after in listOf(false,true)){
            val releases=AtomicInteger();val closes=AtomicInteger()
            val owner=fixtureOwner(channels={p,o,a->val raw=actual(p,o,a)
                if(p.fileName.toString()!="terminal-ssh-owner.lock")raw else object:Delegate(raw){
                    override fun tryLock(position:Long,size:Long,shared:Boolean):FileLock?{
                        val lease=raw.tryLock(position,size,shared)?:return null
                        return object:FileLock(this,position,size,shared){
                            override fun isValid()=lease.isValid
                            override fun release(){releases.incrementAndGet();if(target=="lease"){
                                if(after)lease.release();throw IOException("Owned lock release uncertainty")
                            };lease.release()}
                        }
                    }
                    override fun implCloseChannel(){closes.incrementAndGet();if(target=="channel"){
                        if(after)raw.close();throw IOException("Owned last-channel close uncertainty")
                    };raw.close()}
                }
            })
            val journal=(owner.open(root()) as HelperJournalOpenResult.Ready).journal
            assertEquals(HelperJournalCloseResult.Held,journal.closeLocalLock())
            repeat(3){assertEquals(HelperJournalCloseResult.Held,journal.closeLocalLock())}
            assertEquals(1,releases.get());assertEquals(if(target=="channel")1 else 0,closes.get())
            assertTrue(journal.snapshot().poisoned);assertTrue(owner.inspection().single().logicalHeld)
            // after=true may already release kernel exclusion: logical HELD is all we claim.
        }
    }
    @Test fun zeroProgressReadAndWriteRefuseWithoutSpinAndKeepOpeningInspection(){
        for(mode in listOf("read","write")){
            val root=root()
            if(mode=="read"){
                val first=fixtureOwner(channels=::actual)
                (first.open(root) as HelperJournalOpenResult.Ready).journal.closeFixtureLock()
            }
            val calls=AtomicInteger()
            val owner=fixtureOwner(channels={p,o,a->val raw=actual(p,o,a)
                object:Delegate(raw){
                    override fun read(dst:ByteBuffer):Int=if(mode=="read"){calls.incrementAndGet();0}else raw.read(dst)
                    override fun write(src:ByteBuffer):Int=if(mode=="write"){calls.incrementAndGet();0}else raw.write(src)
                }
            })
            assertTrue(owner.open(root) is HelperJournalOpenResult.Held)
            assertEquals(1,calls.get());assertTrue(owner.inspection().single().hasPrimaryFailure)
        }
    }
    @Test fun adversarialSizeCannotCauseUnboundedTraversalOrOwnedCopy(){
        val owner=fixtureOwner(channels=::actual)
        val j=(owner.open(root()) as HelperJournalOpenResult.Ready).journal
        val a=admission().copy(stage=HelperStartStage.START_MAY_HAVE_EFFECT,startMayHaveEffect=true,inputMayOccur=true)
        assertTrue(j.transact(0,a) is HelperPersistResult.Committed)
        val next=AtomicInteger();val sizes=AtomicInteger()
        val hostile=object:AbstractList<HelperInputMetadata>(){
            override val size:Int get(){sizes.incrementAndGet();return 1}
            override fun get(index:Int)=error("Use actual iterator")
            override fun iterator()=object:Iterator<HelperInputMetadata>{var id=0L
                override fun hasNext()=true
                override fun next():HelperInputMetadata{next.incrementAndGet();return HelperInputMetadata(++id,0,1,HelperInputState.MAY_SEND)}
            }
        }
        val before=native.size
        assertTrue(j.transact(1,HelperJournalRecord.InputWindow(a.identity,100,0,null,hostile)) is HelperPersistResult.RefusedNoWrite)
        assertEquals(64,next.get());assertEquals(0,sizes.get());assertEquals(before,native.size);assertEquals(1,j.snapshot().revision)
        j.closeFixtureLock()
    }
}
