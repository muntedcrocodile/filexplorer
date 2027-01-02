// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

class ConnectionSafetyTest {
    @get:Rule val folder = TemporaryFolder()
    private val profile = Connection("a", Protocol.SFTP, "server", "host", username = "me", saveSecrets = true)
    private val pin = TrustedHostKey("ssh-ed25519", "SHA256:abc")
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private var fail = false
    private val cipher = object : SecretCipher {
        override fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray {
            check(!fail)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            c.updateAAD(aad)
            return c.iv + c.doFinal(plain)
        }
        override fun decrypt(blob: ByteArray, aad: ByteArray?): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, blob, 0, 12))
            if (aad != null) c.updateAAD(aad)
            return c.doFinal(blob, 12, blob.size - 12)
        }
    }
    private fun store() = ConnectionStore(folder.root, folder.root, cipher)
    private val file get() = File(folder.root, "remote-connections-v2.json")

    @Test fun identitySurvivesRoundTripButNotEndpointOrAccountEdit() {
        val store = store()
        val smb = profile.copy(protocol = Protocol.SMB, share = "data")
        store.save(smb)
        val root = Location.Remote(smb.id, "/", smb.address, smb.fingerprint)
        assertTrue(store.matches(Location.fromJson(root.toJson()) as Location.Remote))
        assertFalse(store.matches(root.copy(fingerprint = null)))
        store.save(smb.copy(label = "new name", startPath = "/work"))
        assertTrue(store.matches(root))
        for (change in listOf(smb.copy(host = "other"), smb.copy(port = 1234), smb.copy(username = "you"),
            smb.copy(share = "other"), smb.copy(domain = "different"), profile)) {
            store.save(change)
            assertFalse(store.matches(root))
        }
        val dav = profile.copy(protocol = Protocol.WEBDAV)
        assertNotEquals(dav.fingerprint, dav.copy(basePath = "/work").fingerprint)
        assertNotEquals(dav.fingerprint, dav.copy(username = "other").fingerprint)
    }

    @Test fun editClearsAllCredentialsAndRejectsStaleWrites() {
        val s = store()
        s.save(profile.copy(hostKey = pin), Secrets("pw", "key", "phrase"))
        val old = s.get("a")!!
        s.save(old.copy(host = "other"))
        assertNull(s.get("a")!!.hostKey)
        assertTrue(s.secrets("a").isEmpty)
        assertTrue(store().secrets("a").isEmpty)
        assertThrows(FsException::class.java) { s.secrets(old) }
        assertThrows(FsException::class.java) { s.remember(old, Secrets("stale"), true) }
        assertThrows(IllegalArgumentException::class.java) { s.saveEdit(old, old, Secrets("stale")) }
    }

    @Test fun trustDecisionRequiresExactOriginalProfileAndPin() {
        val s = store()
        s.save(profile)
        val old = s.get("a")!!
        s.save(profile.copy(port = 23))
        assertFalse(s.trust(old, pin))
        s.save(profile)
        assertFalse(s.trust(old, pin))
        val fresh = s.get("a")!!
        assertTrue(s.trust(fresh, pin))
        assertFalse(s.trust(fresh, pin.copy(fingerprint = "other")))
        assertEquals(pin, store().get("a")!!.hostKey)
    }

    @Test fun aNewPasswordAloneAlsoPutsANewProfileInPlace() {
        val s = store()
        s.save(profile, Secrets("old"))
        val old = s.get("a")!!
        var told: Connection? = null
        s.onChanged = { _, new -> told = new }
        s.saveEdit(old, old, Secrets("new"))
        val now = s.get("a")!!
        assertEquals(old, now)
        assertNotSame(old, now)
        assertSame(told, now)
        assertSame(now, s.connections.value.single())
        assertEquals("new", s.secrets(now).password)
        assertFalse(s.trust(old, pin))
        assertTrue(s.trust(now, pin))
    }

    @Test fun aSignInThatSavesItsPasswordLeavesAnOpenFormValid() {
        val s = store()
        s.save(profile, Secrets("old"))
        val opened = s.get("a")!!
        s.remember(opened, Secrets("typed"), true)
        assertSame(opened, s.get("a"))
        s.saveEdit(opened, opened.copy(label = "renamed"), Secrets())
        assertEquals("typed", store().secrets("a").password)
    }

    @Test fun uncheckedPromptDoesNotPersistEvenWithSavedCredentialsAndSubsequentEdits() {
        val s = store()
        s.save(profile, Secrets("old", "key"))
        s.remember(profile, Secrets(password = "replacement"), false)
        s.remember(profile, Secrets(passphrase = "phrase"), true)
        s.saveEdit(s.get("a"), profile.copy(label = "renamed"), Secrets())
        assertEquals(Secrets("replacement", "key", "phrase"), s.secrets("a"))
        assertEquals(Secrets("old", "key", "phrase"), store().secrets("a"))
    }

    @Test fun uncheckedDialogDoesNotOptInWhenAnotherFieldIsLaterSaved() = runBlocking {
        val s = store()
        s.save(profile.copy(saveSecrets = false))
        val c = s.get(profile.id)!!
        val credentials = InteractiveCredentials(s)
        withTimeout(5000) {
            val password = async(Dispatchers.IO) { credentials.secret(c, SecretKind.PASSWORD, false) }
            RemotePrompts.answer(RemotePrompts.pending.first { it.isNotEmpty() }.single().id,
                PromptAnswer.Text("memory only", save = false))
            assertEquals("memory only", password.await())
            val key = async(Dispatchers.IO) { credentials.secret(c, SecretKind.PRIVATE_KEY, false) }
            RemotePrompts.answer(RemotePrompts.pending.first { it.isNotEmpty() }.single().id,
                PromptAnswer.Text("saved key", save = true))
            assertEquals("saved key", key.await())
            assertTrue(s.secrets(c.id).isEmpty)
            assertTrue(store().secrets(c.id).isEmpty)
            credentials.authenticated(c)
        }
        assertEquals(Secrets("memory only", "saved key"), s.secrets(c.id))
        assertEquals(Secrets(privateKey = "saved key"), store().secrets(c.id))
    }

    @Test fun attemptCannotReadCredentialsAcrossProfilesOrRevisions() {
        val s = store()
        val other = profile.copy(id = "b")
        s.save(profile, Secrets("first", "key"))
        s.save(other, Secrets("second"))
        val login = InteractiveCredentials(s).forAttempt()
        assertEquals("first", login.secret(profile, SecretKind.PASSWORD, false))
        assertThrows(FsException::class.java) { login.secret(other, SecretKind.PASSWORD, false) }
        s.save(profile, Secrets(privateKey = "changed"))
        assertThrows(FsException::class.java) { login.secret(profile, SecretKind.PRIVATE_KEY, false) }
    }

    @Test fun staleRejectionCannotRemoveAnEditedCredential() {
        val s = store()
        s.save(profile, Secrets("first"))
        val login = InteractiveCredentials(s).forAttempt()
        assertEquals("first", login.secret(profile, SecretKind.PASSWORD, false))
        s.save(profile, Secrets("second"))
        assertThrows(FsException::class.java) { login.rejected(profile, SecretKind.PASSWORD) }
        assertEquals("second", s.secrets("a").password)
        assertEquals("second", store().secrets("a").password)
    }

    @Test fun rejectedPromptAndUncheckedReplacementLeaveIndependentSavedPassword() = runBlocking {
        val s = store()
        s.save(profile, Secrets("independent"))
        val factory = InteractiveCredentials(s)
        suspend fun prompt(login: RemoteCredentials, value: String, save: Boolean) = withTimeout(5000) {
            val reply = async(Dispatchers.IO) { login.secret(profile, SecretKind.PASSWORD, true) }
            RemotePrompts.answer(RemotePrompts.pending.first { it.isNotEmpty() }.single().id,
                PromptAnswer.Text(value, save))
            assertEquals(value, reply.await())
        }
        val first = factory.forAttempt()
        prompt(first, "wrong", true)
        first.rejected(profile, SecretKind.PASSWORD)
        first.ended(profile, null)
        assertEquals("independent", s.secrets("a").password)
        val second = factory.forAttempt()
        prompt(second, "memory", false)
        second.authenticated(profile)
        assertEquals("memory", s.secrets("a").password)
        assertEquals("independent", store().secrets("a").password)
        val third = factory.forAttempt()
        assertEquals("memory", third.secret(profile, SecretKind.PASSWORD, false))
        third.rejected(profile, SecretKind.PASSWORD)
        assertEquals("independent", store().secrets("a").password)
    }

    @Test fun slowSuccessfulPromptCannotOverwriteAnotherSignIn() = runBlocking {
        val s = store()
        s.save(profile)
        val login = InteractiveCredentials(s).forAttempt()
        withTimeout(5000) {
            val reply = async(Dispatchers.IO) { login.secret(profile, SecretKind.PASSWORD, false) }
            val prompt = RemotePrompts.pending.first { it.isNotEmpty() }.single()
            s.remember("a", Secrets("newer"))
            RemotePrompts.answer(prompt.id, PromptAnswer.Text("late", true))
            reply.await()
        }
        assertThrows(FsException::class.java) { login.authenticated(profile) }
        assertEquals("newer", store().secrets("a").password)
    }

    @Test fun aSignInThatBeganBeforeAChangeOfTheConnectionIsRefused() = runBlocking {
        val changes = listOf<(ConnectionStore) -> Unit>(
            { it.save(it.get("a")!!.copy(saveSecrets = false)) },
            { it.forgetPassword("a") },
            { it.save(it.get("a")!!.copy(label = "edited", saveSecrets = false)) },
            { it.delete("a"); it.save(profile.copy(saveSecrets = false)) },
        )
        // The same password is stored before the change, after it, or both.
        for (change in changes) for ((before, after) in listOf(true to false, false to true, true to true)) {
            val s = store()
            s.delete("a")
            s.save(profile.copy(saveSecrets = false))
            val login = InteractiveCredentials(s).forAttempt()
            withTimeout(5000) {
                val reply = async(Dispatchers.IO) { login.secret(s.get("a")!!, SecretKind.PASSWORD, false) }
                RemotePrompts.answer(RemotePrompts.pending.first { it.isNotEmpty() }.single().id, PromptAnswer.Text("same", true))
                reply.await()
            }
            login.ended(profile, null)
            if (before) s.remember("a", Secrets("same"))
            change(s)
            if (after) s.remember("a", Secrets("same"))
            assertThrows(FsException::class.java) { login.authenticated(s.get("a")!!) }
            assertFalse(s.get("a")!!.saveSecrets)
            assertTrue(store().secrets("a").isEmpty)
        }
    }

    @Test fun cancellationDuringAuthenticationCannotForgetSavedFields() {
        val s = store()
        val saved = Secrets("password", "private key", "passphrase")
        s.save(profile, saved)
        val scope = RemoteCancellation()
        val login = InteractiveCredentials(s).forAttempt()
        scope.run {
            assertEquals(saved.password, login.secret(profile, SecretKind.PASSWORD, false))
            scope.cancel()
            for (kind in SecretKind.entries) {
                assertThrows(java.util.concurrent.CancellationException::class.java) { login.rejected(profile, kind) }
            }
        }
        assertEquals(saved, s.secrets(profile.id))
        assertEquals(saved, store().secrets(profile.id))
    }

    @Test fun cancellationWhilePreparingARevisionCheckedCommitKeepsMemoryAndDisk() = runBlocking {
        for (reject in listOf(true, false)) {
            val preparing = CountDownLatch(1)
            val resume = CountDownLatch(1)
            var armed = false
            val paused = object : SecretCipher by cipher {
                override fun decrypt(blob: ByteArray, aad: ByteArray?): ByteArray {
                    if (armed) {
                        preparing.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                    }
                    return cipher.decrypt(blob, aad)
                }
            }
            val saved = Secrets("original", "private key")
            store().save(profile, saved)
            val s = ConnectionStore(folder.root, folder.root, paused)
            val scope = RemoteCancellation()
            val before = file.readBytes()
            val login = InteractiveCredentials(s).forAttempt()
            assertEquals("original", login.secret(profile, SecretKind.PASSWORD, false))
            if (!reject) withTimeout(5000) {
                val reply = async(Dispatchers.IO) { login.secret(profile, SecretKind.PASSWORD, true) }
                RemotePrompts.answer(RemotePrompts.pending.first { it.isNotEmpty() }.single().id,
                    PromptAnswer.Text("replacement", save = true))
                assertEquals("replacement", reply.await())
            }
            armed = true
            val worker = async(Dispatchers.IO) {
                runCatching {
                    scope.run {
                        if (reject) login.rejected(profile, SecretKind.PASSWORD) else login.authenticated(profile)
                    }
                }.exceptionOrNull()
            }
            try {
                assertTrue(preparing.await(5, TimeUnit.SECONDS))
                scope.cancel()
            } finally {
                resume.countDown()
            }
            assertTrue(worker.await() is java.util.concurrent.CancellationException)
            assertArrayEquals(before, file.readBytes())
            assertEquals(saved, s.secrets(profile.id))
            assertEquals(saved, store().secrets(profile.id))
        }
    }

    @Test fun failedEncryptionOrRenameLeavesPreviousSnapshotAndSessionCache() {
        val s = store()
        s.save(profile, Secrets("initial"))
        val bytes = file.readBytes()
        var changed = false
        s.onChanged = { _, _ -> changed = true }
        fail = true
        assertThrows(FsException::class.java) { s.save(profile.copy(label = "edit"), Secrets("new")) }
        File(folder.root, file.name + ".tmp").mkdir()
        assertThrows(Exception::class.java) { s.delete("a") }
        assertFalse(changed)
        assertEquals(profile, s.get("a"))
        assertEquals("initial", s.secrets("a").password)
        assertArrayEquals(bytes, file.readBytes())
        assertEquals("initial", store().secrets("a").password)
    }

    @Test fun migratedRecordRejectsWrongProfileAndEndpoint() {
        val legacy = cipher.encrypt(Secrets("original").toJson().toString().toByteArray(), byteArrayOf())
        File(folder.root, "connections.json").writeText(JSONObject().put("connections",
            JSONArray().put(profile.toJson())).toString())
        File(folder.root, "remote-secrets.json").writeText(JSONObject().put("a",
            Base64.getEncoder().encodeToString(legacy)).toString())
        val s = store()
        assertEquals("original", s.secrets("a").password)
        assertFalse(file.readText().contains("v1:"))
        assertFalse(File(folder.root, "remote-secrets.json").exists())
        s.save(profile.copy(id = "b"), Secrets("different"))
        val data = JSONObject(file.readText())
        val blobs = data.getJSONObject("secrets")
        blobs.put("b", blobs.getString("a"))
        data.getJSONArray("connections").getJSONObject(0).put("host", "different")
        file.writeText(data.toString())
        val again = store()
        for (id in listOf("a", "b")) {
            assertThrows(FsException::class.java) { again.secrets(id) }
        }
        again.save(profile.copy(saveSecrets = false))
        assertTrue(store().secrets("a").isEmpty)
    }

    private fun certificate(index: Int = 0): String {
        val managers = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
        managers.init(null as java.security.KeyStore?)
        val cert = managers.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first().acceptedIssuers[index]
        return "-----BEGIN CERTIFICATE-----\n" + Base64.getEncoder().encodeToString(cert.encoded) +
            "\n-----END CERTIFICATE-----"
    }

    @Test fun onlyACheckedCertificateGoesIntoTheForm() = runBlocking {
        val ca = normalizeCa(certificate())
        val form = ConnectionForm(profile.copy(protocol = Protocol.WEBDAV, caCertificatePem = ca), isNew = false)
        fun editor() = ConnectionFields(form, LatestAttempt(this))
        val fields = editor()
        for (text in listOf("typed-text", "-----BEGIN PRIVATE KEY-----\ntyped-text", ca + "typed-text")) {
            fields.changeCertificate(text)
            assertEquals(text, fields.certificate)
            assertFalse(fields.certificateChecked)
            assertEquals(ca, form.settings.value.caCertificatePem)
            assertFalse("typed-text" in form.settings.value.toString())
        }
        // Another editor for the same form starts with the last certificate that was checked.
        assertEquals(ca, editor().certificate)
        fields.changeCertificate(certificate(1))
        assertTrue(fields.certificateChecked)
        assertEquals(normalizeCa(certificate(1)), form.settings.value.caCertificatePem)
        fields.changeCertificate("")
        assertTrue(fields.certificateChecked)
        assertEquals("", form.settings.value.caCertificatePem)
    }

    @Test fun trustChangesDropCredentialsWithoutRebindingLocations() {
        val s = store()
        val dav = profile.copy(protocol = Protocol.WEBDAV)
        s.save(dav, Secrets("original"))
        val old = s.get(dav.id)!!
        val changed = dav.copy(caCertificatePem = certificate())
        val root = Location.Remote(dav.id, "/", dav.address, dav.fingerprint)
        assertTrue(s.secretsForTest(old, changed, Secrets()).isEmpty)
        s.saveEdit(old, changed, Secrets())
        assertTrue(s.matches(root))
        assertTrue(s.secrets(dav.id).isEmpty)
        assertTrue(store().secrets(dav.id).isEmpty)
        assertThrows(FsException::class.java) { s.secrets(old) }
        s.save(changed, Secrets("new"))
        val normalized = s.get(dav.id)!!
        assertEquals("new", s.secretsForTest(normalized, changed, Secrets()).password)
        s.saveEdit(normalized, changed, Secrets())
        assertEquals("new", store().secrets(dav.id).password)
        val replacement = changed.copy(caCertificatePem = certificate(1))
        assertTrue(s.secretsForTest(normalized, replacement, Secrets()).isEmpty)
        assertEquals("typed", s.secretsForTest(normalized, replacement, Secrets("typed")).password)
        s.save(replacement)
        assertTrue(store().secrets(dav.id).isEmpty)
    }

    @Test fun testUsesCurrentCredentialInsteadOfEditorHint() {
        val s = store()
        s.save(profile, Secrets("old"))
        val initial = s.get(profile.id)!!
        assertEquals("old", s.secretsForTest(initial, initial, Secrets()).password)
        s.forgetPassword(profile.id)
        assertTrue(s.secretsForTest(initial, initial, Secrets()).isEmpty)
        s.remember(profile.id, Secrets("replacement"))
        assertEquals("replacement", s.secretsForTest(initial, initial, Secrets()).password)
        assertEquals("typed", s.secretsForTest(initial, initial, Secrets("typed")).password)
    }

    @Test fun cancellingEditorDuringSavePreventsPublication() = runBlocking {
        val preparing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val paused = object : SecretCipher by cipher {
            override fun encrypt(plain: ByteArray, aad: ByteArray): ByteArray {
                preparing.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                return cipher.encrypt(plain, aad)
            }
        }
        val s = ConnectionStore(folder.root, folder.root, paused)
        val job = async(Dispatchers.Default) { s.saveFromEditor(null, profile, Secrets("typed")) }
        try {
            assertTrue(preparing.await(10, TimeUnit.SECONDS))
            job.cancel()
        } finally {
            resume.countDown()
        }
        job.join()
        assertNull(s.get(profile.id))
        assertFalse(file.exists())
    }

    @Test fun pickerStopsAtLimitAndCaRejectsNonCertificateData() {
        var read = 0
        val source = object : InputStream() {
            override fun read(): Int { read++; return 32 }
        }
        assertThrows(IllegalArgumentException::class.java) { readCredential(source) }
        assertEquals(256 * 1024 + 1, read)
        val pem = certificate()
        val normalized = normalizeCa(pem)
        assertEquals(normalized, normalizeCa(normalized))
        val bad = pem + "\n-----BEGIN PRIVATE KEY-----\nsecret\n-----END PRIVATE KEY-----"
        val dav = profile.copy(protocol = Protocol.WEBDAV, caCertificatePem = bad)
        assertThrows(IllegalArgumentException::class.java) { store().save(dav) }
        assertFalse(file.exists())
    }

    @Test fun smbStartPathIsValidatedBeforeNormalization() {
        val smb = profile.copy(protocol = Protocol.SMB, share = "files", startPath = "/a\\b/../ok")
        assertTrue(smb.validate().isNotEmpty())
        assertTrue(smb.copy(startPath = "/a/b").validate().isEmpty())
    }
}
