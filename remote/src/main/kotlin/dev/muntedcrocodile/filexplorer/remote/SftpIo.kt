package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.sftp.*
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.slf4j.helpers.NOPLogger
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException

/** Safe typed stream failure. No library exception/cause (which can include remote text). */
class SftpIoException(val failure: Failure) : IOException(failure.message)
internal fun reject(code: FailureCode, message: String): Nothing = throw SftpIoException(Failure(code, message))
internal fun unsupported(message: String): Nothing = reject(FailureCode.UNSUPPORTED, message)
internal fun checkBounds(buffer: ByteArray, offset: Int, length: Int) {
    require(offset >= 0 && length >= 0 && offset <= buffer.size - length) { "Invalid buffer range" }
}
internal fun safeFailure(error: Exception, mutation: Boolean): Failure = when (error) {
    is SftpIoException -> error.failure
    is SFTPException -> when (error.statusCode) {
        Response.StatusCode.NO_SUCH_FILE -> Failure(FailureCode.NOT_FOUND, "SFTP object not found")
        Response.StatusCode.PERMISSION_DENIED -> Failure(FailureCode.DENIED, "SFTP access denied")
        Response.StatusCode.OP_UNSUPPORTED -> Failure(FailureCode.UNSUPPORTED, "SFTP operation unsupported")
        Response.StatusCode.FILE_ALREADY_EXISTS -> Failure(FailureCode.CONFLICT, "SFTP destination exists")
        else -> Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.IO, "SFTP request failed")
    }
    is IllegalArgumentException -> Failure(FailureCode.INVALID_INPUT, "Invalid SFTP argument")
    else -> Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.DISCONNECTED, "SFTP connection failed")
}
internal suspend fun <T> outcome(location: Location?, mutation: Boolean = false, action: suspend () -> T): Outcome<T> = try {
    currentCoroutineContext().ensureActive()
    Outcome.Success(action())
} catch (e: CancellationException) { throw e
} catch (e: Exception) { Outcome.Failed(safeFailure(e, mutation).copy(location = location)) }

/** Close socket immediately on cancellation, including while connecting/authenticating.
 * If cancellation wins resource delivery, release that resource too. */
internal suspend fun <T> blocking(cancel: () -> Unit, action: () -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { runCatching(cancel) }
    Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
        if (!continuation.isActive) return@Runnable
        try {
            continuation.resume(action()) { _, lost, _ -> (lost as? AutoCloseable)?.let { runCatching { it.close() } } }
        } catch (e: Exception) { continuation.resumeWithException(e) }
    })
}

