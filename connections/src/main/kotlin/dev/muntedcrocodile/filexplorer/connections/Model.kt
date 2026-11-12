package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import java.io.*
import java.net.URI
import java.security.cert.CertificateFactory
import java.util.UUID

/** Safe errors never retain library exceptions, paths, addresses or credential text. */
enum class ConnectionCode { INVALID, NOT_FOUND, CONFLICT, CORRUPT, UNKNOWN_SCHEMA, LOCKED, KEY_UNAVAILABLE, AUTHENTICATION_FAILED, RECOVERY_REQUIRED, IO, AMBIGUOUS, CLOSED, LIMIT, CHANGED, UNSUPPORTED }
class ConnectionException(val code: ConnectionCode) : IOException("Connection service: ${code.name}")
internal fun fail(code: ConnectionCode): Nothing = throw ConnectionException(code)
sealed interface ConnectionResult<out T> {
 data class Success<T>(val value: T) : ConnectionResult<T>
 data class Failed(val code: ConnectionCode) : ConnectionResult<Nothing>
}
internal inline fun <T> result(action: () -> T): ConnectionResult<T> = try { ConnectionResult.Success(action()) }
 catch (e: java.util.concurrent.CancellationException) { throw e }
 catch (e: ConnectionException) { ConnectionResult.Failed(e.code) }
 catch (_: Exception) { ConnectionResult.Failed(ConnectionCode.IO) }
enum class Authentication { PASSWORD, PRIVATE_KEY }
enum class TrustApproval { EXPLICIT_CALLER_APPROVAL }

/** Opaque identities: only the actual Connections registry can resolve them. */
interface PreparedClaim
enum class PreparedClaimPhase { CURRENT, REVOKED, SERVICE_CLOSED }
data class PreparedClaimFacts(val context: ConnectionAccountContext, val endpoint: RemoteEndpoint, val phase: PreparedClaimPhase)
interface PreparedClaimWatch
data class PreparedClaimEvent(val sequence: Long, val claim: PreparedClaim, val phase: PreparedClaimPhase)
data class PreparedClaimBatch(val throughSequence: Long, val events: List<PreparedClaimEvent>, val lost: Boolean)
data class PreparedWatchStart(val watch: PreparedClaimWatch, val throughSequence: Long)

/** Stable account/namespace context. Revision is persisted by the store; no transport lease,
 * username/hash or client-random identity is substituted into a durable Location. */
data class ConnectionAccountContext(val profileId: String, val revision: Long) {
 init { require(UUID.fromString(profileId).toString() == profileId && revision > 0) }
 val endpointId: EndpointId get() = EndpointId("filexplorer-account-v1:$profileId:$revision")
 companion object {
  fun fromEndpointId(id: EndpointId): ConnectionAccountContext? {
   if (id.value.length > 100) return null
   return try {
   val parts = id.value.split(':', limit = 4)
   if (parts.size != 3 || parts[0] != "filexplorer-account-v1" || parts[2].length > 19) null
   else ConnectionAccountContext(parts[1],parts[2].toLong()).takeIf { it.endpointId == id }
   } catch (_: IllegalArgumentException) { null }
  }
 }
}

