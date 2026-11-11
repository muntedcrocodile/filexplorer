package dev.muntedcrocodile.filexplorer.jobs

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.nio.file.StandardOpenOption.*

/** Private app persistence, separate from user-content StorageBackend IO. One engine per journal.
 * save must commit all bytes atomically/durably or throw. Errors are fatal to this engine instance.
 * Never restore a corrupt journal as an empty queue. Payloads contain private paths, not credentials.
 */
interface JobJournal : Closeable {
    fun load(): ByteArray?
    fun save(bytes: ByteArray)
}

/** Real fsync + atomic rename journal, used by host reconstruction tests as well as Android.
 * The directory must be app-private. A lifetime lock excludes a second engine/process.
 * Filesystems that cannot provide atomic rename/directory force fail instead of weakening it.
 */
class FileJobJournal(private val directory: Path) : JobJournal {
    private val channel: FileChannel
    private val lock: java.nio.channels.FileLock
    private val existingOwner: Boolean
    init {
        val parent = directory.toAbsolutePath().parent
        require(parent != null && Files.isDirectory(parent)) { "Journal needs an existing private parent directory" }
        if (!Files.exists(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(directory)
        require(Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        existingOwner = Files.exists(directory.resolve("owner.lock"), java.nio.file.LinkOption.NOFOLLOW_LINKS)
        // Persist the journal directory's own name as well as later jobs.bin replacements.
        FileChannel.open(parent, READ).use { it.force(true) }
        channel = FileChannel.open(directory.resolve("owner.lock"), CREATE, WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        try { lock = channel.tryLock() ?: error("Job journal already owned") }
        catch (e: Exception) { channel.close(); throw e }
    }
    override fun load(): ByteArray? {
        val record = directory.resolve("jobs.bin")
        if (!Files.exists(record, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            if (existingOwner) throw java.io.IOException("Committed job journal is missing; refusing empty queue reset")
            return null
        }
        FileChannel.open(record, READ, java.nio.file.LinkOption.NOFOLLOW_LINKS).use { file ->
            require(file.size() <= 64L * 1024 * 1024)
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteBuffer.allocate(64 * 1024)
            while (true) {
                val count = file.read(buffer); if (count < 0) break
                require(count > 0 && output.size().toLong() + count <= 64L * 1024 * 1024)
                output.write(buffer.array(), 0, count); buffer.clear()
            }
            return output.toByteArray()
        }
    }
    override fun save(bytes: ByteArray) {
        FileChannel.open(directory.resolve("jobs.pending"), CREATE, TRUNCATE_EXISTING, WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS).use { file ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) file.write(buffer)
            file.force(true)
        }
        Files.move(directory.resolve("jobs.pending"), directory.resolve("jobs.bin"), ATOMIC_MOVE, REPLACE_EXISTING)
        FileChannel.open(directory, READ).use { it.force(true) }
    }
    override fun close() { try { lock.release() } finally { channel.close() } }
}
