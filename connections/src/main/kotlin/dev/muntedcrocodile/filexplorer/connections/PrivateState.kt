package dev.muntedcrocodile.filexplorer.connections

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions

/** Only app-private state, never a user document path. No fallback from atomic rename/fsync. */
internal class PrivateState(directory: Path, private val fault: (String) -> Unit = {}) : AutoCloseable {
 val directory: Path
 private val channel: FileChannel
 private val owner: java.nio.channels.FileLock
 private var existed = false
 init {
  val parent = directory.toAbsolutePath().parent ?: fail(ConnectionCode.INVALID)
  privateMode(parent)
  if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
  privateMode(directory)
  this.directory = directory.toRealPath()
  FileChannel.open(parent, READ).use { it.force(true) }
  val lock = this.directory.resolve("owner.lock")
  existed = Files.exists(lock, LinkOption.NOFOLLOW_LINKS)
  if (Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) privateMode(lock)
  channel = FileChannel.open(lock, setOf(CREATE, WRITE, LinkOption.NOFOLLOW_LINKS), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
  try { owner = channel.tryLock() ?: fail(ConnectionCode.LOCKED) }
  catch (_: Exception) { channel.close(); fail(ConnectionCode.LOCKED) }
 }
 private fun privateMode(path: Path) {
  if (Files.isSymbolicLink(path)) fail(ConnectionCode.INVALID)
  val permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
  if (permissions.any { it.name.startsWith("GROUP") || it.name.startsWith("OTHERS") }) fail(ConnectionCode.INVALID)
 }
 fun load(): ByteArray? {
  if (Files.exists(directory.resolve("profiles.pending"), LinkOption.NOFOLLOW_LINKS)) fail(ConnectionCode.RECOVERY_REQUIRED)
  val path = directory.resolve("profiles.bin")
  if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { if (existed) fail(ConnectionCode.CORRUPT); return null }
  privateMode(path)
  if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 32*1024*1024) fail(ConnectionCode.CORRUPT)
  return Files.newInputStream(path, READ, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(32*1024*1024+1) }.also { if(it.size > 32*1024*1024) fail(ConnectionCode.CORRUPT) }
 }
 fun save(bytes: ByteArray) {
  require(bytes.size <= 32*1024*1024)
  val pending = directory.resolve("profiles.pending")
  FileChannel.open(pending, setOf(CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))).use { file ->
   val buffer = ByteBuffer.wrap(bytes)
   while(buffer.hasRemaining()) file.write(buffer)
   file.force(true)
  }
  fault("before-rename")
  Files.move(pending, directory.resolve("profiles.bin"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
  fault("after-rename")
  FileChannel.open(directory, READ).use { it.force(true) }
 }
 override fun close() { try { owner.release() } finally { channel.close() } }
}
