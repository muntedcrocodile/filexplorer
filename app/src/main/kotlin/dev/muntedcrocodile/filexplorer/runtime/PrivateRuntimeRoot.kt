package dev.muntedcrocodile.filexplorer.runtime

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean

/** App-state IO only. Android supplies a noBackupFilesDir child, never a user-selected location. */
internal class PrivateRuntimeRoot(val path: Path) : AutoCloseable {
    private val channel: FileChannel
    private val lock: java.nio.channels.FileLock
    private val closed = AtomicBoolean()
    private val names = listOf("jobs", "workspace", "drafts", "connections", "archives")
    init {
        require(Files.isDirectory(path.toAbsolutePath().parent))
        val fresh = !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        if (fresh) Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        checkPrivateDirectory(path)
        channel = FileChannel.open(path.resolve("runtime.owner"), setOf(CREATE, WRITE, LinkOption.NOFOLLOW_LINKS),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try {
            lock = channel.tryLock() ?: error("Runtime already owned")
            try {
                val marker = path.resolve("layout-v1")
                val content = "FileXplorer private runtime v1\n".toByteArray(Charsets.UTF_8)
                if (fresh) {
                    names.forEach { Files.createDirectory(path.resolve(it), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))) }
                    FileChannel.open(marker, CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS).use {
                        val bytes = ByteBuffer.wrap(content); while (bytes.hasRemaining()) it.write(bytes); it.force(true)
                    }
                    force(path); force(path.toAbsolutePath().parent)
                } else {
                    FileChannel.open(marker, READ, LinkOption.NOFOLLOW_LINKS).use {
                        require(it.size() == content.size.toLong())
                        val bytes = ByteBuffer.allocate(content.size); while (bytes.hasRemaining()) check(it.read(bytes) > 0)
                        require(bytes.array().contentEquals(content))
                    }
                    names.forEach { checkPrivateDirectory(path.resolve(it)) }
                }
            } catch (failure: Throwable) { lock.release(); throw failure }
        } catch (failure: Throwable) { channel.close(); throw failure }
    }
    fun directory(name: String): Path { require(name in names); return path.resolve(name) }
    override fun close() { if (closed.compareAndSet(false, true)) try { lock.release() } finally { channel.close() } }
}
internal fun checkPrivateDirectory(path: Path) {
    require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
    require(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).none { it.name.startsWith("GROUP") || it.name.startsWith("OTHERS") })
}
internal fun force(path: Path) { FileChannel.open(path, READ).use { it.force(true) } }
