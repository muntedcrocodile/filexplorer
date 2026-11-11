package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.RemoteProtocol
import java.io.*
import java.security.MessageDigest
import java.util.UUID

internal data class Record(val profile: SavedConnection, val encrypted: Encrypted?)
internal data class State(val id: String, val records: Map<String, Record>)
internal object Codec {
 private const val MAGIC = 0x4658434e
 private class WipeStream : ByteArrayOutputStream() { fun wipe() { buf.fill(0); reset() } }
 private fun encode(action: DataOutputStream.() -> Unit): ByteArray {
  val bytes = WipeStream()
  return try { DataOutputStream(bytes).apply(action).flush(); bytes.toByteArray() } finally { bytes.wipe() }
 }
 private fun DataOutputStream.b(value: ByteArray) { writeInt(value.size); write(value) }
 private fun DataInputStream.b(max: Int): ByteArray { val n = readInt(); if (n !in 0..max || n > available()) fail(ConnectionCode.CORRUPT); return ByteArray(n).also { readFully(it) } }
 private fun DataOutputStream.s(value: String) = b(value.toByteArray(Charsets.UTF_8))
 private fun DataInputStream.s(max: Int = 16384): String {
  val bytes = b(max)
  return try { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
   catch (_: Exception) { fail(ConnectionCode.CORRUPT) }
 }
 private fun DataOutputStream.chars(value: CharArray) { writeInt(value.size); value.forEach { writeChar(it.code) } }
 private fun DataInputStream.chars(): CharArray { val n = readInt(); if (n !in 0..16384 || n > available()/2) fail(ConnectionCode.CORRUPT); return CharArray(n) { readChar() } }
 private fun DataOutputStream.spec(v: ConnectionSpec) {
  s(v.protocol.name); s(v.host); writeInt(v.port); s(v.share ?: ""); s(v.root); s(v.authentication.name)
  writeInt(v.sshPins.size); v.sshPins.forEach { s(it) }; b(v.privateCa() ?: byteArrayOf())
 }
 private fun DataInputStream.spec(): ConnectionSpec {
  val protocol = RemoteProtocol.valueOf(s(64)); val host = s(1024); val port = readInt(); val share = s(1024).ifEmpty { null }
  val root = s(); val auth = Authentication.valueOf(s(64)); val n = readInt(); if (n !in 0..16) fail(ConnectionCode.CORRUPT)
  return ConnectionSpec(protocol, host, port, share, root, auth, List(n) { s(32768) }, b(65536).takeIf { it.isNotEmpty() }).also { it.validate() }
 }
 fun binding(state: String, profile: SavedConnection): ByteArray = encode { writeInt(MAGIC); writeInt(1); s(state); s(profile.id); writeLong(profile.revision); spec(profile.spec) }
 fun sameSpec(a: ConnectionSpec, b: ConnectionSpec): Boolean = encode { spec(a) }.contentEquals(encode { spec(b) })
 fun secret(value: ConnectionCredentials): ByteArray = encode {
  s(value.username); chars(value.password); s(value.domain); b(value.privateKey ?: byteArrayOf()); writeBoolean(value.passphrase != null); value.passphrase?.let { chars(it) }
 }
 fun secret(bytes: ByteArray): ConnectionCredentials = DataInputStream(bytes.inputStream()).use { input ->
  val user = input.s(4096); val pass = input.chars()
  var key: ByteArray? = null; var phrase: CharArray? = null
  try {
   val domain = input.s(4096); key = input.b(1048576).takeIf { it.isNotEmpty() }; phrase = if (input.readBoolean()) input.chars() else null
   if (input.available() != 0) fail(ConnectionCode.CORRUPT)
   ConnectionCredentials(user, pass, domain, key, phrase)
  } finally { pass.fill('\u0000'); key?.fill(0); phrase?.fill('\u0000') }
 }
 fun state(state: State): ByteArray {
  val payload = encode {
   writeInt(MAGIC); writeInt(1); s(state.id); writeInt(state.records.size)
   state.records.values.sortedBy { it.profile.id }.forEach { r ->
    val p = r.profile; s(p.id); writeLong(p.revision); spec(p.spec); writeBoolean(r.encrypted != null)
    r.encrypted?.let { s(it.key); b(it.nonce); b(it.bytes) }
   }
  }
  return MessageDigest.getInstance("SHA-256").digest(payload) + payload
 }
 fun state(bytes: ByteArray): State {
  try {
   if (bytes.size !in 44..(32*1024*1024)) fail(ConnectionCode.CORRUPT)
   val body = bytes.copyOfRange(32, bytes.size)
   if (!MessageDigest.isEqual(bytes.copyOfRange(0,32), MessageDigest.getInstance("SHA-256").digest(body))) fail(ConnectionCode.CORRUPT)
   return DataInputStream(body.inputStream()).use { input ->
    if (input.readInt() != MAGIC) fail(ConnectionCode.CORRUPT)
    if (input.readInt() != 1) fail(ConnectionCode.UNKNOWN_SCHEMA)
    val id = input.s(64); UUID.fromString(id)
    val n = input.readInt(); if (n !in 0..128) fail(ConnectionCode.CORRUPT)
    val records = linkedMapOf<String,Record>()
    repeat(n) {
     val pid = input.s(64); require(UUID.fromString(pid).toString() == pid)
     val revision = input.readLong(); require(revision > 0)
     val spec = input.spec()
     val encrypted = if (input.readBoolean()) Encrypted(input.s(64).also { UUID.fromString(it) }, input.b(12), input.b(1200000)) else null
     if (encrypted != null && (encrypted.nonce.size != 12 || encrypted.bytes.size < 16)) fail(ConnectionCode.CORRUPT)
     if (records.put(pid,Record(SavedConnection(pid,revision,spec,encrypted != null),encrypted)) != null) fail(ConnectionCode.CORRUPT)
    }
    if (input.available() != 0) fail(ConnectionCode.CORRUPT)
    State(id,records)
   }
  } catch (e: ConnectionException) { throw e } catch (_: Exception) { fail(ConnectionCode.CORRUPT) }
 }
}
