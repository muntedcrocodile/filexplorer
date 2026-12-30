// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import org.json.JSONObject

/**
 * Saves only what changed. The job queue compares the whole state for a save without paths, so a map
 * with a record of every extracted file would make each file slower than the one before.
 *
 * Changes to [maps] go through [put]. Everything else in the state is small and compared every time.
 * A map that grew in another way, the first save and any save after a failed one compare everything.
 */
internal class ChangedSaves(private val ctx: JobContext, private val maps: Set<String>) : JobContext by ctx {
    private val changed = LinkedHashSet<List<String>>()
    private val sizes = HashMap<String, Int>()
    private var saved: Set<String>? = null

    /** Null when [map] is absent or no longer a map. */
    private fun map(name: String): JSONObject? = state.optJSONObject(name)

    fun put(map: String, key: String, value: Any) {
        val target = map(map) ?: JSONObject().also { state.put(map, it); saved = null }
        if (!target.has(key)) sizes[map] = (sizes[map] ?: 0) + 1
        target.put(key, value)
        changed.add(listOf(map, key))
    }

    /** For a change that [put] does not cover. */
    fun saveAll() {
        saved = null
        saveState()
    }

    override fun saveState() = save { paths -> if (paths == null) ctx.saveState() else ctx.saveState(*paths) }

    override fun commit(result: ItemResult) = save { paths -> if (paths == null) ctx.commit(result) else ctx.commit(result, *paths) }

    // [write] gets the changed paths, or null to compare the whole state.
    private inline fun save(write: (Array<List<String>>?) -> Unit) {
        val before = saved
        saved = null // until this save has succeeded
        val keys = state.keys().asSequence().toHashSet()
        if (before == null || maps.any { (map(it)?.length() ?: 0) != (sizes[it] ?: 0) || (it in keys) != (it in before) }) write(null)
        else write(((keys + before - maps).map { listOf(it) } + changed).toTypedArray())
        changed.clear()
        for (name in maps) sizes[name] = map(name)?.length() ?: 0
        saved = keys
    }
}
