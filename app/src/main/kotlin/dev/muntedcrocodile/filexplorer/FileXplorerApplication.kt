package dev.muntedcrocodile.filexplorer

import android.app.Application
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.ui.WorkspaceScreenModel

/** Construction only. No automatic runtime opening, listing, command, grant or connection.
 * Android does not guarantee onTerminate; durable journals handle process loss separately. */
class FileXplorerApplication : Application() {
    lateinit var runtime: ApplicationRuntimeOwner; private set
    val screens by lazy { WorkspaceScreenModel(runtime) }
    val editorScreens by lazy { dev.muntedcrocodile.filexplorer.editor.EditorScreenModel(runtime) }
    val searchScreens by lazy { dev.muntedcrocodile.filexplorer.search.SearchScreenModel(runtime) }
    val connectionScreens by lazy { dev.muntedcrocodile.filexplorer.connections.ConnectionScreenModel(runtime) }
    val archiveScreens by lazy { dev.muntedcrocodile.filexplorer.archive.ArchiveScreenModel(runtime) }
    lateinit var access: PlatformAccess; private set
    override fun onCreate() {
        super.onCreate()
        runtime = ApplicationRuntimeOwner(RuntimeAssembly.android(this))
        access = PlatformAccess(this)
    }
}
