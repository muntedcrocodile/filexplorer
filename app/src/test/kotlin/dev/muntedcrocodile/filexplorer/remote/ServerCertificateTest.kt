// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.archive.FakeProviderFileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.ops.ChecksumJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** What a WebDAV server's certificate can have wrong, over real TLS, and with the exceptions of Android's own check. */
class ServerCertificateTest {
    companion object {
        @ClassRule @JvmField val folder = TemporaryFolder()
        private val password = "changeit"
        private fun file(name: String) = File(folder.root, name)

        private fun keytool(vararg args: String) {
            val process = ProcessBuilder(listOf(File(System.getProperty("java.home"), "bin/keytool").path) + args +
                listOf("-storepass", password, "-keystore", file("keys.p12").path)).redirectErrorStream(true).start()
            val output = process.inputStream.readBytes().decodeToString()
            assertEquals(output, 0, process.waitFor())
        }

        private fun authority(name: String, vararg more: String) {
            keytool("-genkeypair", "-alias", name, "-keyalg", "EC", "-dname", "CN=$name hostname", "-validity", "3000", *more)
            keytool("-exportcert", "-rfc", "-alias", name, "-file", file("$name.crt").path)
        }

        private fun server(name: String, start: String, days: String, san: String = "san=ip:127.0.0.1") {
            keytool("-genkeypair", "-alias", name, "-keyalg", "EC", "-dname", "CN=$name", "-validity", "3000")
            keytool("-certreq", "-alias", name, "-file", file("$name.csr").path)
            keytool("-gencert", "-rfc", "-alias", "ca", "-infile", file("$name.csr").path, "-outfile", file("$name.crt").path,
                "-startdate", start, "-validity", days, "-ext", san)
            keytool("-importcert", "-noprompt", "-alias", name, "-file", file("$name.crt").path)
        }

        @BeforeClass @JvmStatic fun certificates() {
            authority("ca", "-ext", "bc:c")
            authority("other", "-ext", "bc:c")
            authority("own", "-ext", "san=ip:127.0.0.1")
            server("good", "-1d", "100")
            server("old", "-20d", "10")
            server("future", "+20d", "10")
            server("name", "-1d", "100", "san=dns:nas.example")
        }

        @AfterClass @JvmStatic fun restore() = FileSystems.register(FakeProviderFileSystem)

        private fun pem(name: String) = file("$name.crt").readText()
        private fun certificate(name: String) =
            file("$name.crt").inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
    }

