// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Reversible stand-in for the AndroidKeyStore cipher: proves plaintext never reaches disk. */
private class XorCipher : SecretCipher {
    override fun encrypt(plain: ByteArray, aad: ByteArray) = byteArrayOf(7) + plain.map { (it.toInt() xor 0x5a).toByte() }
    override fun decrypt(blob: ByteArray, aad: ByteArray?) = blob.drop(1).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
}

class ConnectionStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun sftp(id: String = "c1", save: Boolean = false) = Connection(
        id = id, protocol = Protocol.SFTP, label = "Box", host = "example.org", port = 2222, username = "me",
        hostKey = TrustedHostKey("ssh-ed25519", "SHA256:abc"), tmuxSession = "main", saveSecrets = save,
    )

    private fun allText(dir: File) = dir.walkTopDown().filter { it.isFile }.joinToString("\n") { it.readText() }

    @Test fun connectionRoundTripsWithoutSecrets() {
        val dir = tmp.newFolder("files"); val nb = tmp.newFolder("nobackup")
        val store = ConnectionStore(dir, nb, XorCipher())
        store.save(sftp(), Secrets(password = "hunter2-secret"))
        assertEquals("hunter2-secret", store.secrets("c1").password)
        assertFalse(allText(dir).contains("hunter2"))
        assertFalse(allText(nb).contains("hunter2"))
        // A new process (fresh store) does not know the password: it was only kept in memory.
        val reloaded = ConnectionStore(dir, nb, XorCipher())
        assertEquals(sftp(), reloaded.get("c1"))
        assertNull(reloaded.secrets("c1").password)
    }

    @Test fun optedInSecretsAreEncryptedAndSurviveRestart() {
        val dir = tmp.newFolder("files"); val nb = tmp.newFolder("nobackup")
        val store = ConnectionStore(dir, nb, XorCipher())
        store.save(sftp(save = true), Secrets(password = "pw-123456", privateKey = "-----BEGIN OPENSSH PRIVATE KEY-----", passphrase = "pp-987"))
        val disk = allText(dir) + allText(nb)
        listOf("pw-123456", "OPENSSH", "pp-987").forEach { assertFalse("plaintext $it on disk", disk.contains(it)) }
        val reloaded = ConnectionStore(dir, nb, XorCipher())
        assertEquals(Secrets("pw-123456", "-----BEGIN OPENSSH PRIVATE KEY-----", "pp-987"), reloaded.secrets("c1"))
        // Opting out erases the saved copy.
        reloaded.save(reloaded.get("c1")!!.copy(saveSecrets = false))
        assertNull(ConnectionStore(dir, nb, XorCipher()).secrets("c1").password)
    }

    @Test fun forgetAndDelete() {
        val dir = tmp.newFolder("files"); val nb = tmp.newFolder("nobackup")
        val store = ConnectionStore(dir, nb, XorCipher())
        store.save(sftp(save = true), Secrets(password = "a"))
        store.forgetPassword("c1")
        assertNull(ConnectionStore(dir, nb, XorCipher()).secrets("c1").password)
        store.remember("c1", Secrets(password = "b"))
        assertEquals("b", ConnectionStore(dir, nb, XorCipher()).secrets("c1").password)
        store.delete("c1")
        assertNull(store.get("c1"))
        assertTrue(ConnectionStore(dir, nb, XorCipher()).secrets("c1").isEmpty)
    }

    @Test fun secretsNeverAppearInAddressesOrToString() {
        val c = sftp()
        assertEquals("sftp://me@example.org:2222", c.address)
        val loc = Location.Remote(c.id, "/home/me", c.address)
        assertEquals("sftp://me@example.org:2222/home/me", loc.display)
        assertEquals("Secrets(redacted)", Secrets(password = "x").toString())
        assertEquals("Text(redacted)", PromptAnswer.Text("x", false).toString())
        assertFalse(loc.toJson().toString().contains("x\""))
    }

    @Test fun validation() {
        assertTrue(sftp().validate().isEmpty())
        assertFalse(sftp().copy(host = "").validate().isEmpty())
        assertFalse(sftp().copy(tmuxSession = "a b;rm").validate().isEmpty())
        assertFalse(Connection("x", Protocol.SMB, "S", "h", username = "u").validate().isEmpty()) // no share
        assertEquals("smb://u@h/files", Connection("x", Protocol.SMB, "S", "h", username = "u", share = "files").address)
        assertEquals("https://h:8443/dav/me", Connection("x", Protocol.WEBDAV, "W", "h", 8443, basePath = "/dav/me/").address)
    }

    @Test fun reconnectOnlyForRelevantChanges() {
        val a = sftp()
        assertFalse(Remote.needsReconnect(a, a.copy(label = "Other", tmuxSession = "", saveSecrets = true)))
        assertTrue(Remote.needsReconnect(a, a.copy(port = 22)))
        assertTrue(Remote.needsReconnect(a, a.copy(hostKey = null)))
        assertFalse(Remote.needsReconnect(a.copy(hostKey = null), a))
    }
}

