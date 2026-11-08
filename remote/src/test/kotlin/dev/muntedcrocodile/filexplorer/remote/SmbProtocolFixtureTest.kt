package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Reconfigures ONLY the owned disposable container overlay, restoring it in finally.
 * No system SMB config, mount, fixture source or persistent image mutation. */
class SmbProtocolFixtureTest {
    private lateinit var state: File
    private lateinit var container: String
    @Before fun setup() {
        val path = System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Use SMB fixture harness", !path.isNullOrEmpty())
        state = File(path!!)
        val digest = MessageDigest.getInstance("SHA-256").digest(state.parentFile!!.canonicalPath.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(12)
        container = "fx-proto-$digest-smb-1"
    }
    private fun docker(vararg args: String) {
        val p = ProcessBuilder(listOf("docker") + args).redirectErrorStream(true).start()
        p.inputStream.readBytes() // Never expose server logs or NTLM messages.
        check(p.waitFor(15, TimeUnit.SECONDS) && p.exitValue() == 0) { "Owned SMB configuration control failed" }
    }
    private fun <T> variant(replacements: String, action: () -> T): T {
        docker("exec", container, "/bin/bash", "-c", "cp /opt/fixture/config/smb.conf /tmp/smb-baseline.conf; $replacements")
        try {
            docker("restart", "--timeout", "2", container)
            // Bounded readiness uses the container's actual SMB listener, no credentials.
            docker("exec", container, "/bin/bash", "-c", "for i in {1..50}; do if (echo >/dev/tcp/127.0.0.1/445) 2>/dev/null; then exit 0; fi; sleep 0.1; done; exit 1")
            return action()
        } finally {
            docker("exec", container, "/bin/bash", "-c", "cp /tmp/smb-baseline.conf /opt/fixture/config/smb.conf")
            docker("restart", "--timeout", "2", container)
            docker("exec", container, "/bin/bash", "-c", "for i in {1..50}; do if (echo >/dev/tcp/127.0.0.1/445) 2>/dev/null; then exit 0; fi; sleep 0.1; done; exit 1")
        }
    }
    private fun endpoint() = RemoteEndpoint(EndpointId("smb-protocol"), RemoteProtocol.SMB3, "127.0.0.1", 24445, "files")
    private fun backend(acquisitions: AtomicInteger = AtomicInteger()) = SmbStorageBackend(listOf(SmbProfile(endpoint(), SmbCredentials {
        acquisitions.incrementAndGet()
        SmbPassword("fixture", state.resolve("secrets/password").readText().trim().toCharArray(), "FIXTURE")
    })))
    private fun inspect(b: SmbStorageBackend) = runBlocking {
        BackendFileWorkspace(BackendRegistry(listOf(b))).inspect(Location.Remote(endpoint(), AbsolutePath("/hello.txt")))
    }
    @Test fun realSmb2OnlyServerCannotNegotiateOrAcquireCredentials() {
        variant("sed -i 's/server min protocol = SMB3_00/server min protocol = SMB2_10/; s/server max protocol = SMB3_11/server max protocol = SMB2_10/' /opt/fixture/config/smb.conf") {
            val acquired = AtomicInteger()
            backend(acquired).use { b -> assertTrue(inspect(b) is Outcome.Failed); assertEquals(0, b.activeConnectionCount) }
            assertEquals(0, acquired.get())
        }
    }
    @Test fun realSmb30ServerWithoutEncryptionFailsBeforeAccountAuthentication() {
        variant("sed -i 's/server max protocol = SMB3_11/server max protocol = SMB3_00/; s/smb encrypt = required/smb encrypt = off/' /opt/fixture/config/smb.conf") {
            val acquired = AtomicInteger()
            backend(acquired).use { b ->
                val result = inspect(b)
                assertTrue(result is Outcome.Failed)
                assertEquals(FailureCode.DENIED, (result as Outcome.Failed).failure.code)
            }
            assertEquals(0, acquired.get())
        }
    }
    @Test fun realEncryptedSmb30And302HaveNoSmb2Fallback() {
        for (dialect in listOf("SMB3_00", "SMB3_02")) variant("sed -i 's/server max protocol = SMB3_11/server max protocol = $dialect/' /opt/fixture/config/smb.conf") {
            backend().use { b ->
                assertTrue(inspect(b) is Outcome.Success)
                val result = runBlocking { b.protection(Location.Remote(endpoint(), AbsolutePath("/"))) }
                assertTrue(result is Outcome.Success)
                assertEquals(if (dialect == "SMB3_00") "SMB_3_0" else "SMB_3_0_2", (result as Outcome.Success).value.dialect)
            }
        }
    }
    @Test fun realDfsRootShareIsRefusedBeforeFileOperations() {
        variant("""sed -i '/\[global\]/a\    host msdfs = yes' /opt/fixture/config/smb.conf; sed -i '/\[files\]/a\    msdfs root = yes' /opt/fixture/config/smb.conf""") {
            backend().use { b ->
                val result = inspect(b)
                assertTrue(result is Outcome.Failed)
                assertEquals(FailureCode.DENIED, (result as Outcome.Failed).failure.code)
                assertEquals(0, b.activeConnectionCount)
            }
        }
    }
}
