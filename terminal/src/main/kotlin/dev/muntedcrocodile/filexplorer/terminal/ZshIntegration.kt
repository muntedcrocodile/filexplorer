// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

/**
 * The packaged zsh startup file (asset [ZSHRC_ASSET]) implements the directory-sync side
 * of [ShellProtocol] with standard zsh features: a `chpwd`/`precmd` report and a
 * `zle -F` request handler that only changes directory at an idle primary prompt with
 * an empty command line. The app copies it to `$ZDOTDIR/.zshrc` on every launch.
 *
 * Host-tested end to end by `terminal/tools/zsh_sync_host_test.py`.
 */
object ZshIntegration {
    /** Asset path of the startup file inside the APK. */
    const val ZSHRC_ASSET = "filexplorer-terminal/zshrc"

    /** Set to "1" in the shell's environment when fds 3/4 carry the side channel. */
    const val SYNC_ENV = "FILEXPLORER_SYNC"
}
