// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real private FS/lock/force/replace. No source/client/PTY/network is started.
 * Conservative committed epochs intentionally remain held. Strong references and
 * files are preserved; test JVM exit is not journal/source retirement evidence. */
class CustodianJournalEpochTest {
    companion object {private val retained=mutableListOf<Any>()}
    private class Fixture(val parent:Path,val opening:HelperJournalOpeningOwner,val journal:FileHelperJournal)
    private fun fixture(fault:(FileHelperJournal.CommitPoint)->Unit={}):Fixture {
        val root=Files.createTempDirectory("fx-custodian-epoch-家-")
        Files.setPosixFilePermissions(root,PosixFilePermissions.fromString("rwx------"))
        val owner=HelperJournalOpeningOwner.fixture(fault=fault)
        retained.add(owner) // actual opening retained BEFORE filesystem acquisition
        val actual=owner.open(root) as HelperJournalOpenResult.Ready
        return Fixture(root,owner,actual.journal).also{retained.add(it)}
    }
    @Test fun actualSingleCommitContainsBothConservativeFlagsBeforeAnyFutureSourceStart()=runBlocking {
        val f=fixture();val policy=ByteArray(16){1}
        val original=CustodianJournalEpoch.capture(f.journal,"actual-endpoint",policy){owner->
            retained.add(owner)
            assertFalse(owner.inspect().attempted);assertFalse(owner.inspect().taskCaptured)
            assertEquals(0L,f.journal.snapshot().revision)
            assertTrue(hasCustodianJournalEpochRetirementDependencyOnCurrentThread())
            assertFalse(runBlocking(NonCancellable){owner.joinProducer()})
            try{runBlocking(NonCancellable){owner.persistBeforeStart{}};fail("Receiver reentered producer")}
            catch(_:IOException){}
        }
        policy.fill(9)
        var captured:CustodianDurableInputEpoch?=null
        val actual=original.persistBeforeStart{epoch->
            captured=epoch;original.verifyCommittedEpoch(epoch)
            assertSame(epoch,original.retainedEpoch())
            val image=f.journal.snapshot()
            assertEquals(1L,image.revision)
            val record=image.records.single() as HelperJournalRecord.Open
            assertEquals(HelperStartStage.START_MAY_HAVE_EFFECT,record.stage)
            assertTrue(record.startMayHaveEffect);assertTrue(record.inputMayOccur)
            assertEquals("01".repeat(16),record.policyHex)
            assertEquals("actual-endpoint",record.endpointId)
            assertEquals("",record.nativeId);assertEquals("",record.outerIncarnation)
            assertFalse(runBlocking(NonCancellable){original.joinProducer()})
        }
        assertSame(captured,actual)
        try{original.requireBeforeNewSource(actual);fail("Unjoined producer granted startup") }catch(_:IOException){}
        assertTrue(original.joinProducer())
        original.requireBeforeNewSource(actual)
        assertEquals(1L,f.journal.snapshot().revision)
        assertEquals(HelperJournalCloseResult.Held,f.journal.closeLocalLock())
        val foreign=CustodianDurableInputEpoch.committed()
        try{original.verifyCommittedEpoch(foreign);fail("New/copy token adopted") }catch(_:IOException){}
        try{original.persistBeforeStart{};fail("Epoch replayed") }catch(_:IOException){}
        assertEquals(1L,f.journal.snapshot().revision)
    }
    @Test fun actualCommittedKnowledgeSurvivesReceiverCancellationButCannotStartThroughPublicationUnknown()=runBlocking {
        val f=fixture();val primary=CancellationException("original-epoch-retainer")
        val original=CustodianJournalEpoch.capture(f.journal,"actual-endpoint",ByteArray(16){2}){retained.add(it)}
        var received:CustodianDurableInputEpoch?=null
        try{original.persistBeforeStart{received=it;throw primary};fail("Expected original receiver cancellation")}
        catch(problem:CancellationException){assertTrue(generateSequence<Throwable>(problem){it.cause}.take(8).any{it===primary})}
        assertSame(primary,original.originalFailure())
        assertTrue(original.joinProducer())
        val actual=checkNotNull(received)
        assertSame(actual,original.retainedEpoch());original.verifyCommittedEpoch(actual)
        assertTrue(original.inspect().receiverUnknown);assertTrue(original.inspect().durableEpochKnown)
        try{original.requireBeforeNewSource(actual);fail("Publication unknown granted startup") }catch(_:IOException){}
        try{original.persistBeforeStart{};fail("Cancelled delivery replayed journal") }catch(_:IOException){}
        assertEquals(1L,f.journal.snapshot().revision)
        assertEquals(HelperJournalCloseResult.Held,f.journal.closeLocalLock())
    }
    @Test fun actualPostRenameFaultKeepsUnknownWithoutTokenOrNoOpUpgradeAndNeverRetries()=runBlocking {
        var armed=false;var mutations=0
        val f=fixture{if(armed&&it==FileHelperJournal.CommitPoint.RENAMED){mutations++;throw IOException("actual after-rename fixture fault")}}
        val before=Files.readAllBytes(f.parent.resolve("terminal-ssh-owner/state-v1.bin"))
        val original=CustodianJournalEpoch.capture(f.journal,"actual-endpoint",ByteArray(16){3}){retained.add(it)}
        armed=true
        try{original.persistBeforeStart{fail("Unacknowledged mutation issued epoch")};fail("Expected unknown commit") }catch(_:IOException){}
        assertTrue(original.joinProducer());assertEquals(1,mutations)
        assertFalse(before.contentEquals(Files.readAllBytes(f.parent.resolve("terminal-ssh-owner/state-v1.bin"))))
        assertTrue(f.journal.snapshot().poisoned)
        assertFalse(original.inspect().durableEpochKnown)
        repeat(2){
            try{original.retainedEpoch();fail("Absent token became committed") }catch(_:IOException){}
            try{original.persistBeforeStart{};fail("Unknown actual commit retried") }catch(_:IOException){}
            assertEquals(HelperJournalCloseResult.Held,f.journal.closeLocalLock())
        }
        assertEquals(1,mutations)
    }
    @Test fun sameJournalPoisonAfterKnownEpochBlocksNewSourceWithoutDowngradingActualCommit()=runBlocking {
        var armed=false
        val f=fixture{if(armed&&it==FileHelperJournal.CommitPoint.TEMP_FORCED)throw IOException("actual later shared-store poison")}
        val original=CustodianJournalEpoch.capture(f.journal,"actual-endpoint",ByteArray(16){4}){retained.add(it)}
        val actual=original.persistBeforeStart{}
        assertTrue(original.joinProducer());original.requireBeforeNewSource(actual)
        armed=true
        val known=f.journal.snapshot().records.single() as HelperJournalRecord.Open
        assertTrue(f.journal.transact(f.journal.snapshot().revision,known.copy(stage=HelperStartStage.UNKNOWN)) is HelperPersistResult.Uncertain)
        assertSame(actual,original.retainedEpoch());original.verifyCommittedEpoch(actual)
        try{original.requireBeforeNewSource(actual);fail("Poisoned actual shared store allowed new source") }catch(_:IOException){}
        assertEquals(HelperJournalCloseResult.Held,f.journal.closeLocalLock())
    }
    @Test fun cancelledAwaiterKeepsOriginalCommittedTokenAndWaitsRealBlockedPublicationProducer()=runBlocking {
        val f=fixture();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val original=CustodianJournalEpoch.capture(f.journal,"actual-endpoint",ByteArray(16){5}){retained.add(it)}
        var actual:CustodianDurableInputEpoch?=null
        val awaiting=async {
            original.persistBeforeStart{actual=it;entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
        }
        var joining:Deferred<Boolean>?=null
        try{
            withContext(Dispatchers.IO){assertTrue(entered.await(2,TimeUnit.SECONDS))}
            val primary=CancellationException("original-epoch-waiter")
            awaiting.cancel(primary);awaiting.join()
            try{awaiting.await();fail("Expected original cancellation")}
            catch(problem:CancellationException){assertTrue(generateSequence<Throwable>(problem){it.cause}.take(8).any{it===primary})}
            // Coroutine stack recovery may copy the delivered CE; require the
            // original exact cause, never message/class/equal-value matching.
            assertTrue(generateSequence(checkNotNull(original.originalFailure())){it.cause}.take(8).any{it===primary})
            assertSame(actual,original.retainedEpoch())
            assertFalse(original.inspect().producerJoined)
            joining=async{original.joinProducer()}
            yield();assertFalse(checkNotNull(joining).isCompleted)
            release.countDown();assertTrue(checkNotNull(joining).await())
            original.verifyCommittedEpoch(checkNotNull(actual))
            try{original.requireBeforeNewSource(checkNotNull(actual));fail("Cancelled original invocation silently allowed source startup") }catch(_:IOException){}
            assertEquals(1L,f.journal.snapshot().revision)
            assertEquals(HelperJournalCloseResult.Held,f.journal.closeLocalLock())
        }finally{release.countDown();awaiting.cancelAndJoin();joining?.await()}
    }

}
