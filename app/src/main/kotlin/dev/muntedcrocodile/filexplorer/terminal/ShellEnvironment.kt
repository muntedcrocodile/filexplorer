// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption

/** How to start a prepared [LocalShell]. The first argument starts with "-" for a login shell. */
internal class ShellEnvironment(
    val executable: File,
    val argv: List<String>,
    variables: Map<String, String>,
    /** Where the shell looks for directory requests. Null if it has no folder sync. */
    val requestFile: File? = null,
    /** Set if the shell sees other paths than the app. */
    val paths: LinuxPaths? = null,
    /** What PRoot runs. */
    private val command: List<String> = emptyList(),
) {
    /** The arguments for a shell that starts in [dir], a folder of the phone. */
    fun argv(dir: String): List<String> {
        if (paths == null) return argv
        val home = environment.first { it.startsWith("HOME=") }.removePrefix("HOME=")
        return argv + listOf("-w", paths.inside(dir) ?: home) + command
    }

    val environment: List<String> = variables.map { (k, v) -> "$k=$v" }
}

/** Files and variables that every local shell needs. */
internal object ShellFiles {
    private const val TAG = "FXTerminal"
    private const val TERMINFO_ASSET = "filexplorer-shell/terminfo"
    private const val INHERIT_DENY = "PATH HOME SHELL TERM TERMINFO ZDOTDIR LANG LC_ALL TMPDIR COLORTERM PWD OLDPWD"

    fun program(libraries: File, name: String): File {
        val exe = File(libraries, name)
        if (!exe.isFile) throw IOException("packaged program missing: $exe")
        if (!exe.canExecute()) throw IOException("packaged program not executable: $exe")
        return exe
    }

    fun home(context: Context): File = dir(File(context.filesDir, "home"))

    fun environment(context: Context, home: File, shell: File): MutableMap<String, String> {
        val terminfo = File(context.filesDir, "terminfo")
        copyTerminfo(context, terminfo)
        val deny = INHERIT_DENY.split(' ').toSet()
        val env = LinkedHashMap<String, String>()
        // Inherit ANDROID_*, BOOTCLASSPATH etc. so toybox, am, pm and cmd work.
        for ((k, v) in System.getenv()) if (k !in deny && '=' !in k) env[k] = v
        env["HOME"] = home.absolutePath
        env["TERM"] = "xterm-256color"
        env["TERMINFO"] = terminfo.absolutePath
        env["COLORTERM"] = "truecolor"
        env["SHELL"] = shell.absolutePath
        env["PATH"] = "/system/bin:/system/xbin"
        env["LANG"] = "C.UTF-8"
        env["TMPDIR"] = dir(ShellTemp.android(context.cacheDir)).absolutePath
        return env
    }

    fun dir(f: File): File {
        // Another thread, such as the warm-up, can create it at the same time.
        if (!f.isDirectory && !f.mkdirs() && !f.isDirectory) throw IOException("cannot create $f")
        return f
    }

    /** Makes [link] point to [target], replacing a link to an older place. */
    fun link(target: File, link: File) {
        try {
            if (Files.isSymbolicLink(link.toPath()) && Os.readlink(link.path) == target.path) return
            val tmp = File(link.parentFile, link.name + ".tmp")
            tmp.delete()
            Os.symlink(target.path, tmp.path)
            Os.rename(tmp.path, link.path)
        } catch (e: ErrnoException) {
            throw IOException("cannot link $link", e)
        }
    }

    fun copyAsset(context: Context, asset: String, target: File) =
        writeAtomically(target, context.assets.open(asset).use { it.readBytes() })

    /**
     * For files that belong to the user: never touches one that exists, not even a broken link, and
     * puts nothing else beside it. [scratch] is a folder of the app.
     */
    fun writeOnce(target: File, bytes: ByteArray, scratch: File) {
        if (Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val fresh = File.createTempFile("new-", null, dir(scratch))
        try {
            fresh.writeBytes(bytes)
            // Without an option this refuses an existing target.
            Files.move(fresh.toPath(), target.toPath())
        } catch (_: FileAlreadyExistsException) {
            // It is the user's.
        } finally {
            fresh.delete()
        }
    }

    /** For the app's own files. A link in the place of [target] is replaced, never followed. */
    fun writeAtomically(target: File, bytes: ByteArray) {
        if (target.isFile && !Files.isSymbolicLink(target.toPath()) && target.length() == bytes.size.toLong() &&
            target.readBytes().contentEquals(bytes)) return
        // A new name each time, because two threads can write the same file.
        val fresh = File.createTempFile("new-", null, target.parentFile)
        try {
            fresh.writeBytes(bytes)
            if (!fresh.renameTo(target)) throw IOException("cannot replace $target")
        } finally {
            fresh.delete()
        }
    }

    private fun copyTerminfo(context: Context, dest: File) {
        fun copy(assetPath: String, out: File) {
            val children = context.assets.list(assetPath).orEmpty()
            if (children.isEmpty()) {
                val bytes = context.assets.open(assetPath).use { it.readBytes() }
                out.parentFile?.let { dir(it) }
                writeAtomically(out, bytes)
            } else {
                for (c in children) copy("$assetPath/$c", File(out, c))
            }
        }
        try {
            copy(TERMINFO_ASSET, dest)
        } catch (e: IOException) {
            // fish does not need it, only programs such as less.
            Log.w(TAG, "terminfo copy failed: ${e.message}")
        }
    }
}