/** Non-secret metadata only. Account names belong to encrypted/in-memory credentials. */
class ConnectionSpec(val protocol: RemoteProtocol, val host: String, val port: Int,
 val share: String? = null, val root: String = "/", val authentication: Authentication = Authentication.PASSWORD,
 sshPins: List<String> = emptyList(), privateCa: ByteArray? = null) {
 val sshPins: List<String> = java.util.Collections.unmodifiableList(sshPins.map { it.trim().split(Regex("\\s+")).take(2).joinToString(" ") })
 private val ca = privateCa?.copyOf()
 fun privateCa(): ByteArray? = ca?.copyOf()
 internal fun endpoint(id: String) = RemoteEndpoint(EndpointId(id), protocol, host, port, share)
 internal fun validate() {
  try {
   require(host.length in 1..253 && host.none { it.isISOControl() || it in "\\%@?#/" })
   require(root.length <= 16384 && !root.contains('?') && !root.contains('#'))
   val ep = endpoint("validation")
   require(URI("scheme", null, host, port, "/", null, null).host != null)
   when (protocol) {
    RemoteProtocol.SFTP -> { require(ca == null && sshPins.size in 1..16); SftpProfile(ep, "validation", sshPins.map(SftpHostKey::fromOpenSshPublicKey), SftpCredentials { error("No acquisition") }); require(root == "/") }
    RemoteProtocol.SMB3 -> { require(ca == null && sshPins.isEmpty() && root == "/" && authentication == Authentication.PASSWORD); SmbProfile(ep, SmbCredentials { error("No acquisition") }) }
    RemoteProtocol.HTTPS_WEBDAV -> {
     require(sshPins.isEmpty() && authentication == Authentication.PASSWORD)
     if (ca != null) {
      require(ca.size in 1..65536)
      val certs = CertificateFactory.getInstance("X.509").generateCertificates(ca.inputStream())
      require(certs.size in 1..16 && certs.all { (it as java.security.cert.X509Certificate).basicConstraints >= 0 })
     }
     WebDavProfile(ep, WebDavCredentials { error("No acquisition") }, ca?.let { WebDavTrust.PrivateCa(it) } ?: WebDavTrust.Platform, AbsolutePath(root))
    }
   }
  } catch (_: Exception) { fail(ConnectionCode.INVALID) }
 }
 fun exportedAddress(): String {
  validate()
  val scheme = when(protocol) { RemoteProtocol.SFTP -> "sftp"; RemoteProtocol.SMB3 -> "smb"; else -> "https" }
  return if (protocol == RemoteProtocol.HTTPS_WEBDAV) URI(scheme, null, host, port, null, null, null).toASCIIString() + root
   else URI(scheme, null, host, port, share?.let { "/$it/" } ?: "/", null, null).toASCIIString()
 }
 override fun toString() = "ConnectionSpec([private metadata])"
}
class SavedConnection internal constructor(val id: String, val revision: Long, val spec: ConnectionSpec, val remembered: Boolean) {
 val context: ConnectionAccountContext get() = ConnectionAccountContext(id,revision)
 override fun toString() = "SavedConnection(id=$id, revision=$revision, remembered=$remembered)"
}
/** Every constructor copies supplied buffers; close wipes owned mutable copies only. */
class ConnectionCredentials(val username: String, password: CharArray, val domain: String = "",
 privateKey: ByteArray? = null, passphrase: CharArray? = null) : AutoCloseable {
 internal val password = password.copyOf()
 internal val privateKey = privateKey?.copyOf()
 internal val passphrase = passphrase?.copyOf()
 internal var closed = false
 init { require(username.length in 1..1024 && password.size <= 16384 && domain.length <= 1024 && (privateKey?.size ?: 0) <= 1048576 && (passphrase?.size ?: 0) <= 16384) { "Invalid credential bounds" } }
 internal fun duplicate(): ConnectionCredentials { if (closed) fail(ConnectionCode.CLOSED); return ConnectionCredentials(username, password, domain, privateKey, passphrase) }
 internal fun validate(spec: ConnectionSpec) {
  if (closed) fail(ConnectionCode.CLOSED)
  try {
   when (spec.protocol) {
    RemoteProtocol.SFTP -> { require(username.none { it.isISOControl() }); require((spec.authentication == Authentication.PRIVATE_KEY) == (privateKey != null)); if (privateKey != null) require(privateKey.isNotEmpty()) }
    RemoteProtocol.SMB3 -> { require(privateKey == null); SmbPassword(username, password, domain).close() }
    RemoteProtocol.HTTPS_WEBDAV -> { require(privateKey == null && domain.isEmpty()); WebDavPassword(username, password).close() }
   }
  } catch (_: Exception) { fail(ConnectionCode.INVALID) }
 }
 override fun close() { closed = true; password.fill('\u0000'); privateKey?.fill(0); passphrase?.fill('\u0000') }
 override fun toString() = "ConnectionCredentials([redacted])"
}

/** No remote client, discovery, network or background task is started by preparation. */
class PreparedConnection internal constructor(saved: SavedConnection, private val credential: ConnectionCredentials) : AutoCloseable {
 val context = saved.context
 val endpoint = saved.spec.endpoint(context.endpointId.value)
 private val lock = Any()
 internal val isClosed: Boolean get() = synchronized(lock) { credential.closed }
 private fun <T> use(action: (ConnectionCredentials) -> T): T = synchronized(lock) {
  credential.duplicate().use(action)
 }
 val sftp: SftpProfile? = if (saved.spec.protocol == RemoteProtocol.SFTP) SftpProfile(endpoint, credential.username,
  saved.spec.sshPins.map(SftpHostKey::fromOpenSshPublicKey), SftpCredentials { use { c ->
   if (saved.spec.authentication == Authentication.PRIVATE_KEY) SftpCredential.PrivateKey(c.privateKey!!, c.passphrase) else SftpCredential.Password(c.password)
  } }) else null
 val smb: SmbProfile? = if (saved.spec.protocol == RemoteProtocol.SMB3) SmbProfile(endpoint, SmbCredentials {
  use { SmbPassword(it.username, it.password, it.domain) }
 }) else null
 val webDav: WebDavProfile? = if (saved.spec.protocol == RemoteProtocol.HTTPS_WEBDAV) WebDavProfile(endpoint, WebDavCredentials {
  use { WebDavPassword(it.username, it.password) }
 }, saved.spec.privateCa()?.let { WebDavTrust.PrivateCa(it) } ?: WebDavTrust.Platform, AbsolutePath(saved.spec.root)) else null
 override fun close() = synchronized(lock) { credential.close() }
 override fun toString() = "PreparedConnection([redacted])"
}
