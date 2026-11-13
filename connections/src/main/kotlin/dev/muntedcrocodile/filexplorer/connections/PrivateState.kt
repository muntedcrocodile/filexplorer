package dev.muntedcrocodile.filexplorer.connections

import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions

internal interface ConnectionDiskState:AutoCloseable {
 fun load():ByteArray?
 fun save(bytes:ByteArray)
}

/** Only app-private state, never a user document path. No fallback from atomic rename/fsync. */
internal class PrivateState(directory: Path, private val opening: ConnectionStateOpening, private val fault: (String) -> Unit = {}) : ConnectionDiskState {
 val directory: Path
 private var existed = false
 init {
  opening.attachState(this) // actual partial state BEFORE any filesystem operation
  val claimed=opening.claimDirectory(directory)
  val parent = claimed.parent ?: fail(ConnectionCode.INVALID)
  privateMode(parent)
  if (!Files.exists(claimed, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(claimed, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
  privateMode(claimed)
  this.directory = claimed
  opening.force(parent)
  val lock = this.directory.resolve("owner.lock")
  existed = Files.exists(lock, LinkOption.NOFOLLOW_LINKS)
  if (Files.exists(lock, LinkOption.NOFOLLOW_LINKS)) privateMode(lock)
  opening.acquirePrimary(lock)
 }
 private fun privateMode(path: Path) {
  if (Files.isSymbolicLink(path)) fail(ConnectionCode.INVALID)
  val permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
  if (permissions.any { it.name.startsWith("GROUP") || it.name.startsWith("OTHERS") }) fail(ConnectionCode.INVALID)
 }
 override fun load(): ByteArray? {
  if (Files.exists(directory.resolve("profiles.pending"), LinkOption.NOFOLLOW_LINKS)) fail(ConnectionCode.RECOVERY_REQUIRED)
  val path = directory.resolve("profiles.bin")
  if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) { if (existed) fail(ConnectionCode.CORRUPT); return null }
  privateMode(path)
  if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 32*1024*1024) fail(ConnectionCode.CORRUPT)
  return opening.readBounded(path,32*1024*1024)
 }
 override fun save(bytes: ByteArray) {
  require(bytes.size <= 32*1024*1024)
  val pending = directory.resolve("profiles.pending")
  opening.writeNew(pending,bytes)
  fault("before-rename")
  Files.move(pending, directory.resolve("profiles.bin"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
  fault("after-rename")
  opening.force(directory)
 }
 override fun close() {
  val before=opening.closeCancellation()
  if(opening.closeLocal()!=ConnectionOpeningClose.RELEASED){
   opening.closeCancellation()?.takeIf{it!==before}?.let{throw it}
   throw ConnectionException(ConnectionCode.IO)
  }
 }
}
