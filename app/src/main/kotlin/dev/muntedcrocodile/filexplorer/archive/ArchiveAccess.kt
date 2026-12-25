// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Location
import java.util.UUID
import org.json.JSONObject

/** Starts jobs that read archive members. */
object ArchiveAccess {
    /** Submits a job that reads [sources], which the user chose in the tab [tabId]. [submit] gets the job's ID. */
    internal suspend fun start(
        tabId: String?, sources: List<Location>, spec: JSONObject, submit: suspend (id: String) -> String,
    ): String = submit(UUID.randomUUID().toString())
}
