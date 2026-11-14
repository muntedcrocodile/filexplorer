// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException

/** Files and environment for the packaged local zsh. */
internal class ShellEnvironment private constructor(
    val executable: File,
    val home: File,
    val environment: List<String>,
) {
    val argv: List<String> = listOf("-zsh", "-i") // login + interactive

    companion object {
        private const val TAG = "FXTerminal"
        private const val SHELL_LIBRARY = "libfilexplorer_zsh.so"
        private const val TERMINFO_ASSET = "filexplorer-shell/terminfo"
        private const val INHERIT_DENY = "PATH HOME SHELL TERM TERMINFO ZDOTDIR LANG LC_ALL TMPDIR COLORTERM PWD OLDPWD"

        /**
         * Prepares HOME, ZDOTDIR (startup file rewritten on every call), the private
         * TERMINFO copy, and the environment. Small, fast file IO.
         */
        @Throws(IOException::class)
        fun prepare(context: Context): ShellEnvironment {
            val exe = File(context.applicationInfo.nativeLibraryDir, SHELL_LIBRARY)
            if (!exe.isFile) throw IOException("packaged shell missing: $exe")
            if (!exe.canExecute()) throw IOException("packaged shell not executable: $exe")
            val files = context.filesDir
            val home = dir(File(files, "home"))
            val zdot = dir(File(files, "zsh"))
            val terminfo = File(files, "terminfo")
            writeAtomically(File(zdot, ".zshrc"), context.assets.open(ZshIntegration.ZSHRC_ASSET).use { it.readBytes() })
            copyTerminfo(context, terminfo)

            val deny = INHERIT_DENY.split(' ').toSet()
            val env = LinkedHashMap<String, String>()
            // Inherit ANDROID_*, BOOTCLASSPATH etc. so toybox, am, pm and cmd work.
            for ((k, v) in System.getenv()) if (k !in deny && '=' !in k) env[k] = v
            env["HOME"] = home.absolutePath
            env["ZDOTDIR"] = zdot.absolutePath
            env["TERM"] = "xterm-256color"
            env["TERMINFO"] = terminfo.absolutePath
            env["COLORTERM"] = "truecolor"
            env["SHELL"] = exe.absolutePath
            env["PATH"] = "/system/bin:/system/xbin"
            env["LANG"] = "C.UTF-8"
            env["TMPDIR"] = dir(context.cacheDir).absolutePath
            env[ZshIntegration.SYNC_ENV] = "1"
            return ShellEnvironment(exe, home, env.map { (k, v) -> "$k=$v" })
        }

        private fun dir(f: File): File {
            if (!f.isDirectory && !f.mkdirs()) throw IOException("cannot create $f")
            return f
        }

        private fun writeAtomically(target: File, bytes: ByteArray) {
            if (target.isFile && target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) return
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(target)) throw IOException("cannot replace $target")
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
                // The shell's static ncurses has a compiled-in xterm-256color fallback.
                Log.w(TAG, "terminfo copy failed: ${e.message}")
            }
        }
    }
}
