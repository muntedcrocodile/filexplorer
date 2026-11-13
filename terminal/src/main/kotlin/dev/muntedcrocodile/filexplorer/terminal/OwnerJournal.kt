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
internal class OwnerJournal(private val directory: File,private val modes:TerminalStoreModes=TerminalStoreModes.owner) : LocalOwnerJournalStore {
    data class Record(val key: String, val kind: String, val session: String, val payload: String,
        val stage: String, val receipt: String = "", val consumed: Boolean = false)
    private val mode=modes.also{
        try{it.legacy(this,directory.toPath().toAbsolutePath().normalize().toString())}
        catch(original:IllegalStateException){throw IOException("Original terminal metadata descriptor family held",original)}
    }
    private var releasedMode=false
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
    @Synchronized override fun snapshot(): List<Record> = records.values.toList()
    @Synchronized override fun put(record: Record) {
        if (broken) throw IOException("Owner journal uncertain; no mutation admitted")
        if (record.key !in records && records.size >= 128) throw IOException("Owner journal capacity; no eviction")
        val next = LinkedHashMap(records); next[record.key] = record
        persist(next); records = next
    }
    /** Caller must persist transferred final/tombstone before retiring its source record. */
    @Synchronized override fun retire(key: String, tombstone: Record) {
        val old = records[key] ?: throw IOException("Unknown journal record")
        if (!old.consumed) throw IOException("Unconsumed/UNKNOWN record held")
        val next = LinkedHashMap(records); next.remove(key); next[tombstone.key] = tombstone
        persist(next); records = next
    }
    private fun persist(next: Map<String, Record>) {
        if (broken || next.size > 128) throw IOException("Owner journal unavailable/full")
        val encoded = OwnerJournalImageCodec.encode(next)
        val temp = File(directory, "owner-v1.next")
        try {
            FileChannel.open(temp.toPath(), setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))).use { channel ->
                val out = DataOutputStream(java.nio.channels.Channels.newOutputStream(channel))
                out.write(encoded); out.flush(); channel.force(true)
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
            while (buffer.hasRemaining()) if (channel.read(buffer) <= 0) throw IOException("Truncated journal")
            buffer.array()
        }
        return OwnerJournalImageCodec.decode(data)
    }

    @Synchronized override fun close() {
        if(releasedMode)return
        // A first close failure keeps the actual journal reachable through the mode
        // registry. Never retry/no-op-upgrade into Native descriptor admission.
        if(brokenClose)throw IOException("Original legacy terminal close is uncertain")
        try{fileLock.release();lockFile.close();releasedMode=true;mode.releaseLegacy(this)}catch(original:Throwable){brokenClose=true;throw original}
    }
    private var brokenClose=false
    companion object { private const val MAGIC = 0x46584f57; private const val MAX_BYTES = 4 * 1024 * 1024 }
}
