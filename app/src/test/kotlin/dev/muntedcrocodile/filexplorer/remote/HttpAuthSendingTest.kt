// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import okhttp3.Interceptor
import okhttp3.Protocol as HttpProtocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

/** An interceptor chain for [request] whose server is [answer]. It supports nothing else. */
internal fun httpChain(request: Request, answer: (Request) -> Response): Interceptor.Chain {
    val type = Interceptor.Chain::class.java
    return Proxy.newProxyInstance(type.classLoader, arrayOf<Class<*>>(type)) { _, method, args ->
        when (method.name) {
            "request" -> request
            "proceed" -> answer(args!![0] as Request)
            else -> throw UnsupportedOperationException(method.name)
        }
    } as Interceptor.Chain
}

internal fun httpReply(request: Request, code: Int): Response =
    Response.Builder().request(request).protocol(HttpProtocol.HTTP_1_1).code(code).message("fixture")
        .apply { if (code == 401) header("WWW-Authenticate", "Basic realm=\"dav\"") }.build()

/** When [HttpAuth] reports that the password is about to go out. */
class HttpAuthSendingTest {
    private val events = mutableListOf<String>()
    private val auth = HttpAuth("user", "pass", "example.org", 443,
        onAuthenticated = { events += "accepted" }, onSending = { events += "sending" })

    /** One request, answered with [code], or a dropped connection when it is null. */
    private fun send(code: Int?, url: String = "https://example.org/a") {
        val request = Request.Builder().url(url).build()
        val response = auth.intercept(httpChain(request) { sent ->
            events += if (sent.header("Authorization") == null) "anonymous" else "password"
            if (code == null) throw IOException("connection dropped")
            httpReply(sent, code)
        })
        if (response.code == 401) auth.learn(response.challenges())
    }

    @Test fun reportedJustBeforeEveryRequestWithThePasswordUntilOneSucceeds() {
        send(207)
        send(401)
        assertEquals(listOf("anonymous", "anonymous"), events) // nothing to report yet
        events.clear()
        send(403)
        assertThrows(IOException::class.java) { send(null) }
        send(207)
        assertEquals(listOf("sending", "password", "sending", "password", "sending", "password", "accepted"), events)
        events.clear()
        send(207)
        send(403)
        assertEquals(listOf("password", "password"), events) // already accepted
    }

    @Test fun anotherOriginGetsNeitherThePasswordNorAReport() {
        send(401)
        events.clear()
        send(207, "https://elsewhere.example/a")
        assertEquals(listOf("anonymous"), events)
    }
}
