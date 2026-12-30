// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

/**
 * Deletes [root] in the app's own storage with everything in it. A symbolic link is deleted, never
 * followed, unlike with [File.deleteRecursively]. Goes on after an error. Returns whether all is gone.
 */
internal fun deleteTree(root: File): Boolean {
    val owner = PosixFilePermissions.fromString("rwx------")
    fun open(dir: Path) = runCatching { Files.setPosixFilePermissions(dir, owner) }.isSuccess
    val visitor = object : SimpleFileVisitor<Path>() {
        private val retried = HashSet<Path>()
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            if (!Files.isWritable(dir) || !Files.isExecutable(dir)) open(dir)
            return FileVisitResult.CONTINUE
        }
        override fun visitFile(file: Path, attrs: BasicFileAttributes) = delete(file)
        override fun visitFileFailed(file: Path, e: IOException): FileVisitResult {
            // A program can leave a folder that even its owner may not list.
            if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) && retried.add(file) && open(file)) Files.walkFileTree(file, this)
            return FileVisitResult.CONTINUE
        }
        override fun postVisitDirectory(dir: Path, e: IOException?) = delete(dir)
        private fun delete(path: Path): FileVisitResult {
            runCatching { Files.deleteIfExists(path) }
            return FileVisitResult.CONTINUE
        }
    }
    try { Files.walkFileTree(root.toPath(), visitor) } catch (_: IOException) {}
    return Files.notExists(root.toPath(), LinkOption.NOFOLLOW_LINKS)
}
