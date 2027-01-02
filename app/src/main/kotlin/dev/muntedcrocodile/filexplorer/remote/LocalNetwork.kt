// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.coroutines.CoroutineContext

/** Android keeps this connection from a server on the local network. If not [certain], the server may also be off. */
internal class LocalNetworkBlocked(cause: IOException?, val certain: Boolean = true) : ConnectException("Local network access is not allowed") {
    init { if (cause != null) initCause(cause) }
}

/** Pauses a job until the user allows access. There is nothing to confirm, so the queue adds nothing to its saved state. */
internal class LocalNetworkPause(prompt: String, val certain: Boolean = true, /** What is missing, without a way on. */ val reason: String = "") : InvalidCheckpoint(prompt)

/** Every connection to a server starts here, so the check sees the address that is really used. */
internal open class LocalNetworkSocket : Socket() {
    override fun connect(endpoint: SocketAddress?, timeout: Int) {
        val address = (endpoint as? InetSocketAddress)?.address
        if (address == null || !LocalNetwork.missing()) return super.connect(endpoint, timeout)
        if (LocalNetwork.reach(address) == LocalNetwork.Reach.LOCAL) throw LocalNetworkBlocked(null)
        try {
            super.connect(endpoint, timeout)
        } catch (e: IOException) {
            throw LocalNetwork.failure(address, e)
        }
    }
}

/** For OkHttp, which connects the sockets itself. */
internal object LocalNetworkSockets : SocketFactory() {
    override fun createSocket(): Socket = LocalNetworkSocket()
    override fun createSocket(host: String, port: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = unsupported()
    private fun unsupported(): Nothing = throw UnsupportedOperationException("Only unconnected sockets")
}

/**
 * Since Android 17 an app that targets it needs the user's permission to connect to the local
 * network. Only something the user has just tapped may ask. Everything else, such as restored tabs
 * and thumbnails, fails with a message. A job pauses at the blocked connection, before its request
 * is sent, and goes on from there after Resume.
 */
internal object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    private const val ANDROID_17 = 37

    /**
     * [LOCAL] is on the network that Android uses by default, so it needs the permission. [PERHAPS]
     * may be local too, or may be reached through a VPN or mobile data, which Android's
     * documentation excludes. Try it and explain a failure.
     */
    enum class Reach { LOCAL, PERHAPS, ELSEWHERE }

    /** What the user has to answer. [answer] is true once access is allowed. */
    class Question(val server: String) { val answer = CompletableFuture<Boolean>() }

    /** Whether Android restricts this app now. The permission can be revoked at any time. */
    @Volatile var missing: () -> Boolean = { false }
    /**
     * The addresses, with their prefix lengths, of the network that Android uses by default now. Empty
     * if that is not a Wi-Fi or Ethernet network, or not known.
     */
    @Volatile var defaultNetwork: () -> List<Pair<InetAddress, Int>> = { emptyList() }
    /** Whether any network of the phone has this address in its range. */
    @Volatile var nearby: (InetAddress) -> Boolean = { directlyConnected(it) }

    /** How many [LocalNetworkPromptHost]s can show a question. */
    val hosts = AtomicInteger()
    private val _question = MutableStateFlow<Question?>(null)
    val question: StateFlow<Question?> = _question
    /** Who may ask here, or null for nobody. */
    private val asks = ThreadLocal<Asking>()
    private enum class Asking { ALWAYS, IF_CERTAIN, LATER }