class RemotePathTest {
    @Test fun normalize() {
        assertEquals("/", RemotePaths.normalize(""))
        assertEquals("/", RemotePaths.normalize("/"))
        assertEquals("/a/b", RemotePaths.normalize("/a//b/"))
        assertEquals("/b", RemotePaths.normalize("/a/../b/."))
        assertEquals("/", RemotePaths.normalize("/../.."))
    }

    @Test fun joinParentName() {
        assertEquals("/x", RemotePaths.join("/", "x"))
        assertEquals("/a/x", RemotePaths.join("/a", "x"))
        assertNull(RemotePaths.parent("/"))
        assertEquals("/", RemotePaths.parent("/a"))
        assertEquals("/a", RemotePaths.parent("/a/b"))
        assertEquals("b", RemotePaths.name("/a/b"))
    }

    @Test fun shellQuoting() {
        val c = Connection("c", Protocol.SFTP, "L", "h", username = "u")
        assertNull(SshShellTransport.command(c, null))
        val dir = "d=\$(printf \"%b.\" \"\$1\") && cd -- \"\${d%.}\" && shift && "
        val tmux = "exec tmux new-session -A -s \"\$1\""
        assertEquals("/bin/sh -c '${dir}exec \"\${SHELL:-/bin/sh}\" -l' filexplorer '\\0057\\0141'",
            SshShellTransport.command(c, "/a"))
        assertEquals("/bin/sh -c '$tmux' filexplorer 'work'", SshShellTransport.command(c.copy(tmuxSession = "work"), null))
        assertEquals("/bin/sh -c '$dir$tmux' filexplorer '\\0057\\0141\\0047\\0142' 'work'",
            SshShellTransport.command(c.copy(tmuxSession = "work"), "/a'b"))
    }

    @Test fun smbPaths() {
        assertEquals("", SmbSession.smbPath("/"))
        assertEquals("a\\b c", SmbSession.smbPath("/a/b c"))
    }

    @Test fun webdavUrls() {
        val c = Connection("w", Protocol.WEBDAV, "W", "dav.example", 443, basePath = "/remote.php/dav/files/me")
        assertEquals("https://dav.example/remote.php/dav/files/me", WebDavSession.baseUrl(c).toString())
        fun path(href: String) = WebDavXml.listing("""<multistatus xmlns="DAV:"><response><href>$href</href><propstat><prop><resourcetype/></prop>
            <status>HTTP/1.1 200 OK</status></propstat></response></multistatus>""".byteInputStream(), WebDavSession.baseUrl(c).toString()).resources.single().serverPath
        assertEquals("/remote.php/dav/files/me/a b/c#d", path("/remote.php/dav/files/me/a%20b/c%23d/"))
        assertEquals("/remote.php/dav/files/me/x", path("https://dav.example/remote.php/dav/files/me/x"))
        assertEquals("/remote.php/dav/files/me/raw space", path("/remote.php/dav/files/me/raw space"))
    }
}

class WebDavXmlTest {
    private val sample = """<?xml version="1.0" encoding="utf-8"?>
<d:multistatus xmlns:d="DAV:" xmlns:x="urn:other">
  <d:response>
    <d:href>/dav/folder/</d:href>
    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:getlastmodified>Wed, 01 Jan 2025 00:00:00 GMT</d:getlastmodified></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
    <d:propstat><d:prop><d:getcontentlength/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
  </d:response>
  <d:response>
    <d:href>/dav/folder/caf%C3%A9%20%E9%9B%AA.txt</d:href>
    <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>42</d:getcontentlength><d:getetag>"abc-1"</d:getetag>
      <d:getcontenttype>text/plain</d:getcontenttype><d:getlastmodified>Thu, 02 Jan 2025 03:04:05 GMT</d:getlastmodified></d:prop>
      <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  </d:response>
  <d:response>
    <d:href>https://host/dav/folder/sub/</d:href>
    <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  </d:response>
  <d:response><d:href>/dav/folder/gone</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>
  <x:ignored/>
</d:multistatus>"""

