package dev.muntedcrocodile.filexplorer.workspace

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** App-private state only. Calls run on the controller's IO dispatcher. A commit must be atomic
 * and durable or throw; any failure poisons the current controller. No user-file IO API. */
interface WorkspaceStore : Closeable {
    fun load(): WorkspaceRecord?
    fun commit(record: WorkspaceRecord)
}

/** Lifetime process/file lock, checksummed versioned record, file force, atomic replace, directory
 * force. Unsupported atomic moves/sync fail closed. Guarantees remain subject to FS/hardware.
 * Parent must already be app-private and durable. Pending files are never restored as authority. */
class FileWorkspaceStore(private val root: Path) : WorkspaceStore {
    private val owner: FileChannel
    private val lock: java.nio.channels.FileLock
    private val previouslyOwned: Boolean
    private val closed = AtomicBoolean(false)
    init {
        require(Files.isDirectory(root.toAbsolutePath().parent))
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(root)
        require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"))
        sync(root.toAbsolutePath().parent)
        previouslyOwned = Files.exists(root.resolve("owner.lock"), LinkOption.NOFOLLOW_LINKS)
        owner = FileChannel.open(root.resolve("owner.lock"), CREATE, WRITE, LinkOption.NOFOLLOW_LINKS)
        try { lock = owner.tryLock() ?: error("Workspace store already owned") }
        catch (e: Exception) { owner.close(); throw e }
    }
    @Synchronized override fun load(): WorkspaceRecord? {
        check(!closed.get())
        val file = root.resolve("workspace.bin")
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            check(!previouslyOwned) { "Committed workspace missing; explicit recovery required" }
            return null
        }
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) <= WorkspaceCodec.MAX_BYTES)
        val bytes = Files.newInputStream(file, READ, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(WorkspaceCodec.MAX_BYTES.toInt() + 1) }
        require(bytes.size <= WorkspaceCodec.MAX_BYTES)
        return WorkspaceCodec.decode(bytes)
    }
    @Synchronized override fun commit(record: WorkspaceRecord) {
        check(!closed.get())
        val bytes = WorkspaceCodec.encode(record)
        val pending = root.resolve("pending-${UUID.randomUUID()}")
        FileChannel.open(pending, CREATE_NEW, WRITE).use { file ->
            Files.setPosixFilePermissions(pending, PosixFilePermissions.fromString("rw-------"))
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) file.write(buffer)
            file.force(true)
        }
        Files.move(pending, root.resolve("workspace.bin"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        sync(root)
    }
    @Synchronized override fun close() {
        if (closed.compareAndSet(false, true)) try { lock.release() } finally { owner.close() }
    }
    private fun sync(path: Path) { FileChannel.open(path, READ).use { it.force(true) } }
}
