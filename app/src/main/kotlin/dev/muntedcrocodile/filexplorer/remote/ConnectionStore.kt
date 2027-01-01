// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID

interface SecretCipher {
    fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray
    /** Null AAD only for a v1 record being migrated. */
    fun decrypt(blob: ByteArray, aad: ByteArray?): ByteArray
}

/**
 * A single atomically replaced snapshot in noBackupFilesDir commits profiles and
 * encrypted records together. Only publish memory changes after the rename.
 */
class ConnectionStore(dir: File, secretDir: File, private val cipher: SecretCipher?) {
    private val file = File(secretDir, "remote-connections-v2.json")
    private val legacyProfiles = File(dir, "connections.json")
    private val legacySecrets = File(secretDir, "remote-secrets.json")
    /** [edit] is the revision of the last change that was not a sign-in, such as an edit. */
    internal data class CredentialSnapshot(val secrets: Secrets, val revision: Long, val memoryOnly: Secrets, val edit: Long = revision)
    /** Equal only to itself. A flow keeps its old value if the new one is equal, but each edit must put its own profile in place. */
    private class Saved(list: List<Connection>) : List<Connection> by list
    internal val signIns = SignIns()
    private val memory = mutableMapOf<String, CredentialSnapshot>()
    private var nextRevision = 0L
    private var blobs = emptyMap<String, String>()
    private val _connections = MutableStateFlow<List<Connection>>(Saved(emptyList()))
    val connections: StateFlow<List<Connection>> = _connections
    private val _problem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = _problem
    private var writable = false

    init {
        try {
            load()
            writable = true
        } catch (_: Exception) {
            _problem.value = "Could not read saved connections. Storage is unchanged. Check device storage and restart."
        }
    }

    /**
     * Called after a change is published, without the store lock: disposing of old sessions can wait
     * on a server. Calls for different changes can overlap, so act only on the old profile's sessions.
     */
    @Volatile var onChanged: (Connection?, Connection?) -> Unit = { _, _ -> }
    fun get(id: String): Connection? = connections.value.firstOrNull { it.id == id }
    fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(16)
    fun fingerprint(id: String): String? = get(id)?.fingerprint
    fun matches(location: Location.Remote): Boolean =
        location.fingerprint != null && fingerprint(location.connectionId) == location.fingerprint

    private fun current(c: Connection): Connection = get(c.id)?.takeIf { it.sharesCredentialsWith(c) }
        ?: throw FsException(FsError.AUTH, "The connection changed. Open it again.")

    /** Explicitly supplied secrets are new input. A copied profile cannot carry old trust to a new address. */
    fun save(connection: Connection, secrets: Secrets? = null) {
        val old: Connection?
        val saved: Connection
        synchronized(this) {
            old = get(connection.id)
            val changed = old != null && old.fingerprint != connection.fingerprint
            val safe = if (changed) connection.copy(hostKey = null, caCertificatePem = "") else connection
            saved = saveProfile(old, safe, secrets)
        }
        onChanged(old, saved)
    }

    internal suspend fun saveFromEditor(initial: Connection?, edited: Connection, typed: Secrets) =
        withContext(Dispatchers.IO) {
            withRemoteCancellation { saveEdit(initial, edited, typed) }
        }

    /** The editor's cached values are hints only. Read a fresh snapshot for each Test. */
    @Synchronized internal fun secretsForTest(initial: Connection?, edited: Connection, typed: Secrets): Secrets {
        if (initial == null || !initial.sharesCredentialsWith(edited)) return typed
        return snapshot(initial).secrets.merge(typed)
    }

    /** Editor has already cleared trust on address edits. Accept only the exact original profile. */
    internal fun saveEdit(initial: Connection?, edited: Connection, typed: Secrets) {
        val saved = synchronized(this) {
            require(get(edited.id) === initial) { "The saved connection changed. Reopen the editor." }
            saveProfile(initial, edited, typed)
        }
        onChanged(initial, saved)
    }

    /** Call with the store locked. The caller reports the change after unlocking. */
    private fun saveProfile(old: Connection?, input: Connection, typed: Secrets?): Connection {
        val errors = input.validate()
        require(errors.isEmpty()) { errors.joinToString(". ") }
        // Give each edit a fresh snapshot for outstanding trust prompts, even if the
        // caller supplies a previously saved Connection instance again.
        val conn = input.copy(caCertificatePem = input.normalizedCa)
        val id = conn.id
        val same = old != null && old.sharesCredentialsWith(conn)
        val entered = typed ?: Secrets()
        val saved = when {
            !conn.saveSecrets -> Secrets()
            same && old.saveSecrets -> readSaved(old).merge(entered)
            else -> entered
        }
        val previous = memory[id]?.takeIf { same }
        val session = (previous?.secrets ?: saved).merge(entered)
        val sameCredentials = previous == null || previous.secrets == session
        if (old != null && sameCredentials && !Remote.needsReconnect(old, conn)) conn.inheritSessions(old)
        val memoryOnly = if (conn.saveSecrets) previous?.memoryOnly?.without(entered) ?: Secrets() else session
        commit(conn, saved, session, memoryOnly)
        return conn
    }