    /** A WebDAV server with one empty folder. */
    private class TlsServer(name: String) : Closeable {
        private val listener: SSLServerSocket
        init {
            val all = KeyStore.getInstance("PKCS12").apply { file("keys.p12").inputStream().use { load(it, password.toCharArray()) } }
            val one = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("one", all.getKey(name, password.toCharArray()), password.toCharArray(), all.getCertificateChain(name))
            }
            val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(one, password.toCharArray()) }
            val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
            listener = tls.serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            thread(isDaemon = true) { runCatching { while (true) { val s = listener.accept() as SSLSocket; thread(isDaemon = true) { runCatching { s.use(::serve) } } } } }
        }
        val port get() = listener.localPort

        private fun serve(socket: SSLSocket) {
            val input = socket.inputStream.bufferedReader()
            while (true) {
                val path = (input.readLine() ?: return).split(' ')[1]
                val headers = generateSequence { input.readLine()?.ifEmpty { null } }.toList()
                repeat(headers.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0) { input.read() }
                val body = """<multistatus xmlns="DAV:"><response><href>$path</href><propstat><prop><resourcetype><collection/></resourcetype></prop>
                    <status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"""
                socket.outputStream.write("HTTP/1.1 207 Multi-Status\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
            }
        }

        override fun close() = listener.close()
    }

    private object Login : RemoteCredentials {
        override fun password(c: Connection, retry: Boolean) = "pw"
        override fun privateKey(c: Connection, retry: Boolean): String = error("Not used")
        override fun passphrase(c: Connection, retry: Boolean): String = error("Not used")
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) = Unit
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean = error("Not used")
    }

    private fun connection(port: Int, ca: String) = Connection("dav", Protocol.WEBDAV, "NAS", "127.0.0.1", port, username = "me", caCertificatePem = ca)

    /** The message for a server with the certificate [name], or null if it is accepted. */
    private fun problem(name: String, ca: String = ""): String? = TlsServer(name).use { server ->
        val conn = connection(server.port, ca)
        val pool = SessionPool({ conn }, Login, scheduleReaper = false)
        try {
            pool.openSession(conn).close()
            null
        } catch (e: FsException) {
            assertEquals(e.userMessage, FsError.AUTH, e.error)
            e.userMessage
        } finally { pool.shutdown() }
    }

    private val field = "under \"Private certificate authority\" in the connection's settings"
    private val expired = "The server's certificate has expired. Renew it on the server. If it is still valid, check the date of this phone."
    private val early = "The server's certificate is not valid yet. Check the date of this phone and of the server."
    private val otherName = "The server's certificate does not match the address 127.0.0.1. Use an address that the certificate was made for, " +
        "or give the server a certificate for this address."
    private val unknown = "The server's certificate comes from an authority that this phone does not know. If it is your own authority, " +
        "add its certificate $field. If it is a public one, the server may not send its full certificate chain."
    private val notTheOne = "The server's certificate comes from an authority that this phone does not know, and not from the one $field. " +
        "Check that you added the right certificate there."
    private val selfSigned = "The server uses a certificate that it signed itself, so nobody else confirms who it is. " +
        "If it is your server, take the certificate from the server itself, otherwise from whoever runs it. " +
        "Compare its fingerprint there before you add it $field."
    private val notLogged = "The server's certificate is not in the public logs that Android requires, so Android refuses it. " +
        "Whoever runs the server must get a new certificate from a public authority."

    @Test fun eachProblemOfARealServerHasItsOwnMessage() {
        assertNull(problem("good", pem("ca")))
        assertNull(problem("own", pem("own")))
        val found = listOf("old" to "ca", "future" to "ca", "name" to "ca", "good" to "other", "own" to "other", "good" to null)
            .associateWith { (name, ca) -> problem(name, ca?.let(::pem).orEmpty()) }
        assertEquals(listOf(expired, early, otherName, notTheOne, selfSigned, unknown).joinToString("\n"), found.values.joinToString("\n"))
    }

    /**
     * The exceptions of Conscrypt, the TLS library of Android 17: `TrustManagerImpl` and
     * `ct/CertificateTransparency` in platform/external/conscrypt, branch android17-release.
     */
    @Test fun androidsOwnExceptionsAreUnderstood() {
        fun text(e: CertificateException, own: Boolean = false) =
            CertificateProblem.of(generateSequence<Throwable>(SSLHandshakeException("x").apply { initCause(e) }) { it.cause }.toList())?.text("127.0.0.1", own)
        fun path(vararg names: String) = CertificateFactory.getInstance("X.509").generateCertPath(names.map(::certificate))
        fun noAnchor(vararg names: String) = CertificateException(CertPathValidatorException("Trust anchor for certification path not found.", null, path(*names), -1))
        fun invalid(cause: Exception) = CertificateException("Chain validation failed", CertPathValidatorException("validity check failed", cause))

        assertEquals(expired, text(invalid(CertificateExpiredException("NotAfter"))))
        assertEquals(early, text(invalid(CertificateNotYetValidException("NotBefore"))))
        assertEquals(unknown, text(noAnchor("good")))
        assertEquals(notTheOne, text(noAnchor("good"), own = true))
        assertEquals(selfSigned, text(noAnchor("own")))
        for (why in listOf("NOT_ENOUGH_SCTS", "NOT_ENOUGH_DIVERSE_SCTS"))
            assertEquals(notLogged, text(CertificateException("Certificate chain does not conform to required transparency policy: $why")))
        // Conscrypt quotes the whole certificate here. What the server wrote into it neither shows nor changes the reason.
        assertEquals("Android does not accept the server's certificate. Whoever runs the server must check it.",
            text(CertificateException("Certificate blocklisted by public key: CN=hostname Trust anchor transparency policy")))
        assertNull(CertificateProblem.of(listOf(SSLHandshakeException("Connection closed"))))
    }

    @Test fun theConnectionTestATabAndAJobSayTheSame() = runBlocking {
        TlsServer("old").use { server ->
            val store = ConnectionStore(folder.newFolder(), folder.newFolder(), null)
            Remote.init(store)
            store.save(connection(server.port, pem("ca")))
            val conn = store.get("dav")!!
            val report = Remote.test(conn, Secrets("pw"))
            assertFalse(report.ok)
            assertTrue(report.lines.toString(), report.lines.any { expired in it })

            val pool = SessionPool(store::get, Login, scheduleReaper = false)
            val files = RemoteFileSystem(pool)
            val at = Location.Remote(conn.id, "/", conn.address, conn.fingerprint)
            assertEquals(expired, runCatching { files.list(at) }.exceptionOrNull()?.message)

            FileSystems.register(files)
            val owner = Executors.newSingleThreadExecutor()
            try {
                val foreground = object : JobForeground {
                    override fun start(session: ForegroundSession) = session.promoted()
                    override fun stop(session: ForegroundSession) = Unit
                }
                val queue = JobQueue({ JobJournal(folder.newFolder()) }, mapOf(ChecksumJob.kind to ChecksumJob), foreground,
                    { error("No Android context") }, owner) { true }
                queue.start()
                val job = withTimeout(20_000) {
                    val id = queue.submit(ChecksumJob.kind, "Job", JSONObject().put("algorithm", "SHA-256")
                        .put("targets", JSONArray(listOf(at.copy(path = "/file").toJson()))))
                    queue.jobs.first { all -> all.any { it.id == id && it.status.finished } }.single()
                }
                assertEquals(expired, job.results.single().message)
            } finally {
                pool.shutdown()
                owner.shutdown()
            }
        }
    }
}