    fun start(context: Context) {
        val app = context.applicationContext
        missing = {
            needed(Build.VERSION.SDK_INT, app.applicationInfo.targetSdkVersion) {
                app.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
            }
        }
        val connections = app.getSystemService(ConnectivityManager::class.java)
        defaultNetwork = {
            runCatching {
                val network = connections.activeNetwork
                val kind = connections.getNetworkCapabilities(network)
                val local = kind != null && !kind.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (kind.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || kind.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                if (!local) null else connections.getLinkProperties(network)?.linkAddresses?.map { it.address to it.prefixLength }
            }.getOrNull().orEmpty()
        }
    }

    fun needed(device: Int, target: Int, granted: () -> Boolean): Boolean =
        device >= ANDROID_17 && target >= ANDROID_17 && !granted()

    /**
     * For places where nothing on the screen can ask, or only for an address that is certainly local.
     * [maybe] is what happened, when the missing permission is only one possible reason for it.
     */
    fun refusedText(host: String, maybe: String? = null) = reason(host, maybe) + " " +
        "To allow it, open the server from Connections, or open Android's settings for FileXplorer, " +
        "choose Permissions and allow Nearby devices."

    /** Resume asks only for an address that is certainly local, like Retry. [mayResume] looks for this text. */
    fun pausedText(host: String, maybe: String? = null) = "Paused. " + reason(host, maybe) + " " +
        if (maybe == null) "Choose Resume to allow it and go on." else "Open the server from Connections to allow it, then choose Resume."

    /** [e] as a tab shows it, beside its Retry button. */
    fun inTab(e: FsException): FsException {
        val pause = (e.cause as? LocalNetworkPause)?.takeIf { it.certain } ?: return e
        return FsException(e.error, pause.reason + " Choose Retry to allow it.", pause)
    }

    private fun inConnections(e: FsException): FsException {
        val pause = e.cause as? LocalNetworkPause ?: return e
        return FsException(e.error, pause.reason + " Open or test the connection again to allow it.", pause)
    }

    private fun reason(host: String, maybe: String?) =
        if (maybe == null) "FileXplorer could not reach $host. It is not allowed to connect to devices on your local network."
        else "$maybe FileXplorer may also need your permission: it is not allowed to connect to devices on your local network."

    fun reach(address: InetAddress): Reach {
        if (address.isLoopbackAddress || address.isAnyLocalAddress) return Reach.ELSEWHERE
        val bytes = address.address
        val first = bytes[0].toInt() and 0xff
        val listed = if (address is Inet4Address) {
            address.isSiteLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress || (first == 100 && (bytes[1].toInt() and 0xc0) == 64) // 100.64.0.0/10
        } else {
            address.isLinkLocalAddress || address.isMulticastAddress || (first and 0xfe) == 0xfc // fc00::/7. Android lists only directly connected IPv6 networks, so this is a guess.
        }
        // Android's IPv4 ranges are fixed, so a network with public addresses is not local.
        if (address is Inet4Address && !listed) return Reach.ELSEWHERE
        if (defaultNetwork().any { (own, bits) -> samePrefix(address, own, bits) }) return Reach.LOCAL
        return if (listed || nearby(address)) Reach.PERHAPS else Reach.ELSEWHERE
    }

    /** On the same network as a Wi-Fi or Ethernet interface. A VPN is a point-to-point interface. */
    private fun directlyConnected(address: InetAddress): Boolean = interfaces()
        .filter { !it.isPointToPoint && it.supportsMulticast() }
        .flatMap { it.interfaceAddresses }
        .any { samePrefix(address, it.address, it.networkPrefixLength.toInt()) }

    private fun interfaces(): List<NetworkInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }.toList()
    }.getOrDefault(emptyList())

    fun samePrefix(a: InetAddress, b: InetAddress, bits: Int): Boolean {
        val x = a.address
        val y = b.address
        if (x.size != y.size || bits !in 1..x.size * 8) return false
        return (0 until bits).all { i ->
            val differs = x[i / 8].toInt() xor y[i / 8].toInt()
            ((differs shr (7 - i % 8)) and 1) == 0
        }
    }

    /** [e], or the block as its likely reason. Android documents a timeout, EPERM and ECONNABORTED. */
    fun failure(address: InetAddress, e: IOException): IOException {
        val typical = e is SocketTimeoutException || causes(e).any {
            val text = it.message.orEmpty()
            "EPERM" in text || "ECONNABORTED" in text
        }
        if (!typical || !missing()) return e
        return when (reach(address)) {
            Reach.LOCAL -> LocalNetworkBlocked(e)
            Reach.PERHAPS -> LocalNetworkBlocked(e, certain = false)
            Reach.ELSEWHERE -> e
        }
    }

    private fun causes(e: Throwable): Sequence<Throwable> = generateSequence(e) { it.cause }.take(16)

    /** The message for [e] when the block caused it, or null. Its cause makes a job pause. */
    fun blocked(conn: Connection, e: FsException): FsException? {
        if (e.cause is LocalNetworkPause) return e // explained already
        // A certificate error, for example, came from an address that could be reached.
        if (e.error != FsError.DISCONNECTED) return null
        // Android needs the permission to find a .local name as well.
        val unresolved = isLocalName(conn.host) && missing()
        // OkHttp attaches the failures of further addresses as suppressed.
        val found = causes(e).flatMap { t -> sequenceOf(t) + t.suppressedExceptions.asSequence().flatMap { causes(it) } }
            .filter { it is LocalNetworkBlocked || (unresolved && it is UnknownHostException) }.toList()
        if (found.isEmpty()) return null
        // One address may be blocked for certain while another failed for its own reason.
        val maybe = if (found.all { it !is LocalNetworkBlocked || it.certain }) null else e.userMessage
        val pause = LocalNetworkPause(pausedText(conn.host, maybe), certain = maybe == null, reason(conn.host, maybe))
        pause.initCause(e)
        return FsException(FsError.DISCONNECTED, refusedText(conn.host, maybe), pause)
    }

    /**
     * [e] as a pause if the missing permission is a reason for it, however deep a backend has put it,
     * or null. The pause keeps the message of [e], which can name files.
     */
    fun pausing(e: FsException): FsException? {
        if (e.cause is LocalNetworkPause) return e
        val pause = causes(e).flatMap { t -> sequenceOf(t) + t.suppressedExceptions.asSequence().flatMap { causes(it) } }
            .firstNotNullOfOrNull { it as? LocalNetworkPause } ?: return null
        val named = LocalNetworkPause("${pause.prompt} ${e.userMessage.trimEnd('.')}.", pause.certain, pause.reason)
        return FsException(FsError.DISCONNECTED, e.userMessage, named).apply { addSuppressed(e) }
    }

    enum class Reply { ALLOWED, REFUSED, SILENT, INTERRUPTED }

    /**
     * What Android's answer means. An empty [result] is a request that was interrupted. Whether a
     * reason should be shown ([before] and [after] the request) tells a refusal from no question at all:
     * a refusal changes it from false to true, and the last one back to false.
     */
    fun reply(result: Map<String, Boolean>, before: Boolean, after: Boolean): Reply = when {
        result[PERMISSION] == true -> Reply.ALLOWED
        result.isEmpty() -> Reply.INTERRUPTED
        before || after -> Reply.REFUSED
        else -> Reply.SILENT
    }

    /** Runs [block] for a user who tapped something and is waiting: only here, in [tapped] and in [mayResume] may Android's question appear. */
    fun <T> asking(block: () -> T): T {
        val before = asks.get()
        asks.set(Asking.ALWAYS)
        try { return block() } catch (e: FsException) { throw inConnections(e) } finally { asks.set(before) }
    }

    /** For the listing of a tab whose bookmark or Retry the user has just tapped. Asks only if the server is certainly local. */
    fun tapped(): CoroutineContext = asks.asContextElement(Asking.IF_CERTAIN)

    /**
     * Asks right after the user tapped Resume, if the job's saved [text] says that it waits for the
     * permission for one of its [servers]. False if the user refused or is looking at another
     * question. The job then stays paused.
     */
    suspend fun mayResume(text: String?, servers: List<Connection>): Boolean = withContext(Dispatchers.IO) {
        val server = servers.firstOrNull { reason(it.host, null) in text.orEmpty() }
        server == null || !missing() || hosts.get() == 0 || ask(server.host)
    }

    private fun isLocalName(host: String) = host.trimEnd('.').endsWith(".local", ignoreCase = true)

    /** Runs [connect]. If the block stops it, asks where that is allowed and tries once more. */
    fun <T> connecting(conn: Connection, connect: () -> T): T = try {
        askingLater(connect)
    } catch (e: FsException) {
        val blocked = blocked(conn, e) ?: throw e
        if (!asked(conn, blocked)) throw blocked
        askingLater(connect)
    }

    /**
     * For steps of a connection that [connecting] itself asks for. Nothing waits in here either,
     * because other sign-ins to the server may wait for this one.
     */
    private fun <T> askingLater(block: () -> T): T {
        val before = asks.get()
        asks.set(Asking.LATER)
        try { return block() } finally { asks.set(before) }
    }

    /** Asks for [blocked], where that is allowed. True if the user allowed access. */
    private fun asked(conn: Connection, blocked: FsException): Boolean {
        val certain = (blocked.cause as? LocalNetworkPause)?.certain == true
        val may = when (asks.get()) { null, Asking.LATER -> false; Asking.ALWAYS -> true; Asking.IF_CERTAIN -> certain }
        return may && ask(conn.host)
    }

    /** Asks for [blocked], or lets the job wait for Resume. True if the same request may be sent now. */
    fun waited(conn: Connection, blocked: FsException): Boolean {
        val pause = blocked.cause as? LocalNetworkPause ?: return false
        if (asks.get() == Asking.LATER) return false
        return asked(conn, blocked) || RemoteCancellation.current?.waitedFor(pause) == true
    }

    /** Blocks until the user answers. One question at a time. A second connection gets the message. */
    private fun ask(host: String): Boolean {
        val question = Question(host)
        if (hosts.get() == 0 || !_question.compareAndSet(null, question)) return false
        val cancellation = RemoteCancellation.current
        val hook = cancellation?.onCancel { question.answer.complete(false) }
        val allowed = try {
            question.answer.get(10, TimeUnit.MINUTES)
        } catch (_: TimeoutException) {
            false
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } finally {
            hook?.close()
            _question.value = null
        }
        cancellation?.check()
        return allowed
    }
}

/** One sign-in across the question: a password typed before it is not asked for again after it. */
internal class OneAttempt(private val login: RemoteCredentials) : RemoteCredentials by login {
    private var typed: String? = null

    override fun forAttempt(): RemoteCredentials = this

    override fun secret(c: Connection, kind: SecretKind, retry: Boolean): String =
        if (kind != SecretKind.PASSWORD) login.secret(c, kind, retry)
        else typed?.takeUnless { retry } ?: login.secret(c, kind, retry).also { typed = it }
}