    fun delete(id: String) {
        val old = synchronized(this) {
            val current = get(id) ?: return
            persist(connections.value - current, blobs - id)
            memory.remove(id)
            current
        }
        onChanged(old, null)
    }

    @Synchronized fun secrets(id: String): Secrets = get(id)?.let { snapshot(it).secrets } ?: Secrets()

    @Synchronized internal fun snapshot(c: Connection): CredentialSnapshot {
        val conn = current(c)
        return memory.getOrPut(c.id) { CredentialSnapshot(readSaved(conn), ++nextRevision, Secrets()) }
    }

    internal fun secrets(c: Connection): Secrets = snapshot(c).secrets

    @Synchronized fun remember(id: String, update: Secrets) {
        val c = get(id) ?: return
        remember(c, update, c.saveSecrets)
    }

    @Synchronized internal fun remember(c: Connection, update: Secrets, save: Boolean) {
        val now = snapshot(c)
        accept(c, now.revision, now.edit, update, if (save) update else Secrets())
    }

    /**
     * Commit only the authenticated attempt and only the fields individually opted in. [revision] and
     * [edit] are those the sign-in began with.
     */
    @Synchronized internal fun accept(
        c: Connection, revision: Long, edit: Long, entered: Secrets, optedIn: Secrets,
    ): CredentialSnapshot {
        RemoteCancellation.current?.check()
        val conn = current(c)
        val old = snapshot(conn)
        // WebDAV can check a password long after the question. Another sign-in may have stored the same one by then.
        val known = !entered.isEmpty && old.secrets.merge(entered) == old.secrets
        if (old.edit != edit || (old.revision != revision && !known)) throw FsException(FsError.AUTH, "Credentials changed. Sign in again.")
        if (entered.isEmpty || (old.revision != revision && optedIn.isEmpty)) return old
        val session = old.secrets.merge(entered)
        val memoryOnly = old.memoryOnly.merge(entered).without(optedIn)
        if (optedIn.isEmpty) {
            RemoteCancellation.commit { memory[c.id] = CredentialSnapshot(session, ++nextRevision, memoryOnly, old.edit) }
        } else {
            // A sign-in is no edit, so an open form for this connection can still be saved.
            val profile = if (conn.saveSecrets) conn else conn.copy(saveSecrets = true).inheritSessions(conn)
            commit(profile, readSaved(conn).merge(optedIn), session, memoryOnly, old.edit)
        }
        return memory.getValue(c.id)
    }

    @Synchronized fun forget(id: String, password: Boolean = false, privateKey: Boolean = false, passphrase: Boolean = false) {
        val c = get(id) ?: return
        val left = forget(c, snapshot(c).revision, Secrets("".takeIf { password }, "".takeIf { privateKey }, "".takeIf { passphrase }))
        // Asked for from outside a sign-in, so it counts as an edit.
        if (left != null) memory[id] = left.copy(edit = ++nextRevision)
    }

    /** An old failure must never erase a newer replacement or an independent saved field. */
    @Synchronized internal fun forget(c: Connection, revision: Long, mask: Secrets): CredentialSnapshot? {
        RemoteCancellation.current?.check()
        val conn = current(c)
        val old = snapshot(conn)
        if (old.revision != revision) return null
        if (mask.isEmpty) return old
        val session = old.secrets.without(mask)
        val memoryOnly = old.memoryOnly.without(mask)
        val saved = readSaved(conn)
        val remaining = saved.without(mask.without(old.memoryOnly))
        if (saved == remaining) {
            RemoteCancellation.commit { memory[c.id] = CredentialSnapshot(session, ++nextRevision, memoryOnly, old.edit) }
        } else commit(conn, remaining, session, memoryOnly, old.edit)
        return memory.getValue(c.id)
    }

    /** Reference comparison also rejects an edit away and back while the question was visible. */
    internal fun trust(expected: Connection, key: TrustedHostKey): Boolean {
        RemoteCancellation.current?.check()
        val updated = expected.copy(hostKey = key).inheritSessions(expected)
        synchronized(this) {
            if (expected.hostKey != null || get(expected.id) !== expected) return false
            persist(connections.value.map { if (it.id == expected.id) updated else it }, blobs)
        }
        onChanged(expected, updated)
        return true
    }

    @Synchronized fun hasSavedSecrets(id: String): Boolean =
        get(id)?.let { runCatching { !readSaved(it).isEmpty }.getOrDefault(false) } ?: false

