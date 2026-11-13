package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class OwnedFileJobJournalTest {
    @Test fun actualNativeJournalBytesBindingAndReopenWithoutPlainDescriptorFactory() = runBlocking {
        val root = Files.createTempDirectory("owned-job-journal-")
        val gate = PrivateIoGate.open {}
        try {
            val member = gate.enrollRoot(root) {}
            var opening: OwnedFileJobJournalOpening? = null
            val journal = OwnedFileJobJournal.open(member) { opening = it; assertEquals(OwnedFileJournalPhase.OPENING, it.snapshot().phase) }
            gate.validateStoreBinding(journal.binding, journal)
            assertNull(journal.load())
            val bytes = JournalCodec.encode(emptyList())
            journal.save(bytes); assertArrayEquals(bytes, journal.load())
            journal.save(bytes); assertArrayEquals(bytes, journal.load())
            assertTrue(opening!!.closeAndJoin() is Outcome.Success)
            assertEquals(OwnedFileJournalPhase.CLOSED, opening!!.snapshot().phase)
            val reopened = OwnedFileJobJournal.open(member) {}
            assertArrayEquals(bytes, reopened.load()); reopened.close()
            assertTrue(gate.closeAndJoin() is Outcome.Success)
        } finally { gate.closeAndJoin(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) } }
    }
    @Test fun originalOwnerWithoutRecordRefusesEmptyResetAndOpeningIsDiscoverable() = runBlocking {
        val root = Files.createTempDirectory("owned-job-missing-")
        val gate = PrivateIoGate.open {}
        try {
            val member = gate.enrollRoot(root) {}
            OwnedFileJobJournal.open(member) {}.close()
            var opening: OwnedFileJobJournalOpening? = null
            try { OwnedFileJobJournal.open(member) { opening = it }; fail("Missing committed journal must not reset") }
            catch (_: java.io.IOException) { }
            assertNotNull(opening)
            assertEquals(OwnedFileJournalPhase.CLOSED, opening!!.snapshot().phase)
        } finally { gate.closeAndJoin(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) } }
    }
}
