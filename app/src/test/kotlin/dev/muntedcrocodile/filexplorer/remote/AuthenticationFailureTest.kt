// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException

class AuthenticationFailureTest {
    @Test fun disconnectedOrWrappedTransportErrorsAreNotAuthenticationRejections() {
        for (cause in listOf(TransportException("closed"), ConnectionException("closed"),
            SocketException(), SocketTimeoutException(), TimeoutException())) {
            val error = UserAuthException("sign-in", Exception(cause))
            assertEquals(FsError.IO, assertThrows(FsException::class.java) { Ssh.checkAuthTransport(error, true) }.error)
        }
        val rejection = UserAuthException("rejected")
        assertEquals(FsError.IO, assertThrows(FsException::class.java) { Ssh.checkAuthTransport(rejection, false) }.error)
        Ssh.checkAuthTransport(rejection, true)
    }

    @Test fun onlyAnOfferedAndUsedPasswordSchemeCanTriggerForget() {
        val auth = HttpAuth("user", "pass", "example.org", 443)
        fun rejected(sent: String?, challenge: String): Boolean {
            val req = Request.Builder().url("https://example.org/")
                .apply { if (sent != null) header("Authorization", "$sent example") }.build()
            val response = Response.Builder().request(req).code(401).protocol(Protocol.HTTP_1_1).message("Unauthorized")
                .header("WWW-Authenticate", challenge).build()
            return auth.passwordRejected(req, response)
        }
        val basic = "Basic realm=\"dav\""
        val digest = "Digest realm=\"dav\", nonce=\"x\", qop=\"auth\""
        assertFalse(rejected(null, basic))
        assertFalse(rejected("Basic", "Bearer realm=\"dav\""))
        assertFalse(rejected("Basic", "Custom realm=\"dav\""))
        assertFalse(rejected("Basic", digest))
        assertFalse(rejected("Digest", "$digest, stale=true"))
        assertFalse(rejected("Digest", "$digest, algorithm=other"))
        assertTrue(rejected("Basic", basic))
        assertTrue(rejected("Digest", digest))
    }
}
