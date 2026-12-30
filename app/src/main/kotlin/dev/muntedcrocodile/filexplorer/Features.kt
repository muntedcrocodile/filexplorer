// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.content.Context

/**
 * Feature registration hook. Each feature package (archive, remote, editor, ...) registers its
 * FileSystem backends and JobKinds here, before JobManager starts and recovers jobs.
 */
object Features {
    fun registerAll(context: Context) {
        dev.muntedcrocodile.filexplorer.ops.Operations.register()
        dev.muntedcrocodile.filexplorer.ui.FeatureScreens.wireTerminal()
        dev.muntedcrocodile.filexplorer.terminal.TerminalRegistry.start(context)
        dev.muntedcrocodile.filexplorer.archive.Archives.register(context)
        dev.muntedcrocodile.filexplorer.remote.Remote.register(context)
        dev.muntedcrocodile.filexplorer.remote.RemoteNotes.fallback = {
            dev.muntedcrocodile.filexplorer.ui.AppState.show(it)
        }
    }
}
