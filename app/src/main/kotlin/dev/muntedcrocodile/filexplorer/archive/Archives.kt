// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import android.content.Context
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File

object Archives {
    fun register(context: Context) {
        ArchiveStaging.init(File(context.cacheDir, "archive-staging"))
        FileSystems.register(ArchiveFileSystem)
        JobManager.register(ExtractJob)
        JobManager.register(CreateJob)
        // Process lifetime, like the registered backend. Readers own their copies.
        CoroutineScope(Dispatchers.Default).launch {
            var owners = emptySet<String>()
            Workspace.state.collect { workspace ->
                val current = workspace.tabs.mapTo(HashSet()) { it.id }
                (owners - current).forEach(ArchivePasswords::closeTab)
                owners = current
            }
        }
    }

    /** Call it after the connections are registered and [JobManager] is started. Also removes what an earlier process left behind. */
    fun removeUnusedCopies() {
        // Read here and not in the coroutine, so that a wrong order always fails and not only sometimes.
        val journalRead = JobManager.loaded
        val connections = Remote.store.connections
        ArchiveStaging.connectionExists = { id ->
            // A list that could not be read is empty too, but says nothing about deleted connections.
            Remote.store.run { get(id) != null || (connections.value.isEmpty() && problem.value != null) }
        }
        CoroutineScope(Dispatchers.IO).launch {
            combine(Workspace.state.map { it.tabs }, connections, journalRead) { tabs, _, _ -> tabs }
                .collect { tabs -> ArchiveStaging.tabsAt(tabs.associate { it.id to it.location }) }
        }
    }
}

/** True for regular files whose name marks a supported archive (ZIP, 7z, TAR, TAR.GZ/TGZ, TAR.XZ/TXZ, TAR.BZ2). */
fun isArchive(entry: Entry): Boolean =
    (entry.type == EntryType.FILE || (entry.type == EntryType.SYMLINK && entry.targetType == EntryType.FILE)) &&
        ArchiveFormat.byName(entry.name) != null

/** The archive file that [location] is in, or [location] itself. */
internal fun containerOf(location: Location) = if (location is Location.Archive) location.container else location

/** [container] and each archive around it, outwards. */
internal fun nesting(container: Location) = generateSequence(container) { (it as? Location.Archive)?.container }

/**
 * The browsable root of an archive container: [location] is the archive file (local, document,
 * remote, or a member of another archive). An archive root passed in is returned unchanged.
 */
fun archiveRootOf(location: Location): Location.Archive =
    if (location is Location.Archive && location.path.isEmpty()) location else Location.Archive(location, "")
