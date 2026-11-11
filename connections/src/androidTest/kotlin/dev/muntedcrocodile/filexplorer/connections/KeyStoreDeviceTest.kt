package dev.muntedcrocodile.filexplorer.connections

import android.test.InstrumentationTestCase
import java.security.KeyStore
import java.security.Security

/** Compiled only. Running this requires the separate full-app/device gate. */
@Suppress("DEPRECATION")
class KeyStoreDeviceTest : InstrumentationTestCase() {
 fun testActualAndroidKeyCustodyCipherAndMissingKeyInvalidation() {
  val before=Security.getProviders().map { it.name }
  val keys=AndroidKeyStoreKeys()
  val cipher=CredentialCipher(keys)
  val encrypted=cipher.seal(byteArrayOf(1,2,3),byteArrayOf(4,5))
  try {
   assertNull(keys.existing(encrypted.key).encoded)
   assertTrue(cipher.open(encrypted,byteArrayOf(4,5)).contentEquals(byteArrayOf(1,2,3)))
   val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
   store.deleteEntry("filexplorer.connections.${encrypted.key}")
   try { cipher.open(encrypted,byteArrayOf(4,5)); fail("Deleted key must fail closed") }
   catch(e:ConnectionException) { assertEquals(ConnectionCode.KEY_UNAVAILABLE,e.code) }
  } finally {
   KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("filexplorer.connections.${encrypted.key}")
  }
  assertEquals(before,Security.getProviders().map { it.name })
 }
}
