// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import android.content.Context
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.ConnectionException
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Remote storage feature entry point. */
object Remote {
    lateinit var store: ConnectionStore
        private set
    lateinit var credentials: RemoteCredentials
        private set
    lateinit var pool: SessionPool
        private set
    lateinit var fileSystem: RemoteFileSystem
        private set

    private val shell = ConcurrentHashMap<String, Boolean>()

    /** Registers the remote backend. Called once from [dev.muntedcrocodile.filexplorer.Features]. */
    @Synchronized
    fun register(context: Context) {
        if (::store.isInitialized) return
        init(ConnectionStore(File(context.filesDir, "remote"), context.noBackupFilesDir, KeystoreCipher()))
        FileSystems.register(fileSystem)
        LocalNetwork.start(context)
    }

    /** Wires the feature with an explicit store/credentials (host tests). Does not register with [FileSystems]. */
    fun init(
        store: ConnectionStore, credentials: RemoteCredentials = InteractiveCredentials(store),
        pool: SessionPool = SessionPool(store::get, credentials),
    ) {
        this.store = store
        this.credentials = credentials
        this.pool = pool
        fileSystem = RemoteFileSystem(pool)
        store.onChanged = { old, new ->
            val id = (old ?: new)?.id
            if (id != null && (new == null || old == null || old.sessionGeneration !== new.sessionGeneration)) {
                if (old != null) pool.invalidate(old)
                shell.remove(id)
            }
        }
    }

    /** True when a change to [old] means existing sessions no longer match the settings. */
    internal fun needsReconnect(old: Connection, new: Connection): Boolean {
        val keyRemovedOrReplaced = old.hostKey != null && old.hostKey != new.hostKey
        val strip = { c: Connection -> c.copy(label = "", saveSecrets = false, tmuxSession = "", startPath = "", hostKey = null) }
        return keyRemovedOrReplaced || strip(old) != strip(new)
    }

    /** Whether a real terminal can be opened: false for SMB/WebDAV or after a refusal, null = not tried yet. */
    fun shellAvailability(connectionId: String): Boolean? {
        val conn = store.get(connectionId) ?: return false
        if (!conn.terminalCapable) return false
        return shell[connectionId]
    }

    /** Human-readable reason when [shellAvailability] is false. */
    fun shellUnavailableReason(connectionId: String): String? {
        val conn = store.get(connectionId) ?: return "This saved connection no longer exists"
        return when {
            !conn.terminalCapable -> "${conn.protocol.title} connections have no terminal"
            shell[connectionId] == false -> "The server refused an interactive terminal for this account"
            else -> null
        }
    }

    internal fun recordShell(connectionId: String, available: Boolean) { shell[connectionId] = available }

    fun rootOf(connectionId: String): Location.Remote {
        val conn = store.get(connectionId) ?: throw FsException(FsError.NOT_FOUND, "This saved connection no longer exists")
        return Location.Remote(conn.id, "/", conn.address, conn.fingerprint)
    }

    /**
     * Where to open a connection: its configured start folder, else the SFTP home folder, else the
     * root. Blocks (it may connect and ask for a password); call off the main thread.
     */
    fun startLocation(connectionId: String): Location.Remote {
        val conn = pool.connection(connectionId)
        val root = Location.Remote(conn.id, "/", conn.address, conn.fingerprint)
        if (conn.protocol == Protocol.SMB) SmbSession.smbPath(conn.startPath)
        // The user is waiting here, so connect now if Android has to ask first. The listing never asks.
        if (LocalNetwork.missing()) LocalNetwork.asking { pool.use(root) {} }
        val path = when {
            conn.startPath.isNotBlank() -> RemotePaths.normalize(conn.startPath)
            conn.protocol == Protocol.SFTP -> pool.use(root) { (it as SftpSession).home() }
            else -> "/"
        }
        return root.copy(path = path)
    }

    data class TestReport(
        val ok: Boolean,
        val lines: List<String>,
        /** A server key the user accepted during the test; store it with the connection. */
        val acceptedHostKey: TrustedHostKey?,
        val shellAvailable: Boolean?,
    )

    /** Credentials typed into the editor (not yet saved); asks for anything missing. */
    private class FormCredentials(private val secrets: Secrets) : RemoteCredentials {
        var accepted: TrustedHostKey? = null
        private var password = secrets.password
        private var key = secrets.privateKey
        private var passphrase = secrets.passphrase

        private fun ask(make: (Long) -> RemotePrompt): String =
            RemotePrompts.ask(make(RemotePrompts.nextId())).typed().value

