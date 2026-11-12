package dev.muntedcrocodile.filexplorer.connections

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

/** Production uses AndroidKeyStoreKeys only. Host tests explicitly inject ephemeral keys.
 * No key bytes, provider replacement, exported key material or file-key fallback. */
interface CredentialKeys {
 fun create(id: String): javax.crypto.SecretKey
 fun existing(id: String): javax.crypto.SecretKey
}
class AndroidKeyStoreKeys : CredentialKeys {
 private fun alias(id: String): String { require(java.util.UUID.fromString(id).toString() == id); return "filexplorer.connections.$id" }
 override fun create(id: String): SecretKey = try {
  val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
  if (store.containsAlias(alias(id))) fail(ConnectionCode.CONFLICT)
  KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
   init(KeyGenParameterSpec.Builder(alias(id), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
    .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
    .setRandomizedEncryptionRequired(true).setUnlockedDeviceRequired(true).build())
  }.generateKey()
 } catch (cancel: java.util.concurrent.CancellationException) { throw cancel } catch (e: ConnectionException) { throw e } catch (_: Exception) { fail(ConnectionCode.KEY_UNAVAILABLE) }
 override fun existing(id: String): SecretKey = try {
  (KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias(id), null) as? SecretKey)
   ?: fail(ConnectionCode.KEY_UNAVAILABLE)
 } catch (cancel: java.util.concurrent.CancellationException) { throw cancel } catch (e: ConnectionException) { throw e } catch (_: Exception) { fail(ConnectionCode.KEY_UNAVAILABLE) }
}
internal data class Encrypted(val key: String, val nonce: ByteArray, val bytes: ByteArray)
internal class CredentialCipher(private val keys: CredentialKeys) {
 fun seal(clear: ByteArray, aad: ByteArray): Encrypted {
  val id = java.util.UUID.randomUUID().toString()
  try {
   val key = keys.create(id)
   val cipher = Cipher.getInstance("AES/GCM/NoPadding")
   // AndroidKeyStore IND-CPA rejects caller-selected encryption IVs. Ask the JCA
   // provider to generate its randomized IV, supplied with SecureRandom entropy.
   cipher.init(Cipher.ENCRYPT_MODE, key, SecureRandom())
   val nonce = cipher.iv
   if (nonce.size != 12 || cipher.parameters.getParameterSpec(GCMParameterSpec::class.java).tLen != 128) fail(ConnectionCode.KEY_UNAVAILABLE)
   cipher.updateAAD(aad)
   return Encrypted(id, nonce.copyOf(), cipher.doFinal(clear))
  } catch (cancel: java.util.concurrent.CancellationException) { throw cancel } catch (e: ConnectionException) { throw e } catch (_: Exception) { fail(ConnectionCode.KEY_UNAVAILABLE) }
 }
 fun open(blob: Encrypted, aad: ByteArray): ByteArray {
  if (blob.nonce.size != 12 || blob.bytes.size !in 16..1200000) fail(ConnectionCode.CORRUPT)
  try {
   val cipher = Cipher.getInstance("AES/GCM/NoPadding")
   cipher.init(Cipher.DECRYPT_MODE, keys.existing(blob.key), GCMParameterSpec(128, blob.nonce))
   cipher.updateAAD(aad)
   return cipher.doFinal(blob.bytes)
  } catch (cancel: java.util.concurrent.CancellationException) { throw cancel } catch (e: ConnectionException) { throw e }
  catch (_: AEADBadTagException) { fail(ConnectionCode.AUTHENTICATION_FAILED) }
  catch (_: Exception) { fail(ConnectionCode.KEY_UNAVAILABLE) }
 }
}
