// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** Encrypts saved credentials. The Android implementation uses a non-exportable AndroidKeyStore AES-GCM key. */
interface SecretCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): ByteArray
}

/**
 * Saved connections as JSON in [dir] (no secrets), plus credentials:
 *  - always kept in memory for this app session once entered;
 *  - written to [secretDir] (noBackupFilesDir) encrypted with [cipher] only for connections
 *    whose [Connection.saveSecrets] is on.
 */
class ConnectionStore(private val dir: File, private val secretDir: File, private val cipher: SecretCipher?) {
    private val file get() = File(dir, "connections.json")
    private val secretFile get() = File(secretDir, "remote-secrets.json")
    private val lock = Any()
    private val memory = ConcurrentHashMap<String, Secrets>()
    private val _connections = MutableStateFlow(load())
    val connections: StateFlow<List<Connection>> = _connections

    /** Called after a connection changes (old, new) or is removed (old, null) so open sessions can be dropped. */
    @Volatile var onChanged: (Connection?, Connection?) -> Unit = { _, _ -> }

    fun get(id: String): Connection? = _connections.value.firstOrNull { it.id == id }

    fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(16)

    /**
     * Inserts or replaces [connection]. [secrets] (if given) replaces the stored credentials.
     * Turning [Connection.saveSecrets] off erases any saved copy from the device.
     */
    fun save(connection: Connection, secrets: Secrets? = null) {
        val errors = connection.validate()
        require(errors.isEmpty()) { errors.joinToString("; ") }
        val old = get(connection.id)
        synchronized(lock) {
            val list = _connections.value.filter { it.id != connection.id } + connection
            persist(list)
            _connections.value = list
            if (secrets != null) memory[connection.id] = secrets
            val current = secrets ?: secrets(connection.id)
            writeSaved(connection.id, if (connection.saveSecrets && cipher != null) current else null)
        }
        onChanged(old, connection)
    }

    fun delete(id: String) {
        val old = get(id)
        synchronized(lock) {
            val list = _connections.value.filter { it.id != id }
            persist(list)
            _connections.value = list
            memory.remove(id)
            writeSaved(id, null)
        }
        onChanged(old, null)
    }

    /** Credentials known for [id]: entered this session, else saved on the device. */
    fun secrets(id: String): Secrets {
        memory[id]?.let { return it }
        val saved = readSaved(id) ?: return Secrets()
        memory[id] = saved
        return saved
    }

    /** Adds credentials entered at a prompt; persists them when the connection opted in. */
    fun remember(id: String, update: Secrets) {
        synchronized(lock) {
            val merged = secrets(id).merge(update)
            memory[id] = merged
            val conn = get(id)
            if (conn?.saveSecrets == true && cipher != null) writeSaved(id, merged)
        }
    }

    /** Drops a rejected credential everywhere so the next attempt asks again. */
    fun forget(id: String, password: Boolean = false, privateKey: Boolean = false, passphrase: Boolean = false) {
        synchronized(lock) {
            val s = secrets(id)
            val updated = Secrets(
                password = if (password) null else s.password,
                privateKey = if (privateKey) null else s.privateKey,
                passphrase = if (passphrase) null else s.passphrase,
            )
            memory[id] = updated
            val conn = get(id)
            if (conn?.saveSecrets == true && cipher != null) writeSaved(id, updated)
        }
    }

    fun setHostKey(id: String, key: TrustedHostKey?) {
        val conn = get(id) ?: return
        synchronized(lock) {
            val list = _connections.value.map { if (it.id == id) conn.copy(hostKey = key) else it }
            persist(list)
            _connections.value = list
        }
        onChanged(conn, get(id))
    }

    fun hasSavedSecrets(id: String): Boolean = synchronized(lock) { readSecretMap().has(id) }

    // ---- persistence ----

    private fun load(): List<Connection> {
        val f = file
        if (!f.isFile) return emptyList()
        return runCatching {
            val arr = JSONObject(f.readText()).optJSONArray("connections") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i -> runCatching { Connection.fromJson(arr.getJSONObject(i)) }.getOrNull() }
        }.getOrDefault(emptyList())
    }

    private fun persist(list: List<Connection>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        atomicWrite(file, JSONObject().put("version", 1).put("connections", arr).toString(2))
    }

    private fun readSecretMap(): JSONObject {
        val f = secretFile
        if (!f.isFile) return JSONObject()
        return runCatching { JSONObject(f.readText()) }.getOrDefault(JSONObject())
    }

    private fun readSaved(id: String): Secrets? {
        val c = cipher ?: return null
        val blob = synchronized(lock) { readSecretMap().optString(id, "") }
        if (blob.isEmpty()) return null
        return runCatching {
            Secrets.fromJson(JSONObject(String(c.decrypt(Base64.getDecoder().decode(blob)), Charsets.UTF_8)))
        }.getOrNull() // Key lost (e.g. device reset): behave as if nothing was saved.
    }

    private fun writeSaved(id: String, secrets: Secrets?) {
        val map = readSecretMap()
        if (secrets == null || secrets.isEmpty || cipher == null) {
            if (!map.has(id)) return
            map.remove(id)
        } else {
            val blob = cipher.encrypt(secrets.toJson().toString().toByteArray(Charsets.UTF_8))
            map.put(id, Base64.getEncoder().encodeToString(blob))
        }
        atomicWrite(secretFile, map.toString())
    }

    private fun atomicWrite(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "Could not save ${target.name}" }
        }
    }
}