    @Test fun parsesMultistatus() {
        val list = WebDavXml.listing(sample.byteInputStream(), "https://host/dav/folder").resources
        assertEquals(3, list.size)
        val dir = list[0]
        assertEquals("/dav/folder", dir.serverPath)
        assertTrue(dir.collection)
        assertEquals(1735689600000L, dir.modified)
        assertNull(dir.size)
        val file = list[1]
        assertEquals("/dav/folder/café 雪.txt", file.serverPath)
        assertFalse(file.collection)
        assertEquals(42L, file.size)
        assertEquals("\"abc-1\"", file.etag)
        assertEquals("text/plain", file.contentType)
        assertEquals(1735787045000L, file.modified)
        assertEquals("/dav/folder/sub", list[2].serverPath)
        assertTrue(list[2].collection)
    }

    @Test fun rejectsDoctypes() {
        val evil = """<?xml version="1.0"?><!DOCTYPE d [<!ENTITY x SYSTEM "file:///etc/passwd">]><d:multistatus xmlns:d="DAV:"><d:response><d:href>&x;</d:href></d:response></d:multistatus>"""
        val result = runCatching { WebDavXml.listing(evil.byteInputStream(), "https://h/").resources }
        assertTrue(result.isFailure || result.getOrNull()!!.none { it.serverPath.contains("root") })
    }

    @Test fun httpDates() {
        for (text in listOf("Sun, 06 Nov 1994 08:49:37 GMT", "Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994",
            "1994-11-06T08:49:37Z")) assertEquals(text, 784111777000L, WebDavXml.parseHttpDate(text))
        for (text in listOf("not a date", "", "Sun, 06 Nov 1994 é")) assertNull(text, WebDavXml.parseHttpDate(text))
    }
}

class HttpAuthTest {
    @Test fun rfc2617DigestExample() {
        val r = HttpAuth.digestResponse(
            "Mufasa", "Circle Of Life", "testrealm@host.com", "dcd98b7102dd2f0e8b11d0f600bfb0c093",
            "GET", "/dir/index.html", "MD5", "auth", "00000001", "0a4f113b",
        )
        assertEquals("6629fae49393a05397450978507c4ef1", r)
    }

    @Test fun rfc7616Sha256Example() {
        val r = HttpAuth.digestResponse(
            "Mufasa", "Circle of Life", "http-auth@example.org", "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v",
            "GET", "/dir/index.html", "SHA-256", "auth", "00000001", "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ",
        )
        assertEquals("753927fa0e85d155564e2e272a28d1802ca10daf4496794697cf8db5856cb6c1", r)
    }

    @Test fun hostKeyFingerprintMatchesSshKeygen() {
        // `ssh-keygen -lf` for this public key prints SHA256:xZ4Gm5wvH82m3a/7x2S6kM87CJA++M+WToLWHxmsXVo
        val blob = java.util.Base64.getDecoder().decode("AAAAC3NzaC1lZDI1NTE5AAAAINQvFjKFJbUti9ipeR4l1Q2KxJB57xxtcuqAVeTKddfV")
        Ssh.ensureCrypto()
        val key = net.schmizz.sshj.common.Buffer.PlainBuffer(blob).readPublicKey()
        assertEquals("SHA256:xZ4Gm5wvH82m3a/7x2S6kM87CJA++M+WToLWHxmsXVo", Ssh.fingerprint(key))
        assertEquals("ssh-ed25519", Ssh.algorithm(key))
    }
}

class PromptTest {
    @Test fun askBlocksUntilAnswered() {
        val id = RemotePrompts.nextId()
        val t = Thread {
            while (RemotePrompts.pending.value.none { it.id == id }) Thread.sleep(5)
            RemotePrompts.answer(id, PromptAnswer.Text("s3cret", save = false))
        }
        t.start()
        val a = RemotePrompts.ask(RemotePrompt.Secret(id, "Box", "sftp://me@h", SecretKind.PASSWORD, "me", retry = false, canSave = true))
        t.join()
        assertEquals(PromptAnswer.Text("s3cret", false), a)
        assertTrue(RemotePrompts.pending.value.isEmpty())
    }
}
