// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.remote.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.After
import java.nio.channels.FileChannel
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/** Real private filesystem/lock/fsync/atomic rename. No network or helper execution. */
class HelperJournalTest {
    private val owners=mutableListOf<HelperJournalOpeningOwner>()
    private val actualChannels=mutableListOf<FileChannel>()
    private fun fixture(parent:Path,fault:(FileHelperJournal.CommitPoint)->Unit={}):FileHelperJournal {
        val owner=HelperJournalOpeningOwner.fixture(channels={p,options,attribute->
            (if(attribute==null)FileChannel.open(p,options) else FileChannel.open(p,options,attribute)).also{actualChannels.add(it)}
        },fault=fault)
        owners.add(owner) // retained BEFORE any filesystem acquisition
        return when(val result=owner.open(parent)){is HelperJournalOpenResult.Ready->result.journal;is HelperJournalOpenResult.Held->throw IOException("Owned fixture opening held");is HelperJournalOpenResult.RefusedNoAllocation->throw IOException("Owned fixture allocation refused")}
    }
    @After fun exactOwnedFixtureDescriptorCleanup(){actualChannels.forEach{it.close()}}
    private fun root()=Files.createTempDirectory("fx-helper-journal-家🙂-")
    private fun identity()=HelperIdentity(UUID.randomUUID().toString(),UUID.randomUUID().toString())
    private fun open(id:HelperIdentity=identity())=HelperJournalRecord.Open(id,"filexplorer-account-v1:fixture:1","01".repeat(16),1,HelperStartStage.ADMITTED)
    private fun put(j:FileHelperJournal,r:HelperJournalRecord){assertTrue(j.transact(j.snapshot().revision,r) is HelperPersistResult.Committed)}
    private fun refuses(action:()->Unit){try{action();fail("Expected refusal")}catch(_:Exception){}}
    @Test fun actualPrivateReopenRetainsAdmissionFinalConsumeAndMissingRootAnchor() {
        val root=root();val admission=open();val j=fixture(root)
        put(j,admission)
        val started=admission.copy(stage=HelperStartStage.START_MAY_HAVE_EFFECT,startMayHaveEffect=true,inputMayOccur=true)
        put(j,started)
        val cd=HelperJournalRecord.Directory(admission.identity,1,"navigation-1","CD_REQUEST|1|0000000000000001,1,1,1,1,2f,2f,2f61",0,HelperDirectoryStage.WAITING_INPUT)
        put(j,cd);put(j,cd.copy(stage=HelperDirectoryStage.FINAL,finalBody="APPLIED,exact-native-body"))
        assertEquals(HelperJournalCloseResult.Held,j.closeLocalLock())
        j.closeFixtureLock()
        val reopened=fixture(root)
        assertEquals(started,reopened.snapshot().records.filterIsInstance<HelperJournalRecord.Open>().single())
        val final=reopened.snapshot().records.filterIsInstance<HelperJournalRecord.Directory>().single()
        put(reopened,final.copy(consumed=true,retired=true));assertEquals(final.finalBody,reopened.snapshot().records.filterIsInstance<HelperJournalRecord.Directory>().single().finalBody)
        assertTrue(reopened.transact(reopened.snapshot().revision,cd.copy(stage=HelperDirectoryStage.UNKNOWN)) is HelperPersistResult.RefusedNoWrite)
        reopened.closeFixtureLock()
        assertEquals("rwx------",PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("terminal-ssh-owner"))))
        for(name in listOf("terminal-ssh-owner.lock","terminal-ssh-owner.anchor"))assertEquals("rw-------",PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve(name))))
        assertEquals("rw-------",PosixFilePermissions.toString(Files.getPosixFilePermissions(root.resolve("terminal-ssh-owner/state-v1.bin"))))
        Files.delete(root.resolve("terminal-ssh-owner/state-v1.bin"));Files.delete(root.resolve("terminal-ssh-owner"))
        refuses{fixture(root)};assertFalse(Files.exists(root.resolve("terminal-ssh-owner")))
    }
    @Test fun duplicateLockSymlinkInsecureRootCorruptMissingAndPartialNeverReset() {
        val root=root();val j=fixture(root);refuses{fixture(root)};j.closeFixtureLock()
        val state=root.resolve("terminal-ssh-owner/state-v1.bin");val original=Files.readAllBytes(state)
        val corrupt=original.copyOf().also{it[0]=(it[0].toInt() xor 1).toByte()};Files.write(state,corrupt)
        refuses{fixture(root)};assertArrayEquals(corrupt,Files.readAllBytes(state))
        Files.write(state,original);Files.createFile(root.resolve("terminal-ssh-owner/state-v1.next"))
        refuses{fixture(root)};Files.delete(root.resolve("terminal-ssh-owner/state-v1.next"))
        Files.delete(state);refuses{fixture(root)};assertFalse(Files.exists(state))
        Files.write(state,original);val link=root.resolveSibling(root.fileName.toString()+"-link");Files.createSymbolicLink(link,root)
        refuses{fixture(link)}
        Files.setPosixFilePermissions(root,PosixFilePermissions.fromString("rwxr-xr-x"));refuses{fixture(root)}
    }
    @Test fun faultAfterEachRealCommitBoundaryPoisonsWithoutRollbackOrRetry() {
        for(point in FileHelperJournal.CommitPoint.entries){
            val root=root();var armed=false
            val j=fixture(root){if(armed&&it==point)throw IOException("Owned test commit fault")}
            val a=open();put(j,a);val before=j.snapshot();armed=true
            val changed=a.copy(stage=HelperStartStage.START_MAY_HAVE_EFFECT,startMayHaveEffect=true,inputMayOccur=true)
            assertEquals(HelperPersistResult.Uncertain(before.revision),j.transact(before.revision,changed))
            assertTrue(j.snapshot().poisoned);assertEquals(before.records,j.snapshot().records)
            assertTrue(j.transact(before.revision,changed) is HelperPersistResult.Uncertain)
            assertEquals(HelperJournalCloseResult.Held,j.closeLocalLock());j.closeFixtureLock()
            if(point==FileHelperJournal.CommitPoint.TEMP_FORCED)refuses{fixture(root)}
            else {val recovered=fixture(root);assertTrue(recovered.snapshot().records.contains(changed));recovered.closeFixtureLock()}
        }
    }
    @Test fun compactMoreThan128InputCyclesWithoutEvictingUnknownOrClearingEpoch() {
        val j=fixture(root());val a=open().copy(stage=HelperStartStage.START_MAY_HAVE_EFFECT,startMayHaveEffect=true,inputMayOccur=true)
        put(j,a)
        repeat(300){at->val id=at+1L
            val window=HelperJournalRecord.InputWindow(a.identity,id,id-1,null,listOf(HelperInputMetadata(id,0,4,HelperInputState.MAY_SEND)))
            put(j,window);put(j,window.copy(pending=listOf(window.pending.single().copy(state=HelperInputState.FULL,ack=HelperInputAck.CONSUMED))))
            put(j,window.copy(retiredThrough=id,pending=emptyList()))
        }
        assertEquals(2,j.snapshot().records.size)
        val unknown=HelperJournalRecord.InputWindow(a.identity,301,300,301,listOf(HelperInputMetadata(301,0,4,HelperInputState.UNKNOWN)))
        put(j,unknown)
        assertTrue(j.transact(j.snapshot().revision,unknown.copy(retiredThrough=301,pending=emptyList())) is HelperPersistResult.RefusedNoWrite)
        assertTrue(j.transact(j.snapshot().revision,a.copy(inputMayOccur=false,startMayHaveEffect=false)) is HelperPersistResult.RefusedNoWrite)
        j.closeFixtureLock()
    }
    @Test fun namespaceUnknownRetainsReceivedConsumedKnowledgeAndForeignRevisionIsNoWrite() {
        val j=fixture(root());val a=open();put(j,a)
        val revision=j.snapshot().revision
        assertTrue(j.transact(revision-1,a) is HelperPersistResult.RefusedNoWrite);assertEquals(revision,j.snapshot().revision)
        val witness=NamespaceJournalRecord("actual-use","account",NamespaceJournalPhase.WITNESS_FINAL,"01".repeat(96),"02".repeat(208))
        assertTrue(j.persist(witness) is dev.muntedcrocodile.filexplorer.core.Outcome.Success)
        j.persist(witness.copy(phase=NamespaceJournalPhase.CONSUMED))
        j.persist(witness.copy(phase=NamespaceJournalPhase.UNKNOWN,receiptHex=""))
        val current=j.snapshot().records.filterIsInstance<HelperJournalRecord.Namespace>().single()
        assertTrue(current.consumed);assertEquals(witness.receiptHex,current.knownReceipt)
        assertTrue(j.persist(witness.copy(receiptHex="03".repeat(208))) is dev.muntedcrocodile.filexplorer.core.Outcome.Failed)
        j.closeFixtureLock()
    }
    @Test fun localTransportRetirementCannotReleaseUnknownRemoteWorkOrInputEpoch() {
        val root=root();val j=fixture(root)
        val started=open().copy(stage=HelperStartStage.START_MAY_HAVE_EFFECT,startMayHaveEffect=true,inputMayOccur=true)
        put(j,started);put(j,started.copy(stage=HelperStartStage.LOCAL_RETIRED))
        assertEquals(HelperJournalCloseResult.Held,j.closeLocalLock())
        refuses{fixture(root)};j.closeFixtureLock()
    }
    @Test fun inputCannotPrecedeDurableStartEpochAndBoundsRefuseBeforeWrite() {
        val j=fixture(root());val a=open();put(j,a);val revision=j.snapshot().revision
        val input=HelperJournalRecord.InputWindow(a.identity,1,0,null,listOf(HelperInputMetadata(1,0,4,HelperInputState.MAY_SEND)))
        assertTrue(j.transact(revision,input) is HelperPersistResult.RefusedNoWrite)
        assertTrue(j.transact(revision,a.copy(endpointId="x".repeat(257))) is HelperPersistResult.RefusedNoWrite)
        assertEquals(revision,j.snapshot().revision);assertFalse(j.snapshot().poisoned)
        j.closeFixtureLock()
    }
}
