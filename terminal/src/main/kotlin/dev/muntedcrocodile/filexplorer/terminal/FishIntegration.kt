// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

/**
 * The packaged fish startup file (asset [CONFIG_ASSET]) implements the directory-sync side of
 * [ShellProtocol]. fish cannot watch or read the request pipe, so the app puts the newest
 * request into a file and [RequestWaker] sends SIGURG. fish applies it only at an idle primary
 * prompt with an empty command line.
 *
 * Host-tested end to end by `terminal/tools/fish_sync_host_test.py`.
 */
object FishIntegration {
    /** Asset path of the startup file inside the APK. */
    const val CONFIG_ASSET = "filexplorer-terminal/filexplorer.fish"

    /** Set to "1" in the shell's environment when fd 4 carries its reports. */
    const val SYNC_ENV = "FILEXPLORER_SYNC"

    /** Path of the file with the newest request, see [LocalPtyTransport]. */
    const val REQUESTS_ENV = "FILEXPLORER_REQUESTS"

    /** Path of atuin's hooks for fish. Unset when atuin is missing. */
    const val ATUIN_ENV = "FILEXPLORER_ATUIN"
}
