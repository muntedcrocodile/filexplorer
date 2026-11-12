package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.sftp.*
import java.util.concurrent.TimeUnit

/** AFTER SSHJ frame allocation: bound our strings/DATA before local allocation/copy.
 * Not a transport heap cap (PacketReader accepts up to 1 GiB); see allocation audit. */
internal class SftpObservedHandle(private val connection: SftpConnection, private val budget: ObservedRemoteBudget) {
    private val engine = connection.sftp.sftpEngine
    private var handle: ByteArray? = null
    private fun request(type: PacketType, data: (Request) -> Unit): Response {
        val req = engine.newRequest(type); data(req)
        return engine.request(req).retrieve(engine.timeoutMs.toLong(), TimeUnit.MILLISECONDS)
    }
    suspend fun open(path: String, flags: Int) = connection.io(true) {
        budget.metadata()
        val r = request(PacketType.OPEN) { it.putString(path).putUInt32(flags.toLong()).putUInt32(4).putUInt32(384) }
        r.ensurePacketTypeIs(PacketType.HANDLE); handle = boundedBytes(r, 4096, false)
        if (r.available() != 0) unsupported("Unexpected SFTP handle payload")

    }
    suspend fun stat(): FileAttributes = connection.io(false) {
        budget.metadata()
        return@io attributes(request(PacketType.FSTAT) { it.putString(handle ?: error("No handle")) }.ensurePacketTypeIs(PacketType.ATTRS))

    }
    suspend fun lstat(path: String): FileAttributes = connection.io(false) {
        budget.metadata(); return@io attributes(request(PacketType.LSTAT) { it.putString(path) }.ensurePacketTypeIs(PacketType.ATTRS))

    }
    suspend fun names(path: String, max: Int): Set<String> = connection.io(false) {
        budget.metadata()
        val h = boundedBytes(request(PacketType.OPENDIR) { it.putString(path) }.ensurePacketTypeIs(PacketType.HANDLE), 4096, false)
        val names = HashSet<String>()
        try {
            while (true) {
                budget.metadata()
                val r = request(PacketType.READDIR) { it.putString(h) }
                if (r.type == PacketType.STATUS) { r.ensureStatusIs(Response.StatusCode.EOF); break }
                r.ensurePacketTypeIs(PacketType.NAME)
                val count = r.readUInt32(); if (count !in 1..1024) unsupported("SFTP directory batch count exceeds bound")
                repeat(count.toInt()) {
                    val bytes = boundedBytes(r, 4096, false)
                    val name = try { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                        catch (_: Exception) { unsupported("SFTP name is not reversible UTF8") }
                    boundedBytes(r, 16384)
                    attributes(r, false)
                    if (name !in setOf(".", "..")) {
                        if (name.contains('/') || name.contains('\u0000') || !names.add(name) || names.size > max) unsupported("SFTP name scan incomplete/duplicate/over budget")
                    }
                }
                if (r.available() != 0) unsupported("Unexpected SFTP name trailer")
            }
        } finally { request(PacketType.CLOSE) { it.putString(h) }.ensureStatusPacketIsOK() }
        names

    }
    suspend fun truncate() = connection.io(true) {
        budget.metadata()
        request(PacketType.FSETSTAT) { it.putString(handle ?: error("No handle")).putUInt32(1).putUInt64(0) }.ensureStatusPacketIsOK()

    }
    suspend fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = connection.io(false) {
        val count = budget.readRequest(minOf(length, 32768))
        val r = request(PacketType.READ) { it.putString(handle ?: error("No handle")).putUInt64(position).putUInt32(count.toLong()) }
        if (r.type == PacketType.STATUS) { r.ensureStatusIs(Response.StatusCode.EOF); return@io -1 }
        r.ensurePacketTypeIs(PacketType.DATA)
        val n = dataLength(r, count); budget.data(n)
        r.readRawBytes(buffer, offset, n)
        if (r.available() != 0) unsupported("Unexpected SFTP data trailer")
        return@io n

    }
    suspend fun write(position: Long, buffer: ByteArray, offset: Int, length: Int) = connection.io(true) {
        var start = offset; var left = length; var at = position
        while (left > 0) {
            val n = minOf(left, 32768); budget.request(); budget.data(n)
            request(PacketType.WRITE) { it.putString(handle ?: error("No handle")).putUInt64(at).putString(buffer, start, n) }.ensureStatusPacketIsOK()
            left -= n; start += n; at += n
        }

    }
    suspend fun close(): Unit = connection.io(true) {
        handle?.let { h -> request(PacketType.CLOSE) { it.putString(h) }.ensureStatusPacketIsOK(); handle = null }
    }
    companion object {
        internal fun dataLength(r: Buffer<*>, requested: Int): Int {
            val n = r.readUInt32()
            if (n !in 1L..requested.toLong() || n > r.available()) unsupported("Invalid bounded SFTP data length")
            return n.toInt()
        }
        internal fun boundedBytes(r: Buffer<*>, max: Int, empty: Boolean = true): ByteArray {
            val n = r.readUInt32()
            if (n < (if (empty) 0 else 1) || n > max || n > r.available()) unsupported("SFTP string length exceeds chosen bounds")
            return ByteArray(n.toInt()).also(r::readRawBytes)
        }
        internal fun attributes(r: Buffer<*>, requireEnd: Boolean = true): FileAttributes {
            val flags = r.readUInt32()
            if (flags and 0x7ffffff0L != 0L) unsupported("Unsupported SFTP attribute flags")
            val b = FileAttributes.Builder()
            if (flags and 1L != 0L) { val size = r.readUInt64(); if (size < 0) unsupported("SFTP size exceeds range"); b.withSize(size) }
            if (flags and 2L != 0L) b.withUIDGID(r.readUInt32().toInt(), r.readUInt32().toInt())
            if (flags and 4L != 0L) { val mode = r.readUInt32().toInt(); b.withPermissions(mode); b.withType(FileMode.Type.fromMask(mode and 0xf000)) }
            if (flags and 8L != 0L) b.withAtimeMtime(r.readUInt32(), r.readUInt32())
            if (flags and 0x80000000L != 0L) {
                val n = r.readUInt32(); if (n > 16) unsupported("SFTP extended attributes exceed bound")
                repeat(n.toInt()) { boundedBytes(r, 4096); boundedBytes(r, 4096) }
            }
            if (requireEnd && r.available() != 0) unsupported("Unexpected SFTP attributes trailer")
            return b.build()
        }
    }
}
