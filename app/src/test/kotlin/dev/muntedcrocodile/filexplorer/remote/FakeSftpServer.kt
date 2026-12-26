// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionFactory
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPEngine
import net.schmizz.sshj.transport.Transport
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/**
 * An in-memory SFTP v3 server behind sshj's real client engine, so tests see the requests
 * that would cross the wire. [log] lists what changes files, in the order it was received.
 * [traffic] lists every request with the path it is about.
 */
internal class FakeSftpServer(
    val extensions: Set<String> = setOf("posix-rename@openssh.com", "fsync@openssh.com"),
    folders: Set<String> = setOf("/", "/dest"),
) {
    class Node(
        var data: ByteArray = ByteArray(0), var mode: Int = 420, var time: Long = 1_600_000_000,
        val type: FileMode.Type = FileMode.Type.REGULAR, val target: String? = null,
    ) {
        var accessed = 0L
        var uid = 1000
        var gid = 1000
    }

    class Member(val name: String, val link: Boolean = false)

    private class Handle(val path: String, val node: Node, val writes: Boolean)

    val files: MutableMap<String, Node> = ConcurrentHashMap()
    val log = CopyOnWriteArrayList<String>()
    val traffic = CopyOnWriteArrayList<String>()
    /** Folders that another client has replaced with a link to a folder with the same contents. */
    val swapped: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Sees each entry of [traffic] on the thread that sent it, before the server answers. */
    @Volatile var onRequest: (String) -> Unit = {}
    @Volatile var fsyncStatus: StatusCode = StatusCode.OK

    /** What every folder contains when listed, [batch] names to a reply. Unrelated to [files]. */
    @Volatile var members: Sequence<Member> = emptySequence()
    @Volatile var batch = 100
    /** Where every link points. Nothing exists there. */
    @Volatile var linkTarget = "missing"
    /** How many folders were ever opened for listing, and how many still are. */
    @Volatile var listings = 0
        private set
    val openListings: Int get() = scans.size
    /** How many replies carried names. */
    @Volatile var listingReplies = 0
        private set

    /** Every stat of a path and every change of its attributes, in the order it was received. */
    val requests = CopyOnWriteArrayList<String>()
    /** Runs after each lstat has read its answer. */
    @Volatile var afterLstat: (String) -> Unit = {}
    /** Answers an lsetstat of these attribute flags, or null to carry it out. */
    @Volatile var lsetstatRefusal: (Int) -> StatusCode? = { null }
    /** Whether attributes include the permissions, and with them the file type. */
    @Volatile var reportsType = true

    private fun folder() = Node(mode = 493, type = FileMode.Type.DIRECTORY)
    val folders: MutableMap<String, Node> = ConcurrentHashMap<String, Node>().apply { folders.forEach { put(it, folder()) } }
    private val scans = ConcurrentHashMap<String, Iterator<List<Member>>>()
    private val handles = ConcurrentHashMap<String, Handle>()
    private var opened = 0

    /** [log] with each random name replaced by a star. */
    fun events() = log.map { it.replace(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"), "*") }

    fun client(): SSHClient {
        Ssh.ensureCrypto()
        val wire = Wire()
        val channel = fake<Session.Subsystem> {
            when (it) {
                "getInputStream" -> wire.replies
                "getOutputStream" -> wire
                "getRemoteCharset" -> Charsets.UTF_8
                "isOpen" -> wire.open
                "close" -> wire.close()
                else -> error("Unexpected channel call $it")
            }
        }
        val session = fake<Session> {
            when (it) {
                "getLoggerFactory" -> LoggerFactory.DEFAULT
                "startSubsystem" -> channel
                "close" -> wire.close()
                else -> error("Unexpected session call $it")
            }
        }
        val transport = fake<Transport> {
            if (it == "getServerVersion") "SSH-2.0-OpenSSH_fake" else error("Unexpected transport call $it")
        }
        val sessions = object : SessionFactory {
            override fun startSession(): Session = session
            override fun getRemoteSocketAddress(): InetSocketAddress? = null
        }
        return object : SSHClient(Ssh.config()) {
            override fun newSFTPClient(): SFTPClient = SFTPClient(SFTPEngine(sessions).init())
            override fun isConnected(): Boolean = wire.open
            override fun isAuthenticated(): Boolean = true
            override fun getTransport(): Transport = transport
            override fun disconnect() = wire.close()
        }
    }

    private inline fun <reified T : Any> fake(crossinline answer: (String) -> Any?): T {
        val type = T::class.java
        val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf<Class<*>>(type)) { self, method, args ->
            when (method.name) {
                "equals" -> self === args[0]
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "fake ${type.simpleName}"
                // A void method must return null. The answer may be another fake, so compare identities.
                else -> answer(method.name).takeUnless { it === Unit }
            }
        }
        return type.cast(proxy)!!
    }

    private class Replies : InputStream() {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private var current = ByteArray(0)
        private var at = 0

        /** An empty array marks the end of the stream. */
        fun send(bytes: ByteArray) = queue.put(bytes)

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at == current.size) {
                current = try { queue.take() } catch (_: InterruptedException) { throw InterruptedIOException() }
                at = 0
                if (current.isEmpty()) {
                    queue.put(current)
                    return -1
                }
            }
            val n = minOf(len, current.size - at)
            System.arraycopy(current, at, b, off, n)
            at += n
            return n
        }
    }

    /** sshj flushes once per length-prefixed request. */
    private inner class Wire : OutputStream() {
        val replies = Replies()
        @Volatile var open = true
        private val pending = ByteArrayOutputStream()

        override fun write(b: Int) = pending.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = pending.write(b, off, len)
        override fun flush() {
            if (!open) throw IOException("Connection closed")
            val request = pending.toByteArray()
            pending.reset()
            val reply = answer(Buffer.PlainBuffer(request.copyOfRange(4, request.size)))
            replies.send(ByteBuffer.allocate(4).putInt(reply.size).array() + reply)
        }
        override fun close() {
            open = false
            replies.send(ByteArray(0))
        }
    }

    private fun packet(type: PacketType): Buffer.PlainBuffer = Buffer.PlainBuffer().putByte(type.toByte())

    fun link(target: String) = Node(mode = 511, type = FileMode.Type.SYMLINK, target = target)

    private fun attributes(node: Node): ByteArray {
        val attributes = FileAttributes.Builder().withAtimeMtime(node.accessed, node.time).withUIDGID(node.uid, node.gid)
        if (reportsType) attributes.withType(node.type).withPermissions(node.mode)
        if (node.type == FileMode.Type.REGULAR) attributes.withSize(node.data.size.toLong())
        return attributes.build().toBytes()
    }

    /** What a request that follows links finds at [path]. */
    private fun followed(path: String): Node? {
        val node = files[path] ?: folders[path]
        return if (node?.target != null) files[node.target] else node
    }

    private fun memberAttributes(type: FileMode.Type) = FileAttributes.Builder().withType(type).withPermissions(420)
        .withSize(1L).withAtimeMtime(0L, 1_600_000_000L).build().toBytes()
    private val fileAttributes = memberAttributes(FileMode.Type.REGULAR)
    private val linkAttributes = memberAttributes(FileMode.Type.SYMLINK)

    private fun change(node: Node, request: Buffer.PlainBuffer) {
        val fields = request.readUInt32AsInt()
        if (fields and 1 != 0) node.data = node.data.copyOf(request.readUInt64().toInt())
        if (fields and 2 != 0) { node.uid = request.readUInt32AsInt(); node.gid = request.readUInt32AsInt() }
        if (fields and 4 != 0) node.mode = request.readUInt32AsInt() and 0xfff
        if (fields and 8 != 0) { node.accessed = request.readUInt32(); node.time = request.readUInt32() }
    }

    private fun answer(request: Buffer.PlainBuffer): ByteArray {
        val type = PacketType.fromByte(request.readByte())
        if (type == PacketType.INIT) {
            val version = packet(PacketType.VERSION).putUInt32(3L)
            for (name in extensions) version.putString(name).putString("1")
            return version.compactData
        }
        val id = request.readUInt32()
        val subject = Buffer.PlainBuffer(request.compactData).run {
            val name = readString()
            val writes = type == PacketType.OPEN && readUInt32AsInt() and 0x02 != 0
            (if (writes) "WRITABLE-OPEN" else type.name) + " " + (handles[name]?.path ?: name)
        }
        traffic.add(subject)
        onRequest(subject)
        fun status(code: StatusCode): ByteArray =
            packet(PacketType.STATUS).putUInt32(id).putUInt32(code.code.toLong()).putString(code.name).putString("").compactData
        fun stat(node: Node): ByteArray = packet(PacketType.ATTRS).putUInt32(id).putRawBytes(attributes(node)).compactData
        fun rename(from: String, to: String, overwrite: Boolean): ByteArray {
            if (!overwrite && to in files) return status(StatusCode.FAILURE)
            files[to] = files.remove(from) ?: return status(StatusCode.NO_SUCH_FILE)
            log.add("rename $from $to")
            return status(StatusCode.OK)
        }
        when (type) {
            PacketType.OPEN -> {
                val path = request.readString()
                val flags = request.readUInt32AsInt()
                if (path in folders) return status(StatusCode.FAILURE)
                if (path in files && flags and 0x20 != 0) return status(StatusCode.FAILURE)
                if (path !in files && flags and 0x08 == 0) return status(StatusCode.NO_SUCH_FILE)
                val handle = Handle(path, files.getOrPut(path) { Node() }, flags and 0x02 != 0)
                val name = "handle-${++opened}"
                handles[name] = handle
                if (handle.writes) log.add("open $path")
                return packet(PacketType.HANDLE).putUInt32(id).putString(name).compactData
            }
            PacketType.CLOSE -> {
                val name = request.readString()
                if (scans.remove(name) != null) return status(StatusCode.OK)
                val handle = handles.remove(name) ?: return status(StatusCode.FAILURE)
                if (handle.writes) log.add("close ${handle.path}")
                return status(StatusCode.OK)
            }
            PacketType.OPENDIR -> {
                if (request.readString() !in folders) return status(StatusCode.NO_SUCH_FILE)
                val name = "listing-${++listings}"
                scans[name] = members.chunked(batch).iterator()
                return packet(PacketType.HANDLE).putUInt32(id).putString(name).compactData
            }
            PacketType.READDIR -> {
                val scan = scans[request.readString()] ?: return status(StatusCode.FAILURE)
                if (!scan.hasNext()) return status(StatusCode.EOF)
                val found = scan.next()
                listingReplies++
                val reply = packet(PacketType.NAME).putUInt32(id).putUInt32(found.size.toLong())
                for (member in found) reply.putString(member.name).putString("")
                    .putRawBytes(if (member.link) linkAttributes else fileAttributes)
                return reply.compactData
            }
            PacketType.READLINK -> return packet(PacketType.NAME).putUInt32(id).putUInt32(1L)
                .putString(linkTarget).putString("").putRawBytes(linkAttributes).compactData
            PacketType.FSTAT -> return stat((handles[request.readString()] ?: return status(StatusCode.FAILURE)).node)
            PacketType.FSETSTAT -> {
                change((handles[request.readString()] ?: return status(StatusCode.FAILURE)).node, request)
                return status(StatusCode.OK)
            }
            PacketType.READ -> {
                val data = (handles[request.readString()] ?: return status(StatusCode.FAILURE)).node.data
                val from = request.readUInt64()
                if (from >= data.size) return status(StatusCode.EOF)
                val to = minOf(data.size.toLong(), from + request.readUInt32())
                return packet(PacketType.DATA).putUInt32(id).putString(data.copyOfRange(from.toInt(), to.toInt())).compactData
            }
            PacketType.WRITE -> {
                val handle = handles[request.readString()] ?: return status(StatusCode.FAILURE)
                val at = request.readUInt64().toInt()
                val bytes = request.readStringAsBytes()
                val node = handle.node
                if (node.data.size < at + bytes.size) node.data = node.data.copyOf(at + bytes.size)
                bytes.copyInto(node.data, at)
                log.add("write ${handle.path}")
                return status(StatusCode.OK)
            }
            PacketType.LSTAT -> {
                val path = request.readString()
                requests.add("lstat $path")
                if (path in swapped) return packet(PacketType.ATTRS).putUInt32(id).putRawBytes(linkAttributes).compactData
                val reply = (files[path] ?: folders[path])?.let { stat(it) } ?: status(StatusCode.NO_SUCH_FILE)
                afterLstat(path)
                return reply
            }
            PacketType.STAT -> {
                val path = request.readString()
                requests.add("stat $path")
                return stat(followed(path) ?: return status(StatusCode.NO_SUCH_FILE))
            }
            PacketType.MKDIR -> {
                val path = request.readString()
                if (path in files || folders.putIfAbsent(path, folder()) != null) return status(StatusCode.FAILURE)
                log.add("mkdir $path")
                return status(StatusCode.OK)
            }
            PacketType.SETSTAT -> {
                val path = request.readString()
                requests.add("setstat $path")
                change(followed(path) ?: return status(StatusCode.NO_SUCH_FILE), request)
                return status(StatusCode.OK)
            }
            PacketType.REMOVE -> {
                val path = request.readString()
                files.remove(path) ?: return status(StatusCode.NO_SUCH_FILE)
                log.add("remove $path")
                return status(StatusCode.OK)
            }
            PacketType.RMDIR -> {
                val path = request.readString()
                if (path !in folders) return status(StatusCode.NO_SUCH_FILE)
                if (members.any { it.name != "." && it.name != ".." }) return status(StatusCode.FAILURE)
                log.add("rmdir $path")
                return status(StatusCode.OK)
            }
            PacketType.RENAME -> return rename(request.readString(), request.readString(), overwrite = false)
            PacketType.EXTENDED -> {
                val name = request.readString()
                if (name !in extensions) return status(StatusCode.OP_UNSUPPORTED)
                if (name == "posix-rename@openssh.com")
                    return rename(request.readString(), request.readString(), overwrite = true)
                if (name == "lsetstat@openssh.com") {
                    val path = request.readString()
                    requests.add("lsetstat $path")
                    val start = request.rpos()
                    val fields = request.readUInt32AsInt()
                    request.rpos(start)
                    lsetstatRefusal(fields)?.let { return status(it) }
                    val node = files[path] ?: folders[path] ?: return status(StatusCode.NO_SUCH_FILE)
                    // Linux cannot change the mode of a link, and OpenSSH reports that as a plain failure.
                    if (fields and 4 != 0 && node.target != null) return status(StatusCode.FAILURE)
                    change(node, request)
                    return status(StatusCode.OK)
                }
                val handle = handles[request.readString()] ?: return status(StatusCode.NO_SUCH_FILE)
                log.add("fsync ${handle.path}")
                return status(fsyncStatus)
            }
            else -> return status(StatusCode.OP_UNSUPPORTED)
        }
    }
}
