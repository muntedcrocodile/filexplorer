// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.UUID

/** One program that can be the local shell. A tab uses the first of [ALL] that starts. */
internal abstract class LocalShell(val name: String) {
    /** Writes the startup files and returns how to start the shell. Small, fast file IO. */
    @Throws(IOException::class)
    abstract fun prepare(context: Context): ShellEnvironment

    /** False if [makeReady] has long work to do first. */
    open fun ready(context: Context): Boolean = true

    /** Long file IO, away from the main thread. */
    @Throws(IOException::class)
    open fun makeReady(context: Context) = Unit

    /** Something the user should know before the prompt. */
    open fun notice(context: Context): String? = null

    data object Fish : LocalShell("fish") {
        private const val LIBRARY = "libfilexplorer_fish.so"
        private const val ATUIN_LIBRARY = "libfilexplorer_atuin.so"
        private const val ATUIN_HOOKS = "filexplorer-atuin/atuin.fish"

        private var cleaned = false

        // enter_accept: Enter puts the command on the line, where it can still be changed.
        private const val ATUIN_CONFIG = """# Settings of atuin, the history search. FileXplorer writes this file once. Change what you like.
# The history is plain text in this home folder. This build of atuin cannot send it anywhere.
auto_sync = false
update_check = false
enter_accept = false
# The title and key help do not fit on a narrow screen.
show_help = false

[daemon]
enabled = false
"""

        // Also called ahead of the first terminal, on another thread.
        @Synchronized
        override fun prepare(context: Context): ShellEnvironment {
            val libraries = File(context.applicationInfo.nativeLibraryDir)
            val exe = ShellFiles.program(libraries, LIBRARY)
            val home = ShellFiles.home(context)
            val fish = File(context.filesDir, "fish")
            val bin = ShellFiles.dir(File(fish, "bin"))
            // fish reads this folder before the user's own config.fish.
            val share = File(fish, "share")
            val config = ShellFiles.dir(File(share, "fish/vendor_conf.d"))
            ShellFiles.copyAsset(context, FishIntegration.CONFIG_ASSET, File(config, "filexplorer.fish"))
            // The library folder moves with every update of the app, so the links are checked each time.
            ShellFiles.link(exe, File(bin, "fish"))

            val env = ShellFiles.environment(context, home, exe)
            env["PATH"] = bin.absolutePath + ":" + env["PATH"]
            env["XDG_DATA_DIRS"] = share.absolutePath
            env.remove(FishIntegration.ATUIN_ENV)
            val requests = ShellFiles.dir(File(fish, "requests"))
            if (!cleaned) {
                // Left behind when Android ended the app. Its shells ended with it.
                requests.listFiles()?.forEach { it.delete() }
                cleaned = true
            }
            val requestFile = File(requests, UUID.randomUUID().toString())
            env[FishIntegration.REQUESTS_ENV] = requestFile.absolutePath
            // The shell also starts without its history search.
            try {
                ShellFiles.link(ShellFiles.program(libraries, ATUIN_LIBRARY), File(bin, "atuin"))
                val hooks = File(fish, "atuin.fish")
                ShellFiles.copyAsset(context, ATUIN_HOOKS, hooks)
                val settings = ShellFiles.dir(File(home, ".config/atuin"))
                ShellFiles.writeOnce(File(settings, "config.toml"), ATUIN_CONFIG.toByteArray())
                env[FishIntegration.ATUIN_ENV] = hooks.absolutePath
            } catch (e: IOException) {
                Log.w("FXTerminal", "no history search: ${e.message}")
            }
            return ShellEnvironment(exe, listOf("-fish", "-i"), env, requestFile)
        }
    }

    /** Only for when fish cannot start. */
    data object Zsh : LocalShell("zsh") {
        private const val LIBRARY = "libfilexplorer_zsh.so"

        override fun prepare(context: Context): ShellEnvironment {
            val exe = ShellFiles.program(File(context.applicationInfo.nativeLibraryDir), LIBRARY)
            val zdot = ShellFiles.dir(File(context.filesDir, "zsh"))
            ShellFiles.copyAsset(context, ZshIntegration.ZSHRC_ASSET, File(zdot, ".zshrc"))
            val env = ShellFiles.environment(context, ShellFiles.home(context), exe)
            env["ZDOTDIR"] = zdot.absolutePath
            return ShellEnvironment(exe, listOf("-zsh", "-i"), env)
        }
    }

    companion object {
        /** In the order they are tried. Computed late, because the objects belong to this class. */
        val ALL: List<LocalShell> by lazy { listOf(Fish, Zsh) }
    }
}
