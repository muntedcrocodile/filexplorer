// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.app.Application
import dev.muntedcrocodile.filexplorer.fs.DocumentFileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.LocalFileSystem
import dev.muntedcrocodile.filexplorer.jobs.JobManager

class FileXplorerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        FileSystems.register(LocalFileSystem)
        FileSystems.register(DocumentFileSystem(contentResolver))
        Features.registerAll(this)
        JobManager.start(this)
    }

    companion object {
        lateinit var instance: FileXplorerApp
            private set
    }
}