internal class SftpConnection private constructor(private val profile: SftpProfile, private val released: (SftpConnection) -> Unit,
                                                private val requiredWitness:SftpNamespaceOwner.Required?) : AutoCloseable {
    constructor(profile:SftpProfile,released:(SftpConnection)->Unit):this(profile,released,null)
    companion object {
        internal fun witnessed(profile:SftpProfile,released:(SftpConnection)->Unit,required:SftpNamespaceOwner.Required)=SftpConnection(profile,released,required)
    }
    private val socket:Socket = if(requiredWitness==null) Socket() else requiredWitness.newSocket()
    @Volatile private var optInClose:String?=null
    private val closed = AtomicBoolean()
    val isClosed: Boolean get() = closed.get()
    private val trustRejected = AtomicBoolean()
    private val ssh: SSHClient
    lateinit var sftp: SFTPClient
        private set
    init {
        requiredWitness?.attach(this,socket as OwnedSshSocket)
        // This SSHJ config disables BC registration, using the platform JCA selection.
        // It does NOT remove/replace any process security provider.
        val config = DefaultSecurityProviderConfig()
        config.loggerFactory = object : LoggerFactory {
            override fun getLogger(name: String) = NOPLogger.NOP_LOGGER
            override fun getLogger(clazz: Class<*>) = NOPLogger.NOP_LOGGER
        }
        config.keyExchangeFactories = config.keyExchangeFactories.filter {
            it.name in setOf("curve25519-sha256", "ecdh-sha2-nistp256", "kex-strict-c-v00@openssh.com", "ext-info-c")
        }
        config.cipherFactories = config.cipherFactories.filter {
            it.name in setOf("aes128-ctr", "aes256-ctr", "aes128-gcm@openssh.com", "aes256-gcm@openssh.com")
        }
        config.macFactories = config.macFactories.filter {
            it.name in setOf("hmac-sha2-256-etm@openssh.com", "hmac-sha2-512-etm@openssh.com", "hmac-sha2-256", "hmac-sha2-512")
        }
        config.keyAlgorithms = config.keyAlgorithms.filter {
            it.name in setOf("ssh-ed25519", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "rsa-sha2-256", "rsa-sha2-512")
        }
        ssh = SSHClient(config)
        ssh.connectTimeout = profile.timeoutMillis
        ssh.timeout = profile.timeoutMillis
        ssh.socketFactory = object : SocketFactory() {
            override fun createSocket() = socket
            override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
        }
        ssh.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                val valid = hostname == profile.endpoint.host && port == profile.endpoint.port &&
                    profile.hostKeys.any { MessageDigest.isEqual(it.wire, Buffer.PlainBuffer().putPublicKey(key).compactData) }
                if (!valid) trustRejected.set(true)
                return valid
            }
            override fun findExistingAlgorithms(hostname: String, port: Int) = profile.hostKeys.map { it.algorithm }
        })
    }
    fun connect() {
        requiredWitness?.beforeConnect(this)
        try { ssh.connect(profile.endpoint.host, profile.endpoint.port) }
        catch (_: Exception) {
            if (trustRejected.get()) reject(FailureCode.DENIED, "SFTP host key not approved")
            reject(FailureCode.DISCONNECTED, "SFTP connection or secure negotiation failed")
        }
        requiredWitness?.beforeConnect(this)
        try {
            profile.credentials.acquire().use { credential ->
                when (credential) {
                    is SftpCredential.Password -> ssh.auth(profile.username,
                        net.schmizz.sshj.userauth.method.AuthPassword(object : net.schmizz.sshj.userauth.password.PasswordFinder {
                            override fun reqPassword(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = credential.chars.copyOf()
                            override fun shouldRetry(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = false
                        }))
                    is SftpCredential.PrivateKey -> {
                        val pass = credential.passphrase
                        val finder = if (pass == null) null else object : net.schmizz.sshj.userauth.password.PasswordFinder {
                            override fun reqPassword(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = pass.copyOf()
                            override fun shouldRetry(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = false
                        }
                        val keys = ssh.loadKeys(credential.pem.toString(Charsets.UTF_8), null, finder)
                        ssh.authPublickey(profile.username, keys)
                    }
                }
            }
        } catch (_: Exception) { reject(FailureCode.DENIED, "SFTP authentication or private key unlock failed") }
        if(requiredWitness==null) {
            sftp = ssh.newSFTPClient()
            sftp.sftpEngine.timeoutMs = profile.timeoutMillis
            if (sftp.sftpEngine.operativeProtocolVersion != 3) unsupported("Only negotiated SFTP v3 is supported")
        } else {
            sftp=requiredWitness.start(ssh,this,profile.timeoutMillis)
        }
    }
    suspend fun <T> io(mutation: Boolean = false, action: () -> T): T = try {
        blocking({ close() }) { check(!closed.get()); action() }
    } catch (e: CancellationException) { throw e
    } catch (e: Exception) {
        if(requiredWitness!=null&&(socket as OwnedSshSocket).outputRevoked())requiredWitness.lost()
        throw SftpIoException(safeFailure(e, mutation))
    }
    override fun close() {
        if(requiredWitness!=null){
            if(!closed.compareAndSet(false,true)) {
                if(optInClose=="DONE")return
                reject(FailureCode.AMBIGUOUS_OUTCOME,"Witnessed SFTP close remains held; no retry")
            }
            optInClose="IN_PROGRESS"
            try {
                check(requiredWitness.close(this))
                optInClose="DONE";released(this)
            } catch(_:Exception) {
                optInClose="FAILED"
                reject(FailureCode.AMBIGUOUS_OUTCOME,"Witnessed SFTP close remains held; no retry")
            } finally {
                // Revocation preceded raw close; no library cleanup if that close failed.
                if((socket as OwnedSshSocket).rawCloseConfirmed())runCatching{ssh.close()}
            }
            return
        }
        if (closed.compareAndSet(false, true)) {
            try { socket.close() } finally {
                // Socket closure invalidates every server handle, even if CLOSE cannot be sent.
                runCatching { ssh.close() }
                released(this)
            }
        }
    }
}
