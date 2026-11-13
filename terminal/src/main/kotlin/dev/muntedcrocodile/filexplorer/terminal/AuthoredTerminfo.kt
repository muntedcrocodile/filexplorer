// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import java.io.IOException
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.channels.FileChannel
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/** DATA only, never executable/profile/input. Application-private root is not UI-injectable.
 * Existing initialized corruption/interrupted admission refuses, never resets. Same-UID hostile
 * parent code is outside isolation claims; revalidation detects changes before another launch. */
internal class AuthoredTerminfo(private val app: Context, private val hostAssets: (() -> Path)? = null) {
    @Volatile private var poisoned = false
    private val mode700 = PosixFilePermissions.fromString("rwx------")
    private val mode600 = PosixFilePermissions.fromString("rw-------")
    private fun refuse(message: String): Nothing = throw IOException(message)
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun bounded(path: Path, max: Int): ByteArray = Files.newInputStream(path, READ, LinkOption.NOFOLLOW_LINKS).use {
        val bytes = it.readNBytes(max + 1); if (bytes.size > max) refuse("Terminfo data byte bound"); bytes
    }
    internal fun sourceAsset(name:String):java.io.InputStream {
        require(name in setOf("manifest.txt","x/xterm-256color"))
        val fixture=hostAssets
        return if(fixture==null)app.assets.open("filexplorer-shell/terminfo/$name")
        else Files.newInputStream(fixture().resolve("filexplorer-shell/terminfo/$name"),READ,LinkOption.NOFOLLOW_LINKS)
    }
    private fun asset(name: String): ByteArray {
        val fixture = hostAssets
        return if (fixture == null) app.assets.open("filexplorer-shell/terminfo/$name").use {
            val bytes = it.readNBytes(8193); if (bytes.size > 8192) refuse("Terminfo asset byte bound"); bytes
        } else bounded(fixture().resolve("filexplorer-shell/terminfo/$name"), 8192)
    }
    private fun directory(path: Path) {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS) != mode700)
            refuse("Terminfo directory identity/permissions unavailable")
    }
    private fun file(path: Path) {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS) != mode600)
            refuse("Terminfo file identity/permissions unavailable")
    }
    private fun force(path: Path) { FileChannel.open(path, READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) } }
    private fun writeNew(path: Path, bytes: ByteArray) {
        FileChannel.open(path, setOf(CREATE_NEW, WRITE, LinkOption.NOFOLLOW_LINKS), PosixFilePermissions.asFileAttribute(mode600)).use {
            var buffer = java.nio.ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) it.write(buffer)
            it.force(true)
        }
    }
    private fun writeIndex(root: Path, records: Map<String, String>) {
        val payload = ("FXTIINDEX1\n" + records.toSortedMap().entries.joinToString("") { "${it.key} ${it.value}\n" }).toByteArray(Charsets.US_ASCII)
        val bytes = payload + MessageDigest.getInstance("SHA-256").digest(payload)
        val next = root.resolve("index.next")
        writeNew(next, bytes)
        Files.move(next, root.resolve("index"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        force(root)
    }
    private fun index(root: Path): MutableMap<String, String> {
        val path = root.resolve("index"); file(path)
        val bytes = bounded(path, 8192); if (bytes.size < 43) refuse("Terminfo index truncated")
        val payload = bytes.copyOfRange(0, bytes.size - 32)
        if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload), bytes.copyOfRange(bytes.size - 32, bytes.size))) refuse("Terminfo index checksum")
        if (payload.any { it.toInt() !in 0..127 }) refuse("Terminfo index encoding")
        val lines = payload.toString(Charsets.US_ASCII).split('\n')
        if (lines.firstOrNull() != "FXTIINDEX1" || lines.last() != "") refuse("Terminfo index version")
        val records = linkedMapOf<String, String>()
        for (line in lines.drop(1).dropLast(1)) {
            val fields = line.split(' ')
            if (fields.size != 2 || !fields[0].matches(Regex("[a-f0-9]{64}-[a-f0-9]{64}-ti32v1")) || fields[1] !in setOf("ADMITTED", "COMMITTED") || records.put(fields[0], fields[1]) != null)
                refuse("Terminfo index invalid")
        }
        if (records.size > 16) refuse("Terminfo generation bound")
        return records
    }
    private var legacyMode=false
    @Synchronized fun prepare(): Path {
        if(!legacyMode){TerminalStoreModes.terminfo.legacy(this);legacyMode=true} // negative mode BEFORE assets/private FS
        if (poisoned) refuse("Terminfo data owner uncertain; explicit recovery required")
        // Verify trusted APK/host fixture bytes before creating private state. No unknown data
        // substituted from a system database, HOME, public path or caller-provided Location.
        val manifest = asset("manifest.txt"); val data = asset("x/xterm-256color")
        if (sha(manifest) != MANIFEST_SHA || sha(data) != COMPILED_SHA || data.size != 1546 || data[0] != 0x1e.toByte() || data[1] != 0x02.toByte()) refuse("Selected terminfo assets differ from audited hashes/format")
        val generation = "$SOURCE_SHA-$COMPILED_SHA-ti32v1"
        val expected = "FXTERMINFO1\nterm=xterm-256color\nsource=$SOURCE_SHA\ncompiled=$COMPILED_SHA\nsize=1546\nformat=terminfo32-le-v1\nentry=x/xterm-256color\ngeneration=$generation\n"
        if (!manifest.contentEquals(expected.toByteArray(Charsets.UTF_8))) refuse("Selected manifest schema/source identity")
        val root = app.noBackupFilesDir.toPath().resolve("terminal-terminfo")
        // ncurses treats TERMINFO as a path list, strips LF/TAB in db_iterator.c.
        // Refuse an unrepresentable private data root, never silently select a system DB.
        // User cwd/home are independent raw UTF8 filesystem paths and keep these characters.
        if (!root.isAbsolute || root.toString().any { it == ':' || it == '\n' || it == '\t' }) refuse("Private TERMINFO path cannot be represented by ncurses")
        try { strictUtf8(root.resolve(generation).toString(), 4095) }
        catch (failure: Exception) { throw IOException("Private TERMINFO path encoding/bound", failure) }
        val fresh = !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
        try {
            if (fresh) { Files.createDirectory(root, PosixFilePermissions.asFileAttribute(mode700)); force(root.parent) }
            directory(root)
            val lockPath = root.resolve("owner.lock")
            if (fresh) writeNew(lockPath, ByteArray(0)) else file(lockPath)
            FileChannel.open(lockPath, READ, WRITE, LinkOption.NOFOLLOW_LINKS).use { lockFile -> lockFile.lock().use {
                if (Files.exists(root.resolve("index.next"), LinkOption.NOFOLLOW_LINKS)) refuse("Interrupted terminfo owner state; no reset")
                if (fresh) writeIndex(root, emptyMap())
                val records = index(root)
                if (records.values.any { it != "COMMITTED" }) refuse("Uncertain terminfo admission retained")
                Files.newDirectoryStream(root).use { entries -> for (entry in entries) {
                    if (entry.fileName.toString() !in setOf("owner.lock", "index") && entry.fileName.toString() !in records) refuse("Unrecognized/interrupted terminfo state retained")
                } }
                val target = root.resolve(generation)
                if (records[generation] == null) {
                    if (records.size >= 16 || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) refuse("Terminfo generation capacity/identity")
                    records[generation] = "ADMITTED"; writeIndex(root, records)
                    val stage = root.resolve("$generation.staging-${java.util.UUID.randomUUID()}")
                    Files.createDirectory(stage, PosixFilePermissions.asFileAttribute(mode700))
                    val x = Files.createDirectory(stage.resolve("x"), PosixFilePermissions.asFileAttribute(mode700))
                    writeNew(x.resolve("xterm-256color"), data); writeNew(stage.resolve("manifest.txt"), manifest)
                    force(x); force(stage)
                    Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE); force(root)
                    records[generation] = "COMMITTED"; writeIndex(root, records)
                }
                directory(target); directory(target.resolve("x")); file(target.resolve("manifest.txt")); file(target.resolve("x/xterm-256color"))
                if (sha(bounded(target.resolve("manifest.txt"), 8192)) != MANIFEST_SHA || sha(bounded(target.resolve("x/xterm-256color"), 8192)) != COMPILED_SHA) refuse("Committed terminfo corruption; no replacement/reset")
                return target
            } }
        } catch (failure: Exception) { poisoned = true; throw IOException("Private terminfo unavailable/uncertain; explicit recovery required", failure) }
    }
    private companion object {
        const val SOURCE_SHA = "f8fcf41e57f88fd09e115aafdb97d704b60019e64a6c84e0e1b87a2f279da911"
        const val COMPILED_SHA = "8958dfd2e04f5f819ff72977469f5149a642e4b40c9037267bc6d92525ae1084"
        const val MANIFEST_SHA = "c052bfaeec858f03209cefaff6196d84ad5c84ccf9e6a2d3efb12dada814b467"
    }
}