        override fun password(c: Connection, retry: Boolean): String {
            if (!retry) password?.let { return it }
            return ask { RemotePrompt.Password(it, c.label, c.address, c.username, retry, canSave = false) }.also { password = it }
        }
        override fun privateKey(c: Connection, retry: Boolean): String {
            if (!retry) key?.let { return it }
            return ask { RemotePrompt.PrivateKey(it, c.label, c.address, retry, canSave = false) }.also { key = it }
        }
        override fun passphrase(c: Connection, retry: Boolean): String {
            if (!retry) passphrase?.let { return it }
            return ask { RemotePrompt.KeyPassphrase(it, c.label, c.address, retry, canSave = false) }.also { passphrase = it }
        }
        override fun rejected(c: Connection, password: Boolean, privateKey: Boolean, passphrase: Boolean) {
            if (password) this.password = null
            if (privateKey) this.key = null
            if (passphrase) this.passphrase = null
        }
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey): Boolean =
            RemotePrompts.withTrustLock(c) {
                val a = RemotePrompts.ask(RemotePrompt.TrustHostKey(RemotePrompts.nextId(),
                    c.label, c.address, key.algorithm, key.fingerprint))
                if (a != PromptAnswer.Accept) return@withTrustLock false
                accepted = key
                true
            }
    }

    /**
     * Signs in with the editor's current settings, lists the start folder and, for SSH, checks
     * whether a real terminal is allowed. Blocks; call off the main thread.
     */
    fun test(conn: Connection, secrets: Secrets): TestReport {
        val creds = FormCredentials(secrets)
        val lines = ArrayList<String>()
        var shellOk: Boolean? = null
        return try {
            LocalNetwork.asking { pool.openSession(conn, creds) }.use { s ->
                RemoteCancellation.current?.onCancel(s::abort).use {
                    lines += "Signed in to ${conn.address}"
                    val start = when {
                        conn.startPath.isNotBlank() -> RemotePaths.normalize(conn.startPath)
                        s is SftpSession -> s.home()
                        else -> "/"
                    }
                    val st = s.stat(start)
                    if (st.type != EntryType.DIRECTORY && st.targetType != EntryType.DIRECTORY) throw FsException(FsError.NOT_DIRECTORY, "The start folder $start is not a folder")
                    lines += openStart(s, start)
                    if (s is SftpSession) {
                        val (ok, why) = probeShell(s.client)
                        shellOk = ok
                        lines += if (ok) "Terminal: available" else "Terminal: not available ($why)"
                        if (conn.tmuxSession.isNotBlank() && ok) lines += "tmux is not checked; if it is missing, the terminal will say so"
                    } else {
                        lines += "Terminal: not available for this kind of connection"
                    }
                }
            }
            if (shellOk != null && store.get(conn.id) == conn) recordShell(conn.id, shellOk)
            TestReport(true, lines, creds.accepted, shellOk)
        } catch (e: FsException) {
            lines += e.userMessage
            TestReport(false, lines, creds.accepted, shellOk)
        } catch (e: Exception) {
            lines += Ssh.failureText(e, conn.host, conn.host)
            TestReport(false, lines, creds.accepted, shellOk)
        }
    }

    /** Lists the start folder and says how that went. One over the listing limit is no fault of the connection. */
    internal fun openStart(s: ProtocolSession, start: String): String = try {
        val n = s.list(start).size
        "Opened $start ($n item${if (n == 1) "" else "s"})"
    } catch (e: FsException) {
        if (e.cause !is ListingCollector.LimitReached) throw e
        "The start folder cannot be shown. ${e.userMessage}"
    }

    /** Asks the server for a PTY and an interactive shell, then closes them again. */
    internal fun probeShell(client: SSHClient): Pair<Boolean, String> {
        val s = client.startSession()
        try {
            try {
                s.allocatePTY(SshShellTransport.TERM, 80, 24, 0, 0, emptyMap())
            } catch (e: ConnectionException) {
                Ssh.checkShellRefusal(e, client.isConnected && client.transport.isRunning)
                return false to "the server refused the terminal request"
            }
            try {
                s.startShell()
            } catch (e: ConnectionException) {
                Ssh.checkShellRefusal(e, client.isConnected && client.transport.isRunning)
                return false to "the server refused to start a shell"
            }
            return true to ""
        } finally {
            runCatching { s.close() }
        }
    }
}

/** Root location of a saved connection. */
fun remoteRootOf(connectionId: String): Location.Remote = Remote.rootOf(connectionId)
