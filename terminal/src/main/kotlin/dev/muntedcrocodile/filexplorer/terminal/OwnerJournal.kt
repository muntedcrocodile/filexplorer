// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import java.io.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/** Private metadata only. No API accepts input bytes/transcripts. Corruption never resets state. */
internal class OwnerJournal(private val directory: File) : AutoCloseable {
    data class Record(val key: String, val kind: String, val session: String, val payload: String,
        val stage: String, val receipt: String = "", val consumed: Boolean = false)
    private val file = File(directory, "owner-v1.bin")
    private val lockFile: FileChannel
    private val fileLock: java.nio.channels.FileLock
    private var broken = false
    private var records: Map<String, Record>
    init {
        val fresh = !directory.exists()
        if (fresh) Files.createDirectory(directory.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        if (Files.isSymbolicLink(directory.toPath()) || !directory.isDirectory) throw IOException("Private journal directory required")
        Files.setPosixFilePermissions(directory.toPath(), PosixFilePermissions.fromString("rwx------"))
        lockFile = FileChannel.open(File(directory, "owner.lock").toPath(), setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        fileLock = try { lockFile.tryLock() ?: throw IOException("Owner journal already held") } catch (failure: Exception) { lockFile.close(); throw IOException("Owner journal lock unavailable", failure) }
        try {
            val marker = File(directory, "initialized-v1")
            if (fresh) {
                records = emptyMap(); persist(records)
                FileChannel.open(marker.toPath(), setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))).use { channel ->
                    val buffer = java.nio.ByteBuffer.wrap("FXOWNER1\n".toByteArray()); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true)
                }
                FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            } else {
                if (!marker.isFile || Files.isSymbolicLink(marker.toPath()) || marker.length() != 9L || marker.readText() != "FXOWNER1\n" || !file.isFile || File(directory, "owner-v1.next").exists())
                    throw IOException("Missing/corrupt/unfinished owner state; never reset")
                records = load()
            }
        } catch (failure: Exception) { fileLock.release(); lockFile.close(); throw failure }
    }
    @Synchronized fun snapshot(): List<Record> = records.values.toList()
    @Synchronized fun put(record: Record) {
        if (broken) throw IOException("Owner journal uncertain; no mutation admitted")
        if (record.key !in records && records.size >= 128) throw IOException("Owner journal capacity; no eviction")
        val next = LinkedHashMap(records); next[record.key] = record
        persist(next); records = next
    }
    /** Caller must persist transferred final/tombstone before retiring its source record. */
    @Synchronized fun retire(key: String, tombstone: Record) {
        val old = records[key] ?: throw IOException("Unknown journal record")
        if (!old.consumed) throw IOException("Unconsumed/UNKNOWN record held")
        val next = LinkedHashMap(records); next.remove(key); next[tombstone.key] = tombstone
        persist(next); records = next
    }
    private fun persist(next: Map<String, Record>) {
        if (broken || next.size > 128) throw IOException("Owner journal unavailable/full")
        // Bound before aggregate allocation. UTF8 validation also rejects malformed path metadata.
        val fields = next.values.map { r -> listOf(r.key, r.kind, r.session, r.payload, r.stage, r.receipt).map { strictUtf8(it, 16384) } }
        val size = 12L + fields.sumOf { row -> row.sumOf { 4L + it.size } + 1 }
        if (size > MAX_BYTES - 32) throw IOException("Journal byte capacity; no eviction")
        val bytes = ByteArrayOutputStream(size.toInt())
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC); out.writeInt(1); out.writeInt(next.size)
            for ((index, record) in next.values.withIndex()) {
                for (value in fields[index]) { out.writeInt(value.size); out.write(value) }
                out.writeBoolean(record.consumed)
            }
        }
        val data = bytes.toByteArray(); val checksum = MessageDigest.getInstance("SHA-256").digest(data)
        val temp = File(directory, "owner-v1.next")
        try {
            FileChannel.open(temp.toPath(), setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))).use { channel ->
                val out = DataOutputStream(java.nio.channels.Channels.newOutputStream(channel))
                out.write(data); out.write(checksum); out.flush(); channel.force(true)
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (failure: Exception) {
            // A rename/dir-fsync failure may already have changed disk. Never pretend rollback.
            broken = true; throw IOException("Owner journal commit uncertain; retain all state", failure)
        }
    }
    private fun load(): Map<String, Record> {
        if (!file.exists()) throw IOException("Missing initialized owner state; never reset")
        if (Files.isSymbolicLink(file.toPath()) || file.length() !in 44..MAX_BYTES.toLong()) throw IOException("Owner journal corrupt/bounded size")
        val data = FileChannel.open(file.toPath(), setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use { channel ->
            if (channel.size() !in 44..MAX_BYTES.toLong()) throw IOException("Journal byte bound")
            val buffer = java.nio.ByteBuffer.allocate(channel.size().toInt())
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw IOException("Truncated journal")
            buffer.array()
        }; val payload = data.copyOfRange(0, data.size - 32)
        val expected = data.copyOfRange(data.size - 32, data.size)
        if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload), expected)) throw IOException("Owner journal checksum mismatch; state retained")
        val result = linkedMapOf<String, Record>()
        DataInputStream(ByteArrayInputStream(payload)).use { input ->
            if (input.readInt() != MAGIC || input.readInt() != 1) throw IOException("Unsupported owner journal")
            val count = input.readInt(); if (count !in 0..128) throw IOException("Owner journal record bound")
            repeat(count) {
                val values = List(6) {
                    val n = input.readInt(); if (n !in 0..16384 || n > input.available()) throw IOException("Owner journal field bound")
                    val raw = ByteArray(n).also { input.readFully(it) }
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(raw)).toString()
                    strictUtf8(text, 16384); text
                }
                val record = Record(values[0], values[1], values[2], values[3], values[4], values[5], input.readBoolean())
                if (result.put(record.key, record) != null) throw IOException("Duplicate journal identity")
            }
            if (input.available() != 0) throw IOException("Trailing owner journal data")
        }
        return result
    }
    override fun close() { fileLock.release(); lockFile.close() }
    companion object { private const val MAGIC = 0x46584f57; private const val MAX_BYTES = 4 * 1024 * 1024 }
}
