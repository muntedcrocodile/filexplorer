package dev.muntedcrocodile.filexplorer

import android.app.Application
import dev.muntedcrocodile.filexplorer.runtime.*

/** Construction only. No automatic runtime opening, listing, command, grant or connection.
 * Android does not guarantee onTerminate; durable journals handle process loss separately. */
class FileXplorerApplication : Application() {
    lateinit var runtime: ApplicationRuntimeOwner; private set
    lateinit var access: PlatformAccess; private set
    override fun onCreate() {
        super.onCreate()
        runtime = ApplicationRuntimeOwner(RuntimeAssembly.android(this))
        access = PlatformAccess(this)
    }
}
