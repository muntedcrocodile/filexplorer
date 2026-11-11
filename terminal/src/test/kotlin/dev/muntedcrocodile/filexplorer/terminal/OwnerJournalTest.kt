package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class OwnerJournalTest {
    private fun root() = Files.createTempDirectory("fx-owner-store-").resolve("terminal-owner").toFile()
    private fun refuses(action: () -> Unit) { try { action(); fail("unsafe state accepted") } catch (_: IOException) {} }
    @Test fun admissionFinalConsumeRetirementSurviveRealReopenWithPrivateModes() {
        val root = root(); val admitted = OwnerJournal.Record("session:1", "CD_REQUEST", "session", "/家🙂\npath", "ADMITTED")
        OwnerJournal(root).use { j ->
            j.put(admitted); refuses { j.retire(admitted.key, admitted.copy(key = "retired")) }
            j.put(admitted.copy(stage = "APPLIED", receipt = "actual-native-outcome"))
        }
        OwnerJournal(root).use { j ->
            assertEquals("APPLIED", j.snapshot().single().stage)
            j.put(j.snapshot().single().copy(consumed = true))
            j.retire(admitted.key, j.snapshot().single().copy(key = "retired:1", stage = "RETIRED_FINAL"))
        }
        OwnerJournal(root).use { j -> assertEquals("actual-native-outcome", j.snapshot().single().receipt); assertEquals("retired:1", j.snapshot().single().key) }
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(root.toPath())))
        for (name in listOf("owner.lock", "owner-v1.bin", "initialized-v1")) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(root, name).toPath())))
    }
    @Test fun corruptMissingAndInterruptedStateAreNeverReset() {
        val root = root(); OwnerJournal(root).close()
        val state = File(root, "owner-v1.bin"); val original = state.readBytes()
        state.writeBytes(original.copyOf().also { it[2] = (it[2].toInt() xor 1).toByte() }); val corrupt = state.readBytes()
        refuses { OwnerJournal(root).close() }; assertArrayEquals(corrupt, state.readBytes())
        state.writeBytes(original); state.delete(); refuses { OwnerJournal(root).close() }; assertFalse(state.exists())
        state.writeBytes(original); File(root, "owner-v1.next").writeText("unfinished")
        refuses { OwnerJournal(root).close() }; assertEquals("unfinished", File(root, "owner-v1.next").readText())
    }
    @Test fun capacityAndAmbiguousWritePoisonDoNotEvictKnowledge() {
        val root = root(); OwnerJournal(root).use { j ->
            repeat(128) { j.put(OwnerJournal.Record("s:$it", "CD_REQUEST", "s", "", "UNKNOWN")) }
            refuses { j.put(OwnerJournal.Record("overflow", "CD_REQUEST", "s", "", "ADMITTED")) }
            assertEquals(128, j.snapshot().size)
        }
        val other = root(); OwnerJournal(other).use { j ->
            File(other, "owner-v1.next").mkdir()
            refuses { j.put(OwnerJournal.Record("s:1", "CD_REQUEST", "s", "", "ADMITTED")) }
            File(other, "owner-v1.next").delete()
            refuses { j.put(OwnerJournal.Record("s:2", "CD_REQUEST", "s", "", "ADMITTED")) }
            assertTrue(j.snapshot().isEmpty())
        }
    }
    @Test fun duplicateOwnerLockAndSymlinkCannotAcquireAuthority() {
        val root = root(); OwnerJournal(root).use { refuses { OwnerJournal(root).close() } }
        val link = Files.createTempDirectory("fx-journal-link-").resolve("owner")
        Files.createSymbolicLink(link, root.toPath()); refuses { OwnerJournal(link.toFile()).close() }
    }
}
