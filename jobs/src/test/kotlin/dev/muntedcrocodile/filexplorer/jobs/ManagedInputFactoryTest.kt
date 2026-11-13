package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ManagedInputFactoryTest {
    @Test fun actualNativeJournalAndFinalWrapperChainAcceptedButForwardingInterfaceRefused() = runBlocking {
        val root = Files.createTempDirectory("managed-native-factory-")
        val gate = PrivateIoGate.open {}
        try {
            val member = gate.enrollRoot(root) {}; val context = gate.initializeEvidence {}
            val journal = OwnedFileJobJournal.open(member) {}
            journal.save(JournalCodec.encode(emptyList()))
            val factory = journal.managedInputs(context)
            factory.requireJournal(journal)
            val wrapper = OwnedJobJournal(OwnedJobJournal(journal))
            factory.requireJournal(wrapper)
            val fake = object : JobJournal by journal {}
            try { factory.requireJournal(fake); fail("An arbitrary forwarding interface is not canonical membership") } catch (_: IllegalArgumentException) { }
            val catalog = Any(); var retained: ManagedContentCatalogSession? = null
            val session = factory.open(catalog) { retained = it }
            assertSame(session, retained)
            // Actual ordering fixture: durably record the intent before native CREATE.
            val ref = ManagedInputRef("fixture-native-input")
            val producing = ManagedInputRecord(ref, "managed-file", 16, ManagedInputPhase.PRODUCING)
            journal.save(JournalCodec.encodeImage(JobJournalImage(emptyList(), listOf(producing))))
            val productionTicket = Any()
            val producer = session.beginProducing(catalog, productionTicket, producing.rawName, producing.maxBytes) {}
            producer.write("actual".toByteArray()); val seal = producer.seal()
            val sealed = producing.copy(phase = ManagedInputPhase.SEALED, source = seal.source, sha256 = seal.sha256, sizeBytes = seal.sizeBytes)
            journal.save(JournalCodec.encodeImage(JobJournalImage(emptyList(), listOf(sealed))))
            assertEquals(seal.source, JournalCodec.decodeImage(journal.load()!!).managedInputs.single().source)
            assertTrue(producer.freezeAndJoin() is Outcome.Success)
            wrapper.close()
            try { factory.requireJournal(wrapper); fail("Closed wrapper cannot mint a new store membership") } catch (_: IllegalArgumentException) { }
            assertTrue(gate.closeAndJoin() is Outcome.Success)
        } finally { gate.closeAndJoin(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
}
