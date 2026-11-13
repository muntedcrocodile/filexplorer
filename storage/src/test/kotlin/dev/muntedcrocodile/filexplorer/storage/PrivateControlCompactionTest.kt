package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Production JNI atomic replace+actual close, not synthetic count/empty-map proof. */
class PrivateControlCompactionTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    @Test fun moreThanProtectionCapacityHealthyJournalReplacesDoNotExhaust() = runBlocking {
        val root = Files.createTempDirectory("native-control-replace-"); var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) {}
            repeat(5000) { index ->
                val file = member.claimFile("pending", PrivateIoFilePurpose.TEMP_NEW) {}
                assertEquals(4, file.write(0, java.nio.ByteBuffer.allocate(4).putInt(index).array()))
                file.force(); member.replace(file, "snapshot") {}; file.close(); member.forceDirectory {}
            }
            val actual = member.claimFile("snapshot", PrivateIoFilePurpose.SNAPSHOT_READ) {}
            val bytes = ByteArray(4); assertEquals(4, actual.read(0, bytes)); assertEquals(4999, java.nio.ByteBuffer.wrap(bytes).int)
            actual.close(); owner.close(); gate.closeAndJoin().ok()
        } finally { opening?.closeAndJoin(); Files.deleteIfExists(root.resolve("pending")); Files.deleteIfExists(root.resolve("snapshot")); Files.deleteIfExists(root.resolve("owner.lock")); Files.delete(root) }
    }
    @Test fun aliasedReplacedInodesStayProtectedAndFullQuotaRefusesBeforeCreate() = runBlocking {
        val root = Files.createTempDirectory("native-control-alias-quota-"); var opening: PrivateIoGateOpening? = null
        try {
            val gate = PrivateIoGate.open { opening = it }; val member = gate.enrollRoot(root) {}
            var full = false; var failed: PrivateIoFileOpening? = null
            for (i in 0..4100) {
                val file = try { member.claimFile("pending", PrivateIoFilePurpose.TEMP_NEW) { failed = it } }
                    catch (_: StorageFailure) { full = true; failed!!.close().ok(); break }
                file.write(0, byteArrayOf(1)); member.replace(file, "snapshot") {}; file.close()
                Files.createLink(root.resolve("alias-$i"), root.resolve("snapshot"))
            }
            assertTrue(full); assertFalse("No O_EXCL effect at full quota", Files.exists(root.resolve("pending")))
            var refused: PrivateIoFileOpening? = null
            try { member.claimFile("must-not-create", PrivateIoFilePurpose.TEMP_NEW) { refused = it }; fail() }
            catch (_: StorageFailure) { refused!!.close().ok() }
            assertFalse(Files.exists(root.resolve("must-not-create")))
            gate.closeAndJoin().ok()
        } finally {
            opening?.closeAndJoin()
            Files.newDirectoryStream(root).use { it.forEach { entry -> Files.delete(entry) } }; Files.delete(root)
        }
    }
}
