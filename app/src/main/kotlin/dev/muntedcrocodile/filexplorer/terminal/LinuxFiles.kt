// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.UncheckedIOException
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The folder of the small Linux inside the app's own data. The system is unpacked beside its final
 * place and renamed when it is complete, so a folder with the name of a version is always whole.
 * The home folder is elsewhere and never touched here.
 */
internal class LinuxFiles(
    private val base: File,
    private val version: String,
    /** Outside [base]: the programs that were lost with an older system, one name in each line. */
    private val programs: File,
    private val open: () -> InputStream,
    /** Called before every step, so that a test can stop there. */
    private val step: (String) -> Unit = {},
) {
    /** The unpacked system. Everything in it belongs to the user of the Linux terminal. */
    val root = File(base, version)
    private val removed = File(base, "removed")

    /** Shells that use the system. Grows only under [LOCK], so [remove] can rely on a zero. */
    private val users = AtomicInteger()

    /**
     * False also while an older system is left, because the user's programs in it may not be noted yet,
     * and while a removal is not finished.
     */
    val ready: Boolean get() = root.isDirectory && !wasRemoved && leftovers().isEmpty()

    /** True after [remove], until the user opens a Linux terminal again. */
    val wasRemoved: Boolean get() = removed.exists()

    /** For a shell that starts: makes the system ready and keeps it until [leave]. Waits for a removal that has begun. */
    @Throws(IOException::class)
    fun enter() = synchronized(LOCK) {
        prepare()
        users.incrementAndGet()
        Unit
    }

    /** For a shell of which every process has ended. */
    fun leave() {
        users.decrementAndGet()
    }

    /** Like [prepare], but only finishes the removal if the user removed the system. Only opening a Linux terminal brings it back. */
    @Throws(IOException::class)
    fun prepareUnlessRemoved(): Boolean = synchronized(LOCK) {
        if (wasRemoved) {
            if (Files.isSymbolicLink(base.toPath())) throw IOException("the Linux folder is a link")
            discard()
            return false
        }
        prepare()
        true
    }

    /** Unpacks the system if this version is not there yet, then deletes older ones. */
    @Throws(IOException::class)
    fun prepare() = synchronized(LOCK) {
        if (Files.isSymbolicLink(base.toPath())) throw IOException("the Linux folder is a link")
        if (removed.exists()) {
            discard()
            step("clean")
            removed.delete()
        }
        // From an attempt that was interrupted. Deleted first, because the next one needs the space.
        for (half in leftovers().filter { it.name.startsWith(NEW) }) TarFiles.deleteTree(half.toPath())
        if (!root.isDirectory) {
            if (!base.isDirectory && !base.mkdirs()) throw IOException("cannot create the Linux folder")
            val fresh = File(base, NEW + UUID.randomUUID()).toPath()
            step("unpack")
            try {
                open().use { TarFiles.unpack(it, fresh, step) }
                sync(fresh)
                step("rename")
                Files.move(fresh, root.toPath(), StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                try { TarFiles.deleteTree(fresh) } catch (again: IOException) { e.addSuppressed(again) }
                throw e
            }
            sync(base.toPath())
        }
        for (old in leftovers()) {
            step("packages")
            rememberPrograms(old)
            step("delete")
            TarFiles.deleteTree(old.toPath())
        }
    }

    /** Deletes every Linux system. Returns false, and deletes nothing, while a shell uses it. */
    @Throws(IOException::class)
    fun remove(): Boolean = synchronized(LOCK) {
        if (Files.isSymbolicLink(base.toPath())) throw IOException("the Linux folder is a link")
        if (users.get() > 0) return false
        if (base.isDirectory) {
            removed.writeText("")
            discard()
        }
        true
    }

    /** Forgets the user's programs too. An interrupted removal is finished with this before anything else happens. */
    private fun discard() {
        // Renamed first, so that an interrupted removal never leaves half a system in place.
        if (root.isDirectory) {
            step("rename")
            Files.move(root.toPath(), File(base, OLD + UUID.randomUUID()).toPath(), StandardCopyOption.ATOMIC_MOVE)
        }
        Files.deleteIfExists(programs.toPath())
        for (old in leftovers()) {
            step("delete")
            TarFiles.deleteTree(old.toPath())
        }
    }

    /** The space that the system takes, also one that is only half there. 0 if there is none. */
    fun size(): Long = (leftovers() + root).sumOf { TarFiles.size(it.toPath()) }

    /** The user's programs of an earlier system that this one does not have. They stay on the list until they are back. */
    fun missingPrograms(): List<String> = synchronized(LOCK) {
        if (!programs.isFile) return emptyList()
        val missing = programs.readLines().filter { it.isNotEmpty() } - programs(root).toSet()
        if (missing.isEmpty()) programs.delete()
        missing
    }

    /** Only folders with names that this class gives. */
    private fun leftovers(): List<File> =
        if (Files.isSymbolicLink(base.toPath())) emptyList()
        else base.listFiles { f -> f != root && OURS.matches(f.name) && Files.isDirectory(f.toPath(), NOFOLLOW_LINKS) }.orEmpty().toList()

    private fun rememberPrograms(old: File) {
        val known = if (programs.isFile) programs.readLines() else emptyList()
        val all = (known + (programs(old) - packages(old, IMAGE_LIST).toSet() - programs(root).toSet())).distinct()
        if (all.isNotEmpty()) ShellFiles.writeAtomically(programs, (all.joinToString("\n") + "\n").toByteArray())
    }

    private fun programs(system: File) =
        packages(system, "etc/apk/world") + listOfNotNull(BUN.takeIf { Files.isRegularFile(system.toPath().resolve("usr/local/bin/bun"), NOFOLLOW_LINKS) })

    /** The names in a list of packages. A system changed beyond recognition has none. */
    private fun packages(system: File, list: String): List<String> = try {
        val file = system.toPath().resolve(list)
        if (file.toRealPath().startsWith(system.toPath().toRealPath()) && Files.size(file) < 100_000) {
            // Without a wanted version, which a newer Alpine does not have.
            Files.readAllLines(file).map { it.trim() }.filter { PACKAGE.matches(it) }.map { it.split(VERSION, 2).first() }
        } else emptyList()
    } catch (_: IOException) {
        emptyList()
    }

    private fun sync(folder: Path) = try {
        FileChannel.open(folder, StandardOpenOption.READ).use { it.force(true) }
    } catch (_: IOException) {
        // Not every file system allows this for a folder.
    }

    companion object {
        private val LOCK = Any()
        private const val NEW = "new-"
        private const val OLD = "old-"
        /** [NEW], [OLD] and the version of a system: Alpine's number and the start of a checksum. */
        private val OURS = Regex("(new-|old-)[0-9a-f-]{36}|[0-9]+([.][0-9]+)*-[0-9a-f]{12}")
        /** What the user can add to, in the system as it came with the app. */
        private const val IMAGE_LIST = "usr/share/filexplorer/world"
        /** Not a package. The script recommended-install puts it there. */
        const val BUN = "+bun"
        private val VERSION = Regex("[=<>~@]")
        private val PACKAGE = Regex("[A-Za-z0-9][A-Za-z0-9._+=<>~@:-]*")
    }
}

/** Unpacks and deletes trees without ever leaving them through a link. */
internal object TarFiles {
    private const val MAX_BYTES = 400L shl 20
    private const val MAX_ENTRIES = 50_000
    private const val BLOCK = 512

    @Throws(IOException::class)
    fun unpack(tar: InputStream, target: Path, step: (String) -> Unit = {}) {
        Files.createDirectories(target)
        val root = target.toRealPath()
        val input = DataInputStream(BufferedInputStream(tar, 1 shl 16))
        val header = ByteArray(BLOCK)
        val buffer = ByteArray(1 shl 16)
        val folderModes = LinkedHashMap<Path, Int>()
        var total = 0L
        var count = 0
        while (true) {
            input.readFully(header)
            if (header[0].toInt() == 0) break
            val sum = header.indices.sumOf { if (it in 148..155) ' '.code else header[it].toInt() and 255 }
            if (sum.toLong() != octal(header, 148, 8)) throw IOException("damaged archive header")
            val size = octal(header, 124, 12)
            total += size
            if (size < 0 || total > MAX_BYTES || ++count > MAX_ENTRIES) throw IOException("archive too large")
            val prefix = text(header, 345, 155)
            val name = (if (prefix.isEmpty()) "" else "$prefix/") + text(header, 0, 100)
            val type = header[156].toInt().toChar()
            if (type != '0' && size != 0L) throw IOException("unexpected data: $name")
            val mode = octal(header, 100, 8).toInt() and 0x1ff
            val relative = inside(name)
            val file = root.resolve(relative)
            step("entry")
            checkParent(root, file, name)
            if (Files.exists(file, NOFOLLOW_LINKS)) throw IOException("listed twice: $name")
            when (type) {
                '5' -> { Files.createDirectory(file); folderModes[file] = mode }
                '2' -> Files.createSymbolicLink(file, linkTarget(relative, text(header, 157, 100)))
                '0' -> {
                    FileOutputStream(file.toFile()).use { out ->
                        var left = size
                        while (left > 0) {
                            val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                            if (n < 0) throw EOFException("archive ends early")
                            out.write(buffer, 0, n)
                            left -= n
                        }
                        // The final rename must not reach the disk before the contents.
                        out.fd.sync()
                    }
                    input.skipNBytes((BLOCK - size % BLOCK) % BLOCK)
                    chmod(file, mode)
                }
                else -> throw IOException("unsupported entry type '$type': $name")
            }
        }
        for ((folder, mode) in folderModes) chmod(folder, mode)
        checkLinks(root)
    }

    /** The name as a relative path without any way up. */
    private fun inside(name: String): Path {
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (name.startsWith("/") || parts.isEmpty() || ".." in parts) throw IOException("bad name: $name")
        return Paths.get(parts.joinToString("/"))
    }

    /** Absolute targets mean "from the Linux root", so they become relative ones. */
    private fun linkTarget(link: Path, target: String): Path {
        if (target.isEmpty()) throw IOException("bad link: $link")
        val depth = link.nameCount - 1
        val at = ArrayDeque<String>()
        if (!target.startsWith("/")) for (i in 0 until depth) at.addLast(link.getName(i).toString())
        for (part in target.split('/')) when (part) {
            "", "." -> Unit
            ".." -> at.removeLastOrNull() ?: throw IOException("link leads outside: $link")
            else -> at.addLast(part)
        }
        if (!target.startsWith("/")) return Paths.get(target)
        return Paths.get(("../".repeat(depth) + at.joinToString("/")).ifEmpty { "." })
    }

    private fun checkParent(root: Path, file: Path, name: String) {
        var parent = file.parent
        while (parent != root) {
            if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) throw IOException("parent is not a folder: $name")
            parent = parent.parent
        }
    }

    /** Second check on the finished tree: chains of links must not add up to a way out. */
    private fun checkLinks(root: Path) = try {
        Files.walk(root).use { all -> for (path in all) if (Files.isSymbolicLink(path)) follow(root, path) }
    } catch (e: UncheckedIOException) {
        throw checkNotNull(e.cause)
    }

    private fun follow(root: Path, link: Path) {
        val todo = ArrayDeque(root.relativize(link).map { it.toString() })
        var at = root
        var hops = 0
        while (todo.isNotEmpty()) {
            val part = todo.removeFirst()
            if (part.isEmpty() || part == ".") continue
            if (part == "..") {
                if (at == root) throw IOException("link leads outside: ${root.relativize(link)}")
                at = at.parent
                continue
            }
            val next = at.resolve(part)
            if (!Files.isSymbolicLink(next)) { at = next; continue }
            if (++hops > 40) return // a loop goes nowhere
            todo.addAll(0, Files.readSymbolicLink(next).toString().split('/'))
        }
    }

    /** The bytes in all files below [path], without following links. 0 if it is not there. */
    fun size(path: Path): Long {
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) return 0
        var bytes = 0L
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) bytes += attrs.size()
                return FileVisitResult.CONTINUE
            }
            // What can't be read, or went away meanwhile, is left out.
            override fun visitFileFailed(file: Path, e: IOException) = FileVisitResult.CONTINUE
            override fun postVisitDirectory(dir: Path, e: IOException?) = FileVisitResult.CONTINUE
        })
        return bytes
    }

    /** Never follows links. PRoot leaves folders without permissions, so they are opened up first. */
    @Throws(IOException::class)
    fun deleteTree(path: Path) {
        if (Files.isDirectory(path, NOFOLLOW_LINKS)) {
            chmod(path, 0x1c0)
            val children = Files.newDirectoryStream(path).use { it.toList() }
            children.forEach(::deleteTree)
        }
        Files.deleteIfExists(path)
    }

    private fun chmod(path: Path, mode: Int) {
        // PosixFilePermission lists the nine bits from the owner's read down.
        val bits = PosixFilePermission.entries.filterTo(HashSet()) { mode shr (8 - it.ordinal) and 1 == 1 }
        Files.setPosixFilePermissions(path, bits)
    }

    private fun text(header: ByteArray, at: Int, max: Int): String {
        var n = 0
        while (n < max && header[at + n].toInt() != 0) n++
        return String(header, at, n, Charsets.UTF_8)
    }

    private fun octal(header: ByteArray, at: Int, length: Int): Long {
        val digits = text(header, at, length).trim()
        return if (digits.isEmpty()) 0 else digits.toLongOrNull(8) ?: throw IOException("damaged archive number")
    }
}

/**
 * Where a folder of the phone is inside the Linux terminal and the other way round. [shared]
 * folders have the same path in both. Everything else inside belongs to [root].
 */
internal class LinuxPaths(root: File, shared: List<File>, private val aliases: Map<String, String> = emptyMap()) {
    private val root = root.path
    private val shared = shared.map { it.path }

    /** Null if Linux cannot see the folder. */
    fun inside(path: String): String? = when {
        shared.any { path.isIn(it) } -> path
        path.isIn(root) -> path.removePrefix(root).ifEmpty { "/" }
        else -> null
    }

    fun outside(path: String): String {
        val real = aliases.entries.firstOrNull { path.isIn(it.key) }?.let { it.value + path.removePrefix(it.key) } ?: path
        return if (shared.any { real.isIn(it) }) real else if (real == "/") root else root + real
    }

    fun outside(message: ShellProtocol.Message) = when (message) {
        is ShellProtocol.Message.Cwd -> message.copy(path = outside(message.path))
        is ShellProtocol.Message.CdOk -> message.copy(path = outside(message.path))
        is ShellProtocol.Message.CdError -> message.copy(path = outside(message.path))
        else -> message
    }

    private fun String.isIn(folder: String) = this == folder || startsWith("$folder/")
}