    private fun aad(c: Connection) = "filexplorer:2:${c.id.length}:${c.id}:${c.fingerprint}".toByteArray()

    private fun encode(c: Connection, secrets: Secrets): String = try {
        val bytes = checkNotNull(cipher).encrypt(secrets.toJson().toString().toByteArray(), aad(c))
        Base64.getEncoder().encodeToString(bytes)
    } catch (e: Exception) {
        throw FsException(FsError.IO, "Could not encrypt credentials. Retry or turn off Remember.", e)
    }

    private fun readSaved(c: Connection): Secrets {
        if (!c.saveSecrets) return Secrets()
        val record = blobs[c.id] ?: return Secrets()
        if (record.startsWith("v1:")) throw FsException(FsError.AUTH,
            "Cannot upgrade saved credentials. Unlock the device and restart or turn off Remember and save.")
        return decode(c, record)
    }

    private fun decode(c: Connection, record: String): Secrets {
        val legacy = record.startsWith("v1:")
        return try {
            val bytes = Base64.getDecoder().decode(record.removePrefix("v1:"))
            val plain = checkNotNull(cipher).decrypt(bytes, if (legacy) null else aad(c))
            Secrets.fromJson(JSONObject(plain.decodeToString()))
        } catch (e: Exception) {
            throw FsException(FsError.AUTH, "Cannot unlock saved credentials. Turn off Remember, save, then enter them again.", e)
        }
    }

    /** [edit] stays the same for a sign-in. Null = this is an edit. */
    private fun commit(c: Connection, saved: Secrets, session: Secrets, memoryOnly: Secrets, edit: Long? = null) {
        val records = if (saved.isEmpty) blobs - c.id else blobs + (c.id to encode(c, saved))
        persist(connections.value.filter { it.id != c.id } + c, records)
        memory[c.id] = CredentialSnapshot(session, ++nextRevision, memoryOnly, edit ?: nextRevision)
    }

    private fun load() {
        val legacy = !file.exists()
        if (legacy && !legacyProfiles.exists()) return
        val data = JSONObject((if (legacy) legacyProfiles else file).readText())
        if (!legacy) require(data.getInt("version") == 2)
        val array = data.getJSONArray("connections")
        val list = (0 until array.length()).map { Connection.fromJson(array.getJSONObject(it)) }
        require(list.distinctBy { it.id }.size == list.size)
        val records = when {
            !legacy -> data.getJSONObject("secrets")
            legacySecrets.exists() -> JSONObject(legacySecrets.readText())
            else -> JSONObject()
        }
        val encrypted = list.filter { it.saveSecrets && records.has(it.id) }.associate {
            it.id to (if (legacy) "v1:" else "") + records.getString(it.id)
        }
        // Rewrap every readable v1 entry before publishing a v2 snapshot. A
        // temporarily unavailable key must not erase credentials or other profiles.
        val migrated = encrypted.toMutableMap()
        for (c in list) {
            val record = encrypted[c.id] ?: continue
            if (!record.startsWith("v1:")) continue
            try {
                migrated[c.id] = encode(c, decode(c, record))
            } catch (_: FsException) {
                _problem.value = "Some saved credentials could not be upgraded. Unlock the device and restart or re-enter them."
            }
        }
        if (legacy) {
            val sanitized = list.map { c ->
                val pem = runCatching { normalizeCa(c.caCertificatePem) }.getOrElse {
                    _problem.value = "Removed invalid private CA data. Check the certificate before reconnecting."
                    ""
                }
                c.copy(caCertificatePem = pem)
            }
            write(sanitized, migrated)
            _connections.value = Saved(sanitized)
        } else {
            if (migrated != encrypted) write(list, migrated)
            _connections.value = Saved(list)
        }
        blobs = migrated
        // A crash after the snapshot rename can leave these behind. Never import them twice.
        for (old in listOf(legacySecrets, legacyProfiles)) {
            if (old.exists() && !old.delete()) _problem.value = "Could not remove old connection storage. Check device storage and restart."
        }
    }

    private fun persist(list: List<Connection>, records: Map<String, String>) {
        check(writable) { problem.value ?: "Storage unavailable" }
        write(list, records)
        blobs = records
        _connections.value = Saved(list)
    }

    private fun write(list: List<Connection>, records: Map<String, String>) {
        val profiles = JSONArray()
        list.forEach { profiles.put(it.toJson()) }
        val snapshot = JSONObject().put("version", 2).put("connections", profiles).put("secrets", JSONObject(records))
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.outputStream().use {
                it.write(snapshot.toString().toByteArray())
                it.fd.sync()
            }
            // The store lock still protects the checked revision. Only the rename commits
            // the decision. Cancellation during encryption or sync leaves both snapshots intact.
            RemoteCancellation.commit {
                check(tmp.renameTo(file)) { "Could not save connections" }
            }
        } finally {
            tmp.delete()
        }
    }
}
