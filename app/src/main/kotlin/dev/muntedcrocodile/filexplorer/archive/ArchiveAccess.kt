// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lets a job read the archives its user has open in a tab. The tab's staged copies and passwords are
 * given to that one job when the user starts it, and only for the archives it reads. They stay with
 * the job until it ends, whatever happens to the tab. Copies survive a restart. Passwords are kept in
 * memory only, so a job that needs one after a restart asks for it.
 */
object ArchiveAccess {
    private const val VERSIONS = "archives"

    /** By running job: the version of each archive that the user started it for. */
    private val versions = ConcurrentHashMap<String, Map<Location, String>>()

    /** The archives that have to be read to read [sources], outermost first. */
    private fun containersOf(sources: List<Location>): List<Location> =
        sources.mapNotNull { (it as? Location.Archive)?.container }.distinct()
            .flatMap { container -> generateSequence(container) { (it as? Location.Archive)?.container }.toList().asReversed() }
            .distinct()

    /**
     * Submits a job that reads [sources], which the user chose in the tab [tabId]. [submit] gets the
     * job's ID. The versions of the archives are saved in [spec], unless the job records its own.
     */
    internal suspend fun start(
        tabId: String?, sources: List<Location>, spec: JSONObject, recordVersions: Boolean = true,
        submit: suspend (id: String) -> String,
    ): String = begin(sources, { give -> if (tabId != null) ArchivePasswords.withTab(tabId) { give() } }, { containers ->
        if (recordVersions) spec.put(VERSIONS, versionList(observe(containers)))
    }, submit)

    /** As above, with what [hold] keeps for [note]. The archives must still have the [accepted] versions. */
    internal suspend fun start(
        note: String, accepted: Map<Location, String>, sources: List<Location>, spec: JSONObject,
        submit: suspend (id: String) -> String,
    ): String = begin(sources, { give -> ArchivePasswords.withJob(note) { give() } }, { containers ->
        val now = observe(containers)
        for (container in containers) if (now[container] != accepted[container])
            throw FsException(FsError.INVALID, "${container.name} changed. Choose Paste again.")
        spec.put(VERSIONS, versionList(now))
    }, submit)

    /** [lend] calls its argument as the owner whose passwords and copies the job gets. */
    private suspend fun begin(
        sources: List<Location>, lend: suspend (() -> Unit) -> Unit, record: (List<Location>) -> Unit,
        submit: suspend (id: String) -> String,
    ): String {
        val id = UUID.randomUUID().toString()
        val containers = containersOf(sources)
        if (containers.isEmpty()) return submit(id)
        var submitted = false
        try {
            withContext(Dispatchers.IO) {
                lend { give(containers, id) }
                ArchivePasswords.withJob(id) { record(containers) }
            }
            // The queue may keep a job whose submitter is cancelled, so wait for its answer.
            return withContext(NonCancellable) { submit(id).also { submitted = true } }
        } finally {
            if (!submitted) withContext(NonCancellable + Dispatchers.IO) { release(id) }
        }
    }

    private fun give(containers: List<Location>, to: String) {
        ArchivePasswords.give(containers, to)
        ArchiveStaging.give(containers, to)
    }

    private fun observe(containers: List<Location>): Map<Location, String> = containers.associateWith { container ->
        try {
            ArchiveStaging.resolve(container).use { it.version }
        } catch (e: FsException) {
            val name = ArchiveErrors.stagingNeeded(e)?.name ?: throw e
            throw FsException(FsError.INVALID, "The copy of $name is gone, or the archive changed. Open the archive again.", e)
        }
    }

    private fun versionList(versions: Map<Location, String>) = JSONArray(versions.map { (container, version) ->
        JSONObject().put("container", container.toJson()).put("version", version)
    })

    /** Owner names of noted items. A copy they hold must not outlive the process, see [ArchiveStaging.init]. */
    internal const val NOTE = "note-"

    /**
     * Keeps the passwords and copies that the tab [tabId] has for [items] under the name [note], until
     * [release]. Returns the versions of the archives.
     */
    internal suspend fun hold(tabId: String, note: String, items: List<Location>): Map<Location, String> {
        val containers = containersOf(items)
        if (containers.isEmpty()) return emptyMap()
        ArchivePasswords.withTab(tabId) { give(containers, note) }
        return ArchivePasswords.withJob(note) { observe(containers) }
    }

    /** The versions now of the archives that [item] is in, read with what [note] holds. */
    internal suspend fun versions(note: String, item: Location): Map<Location, String> =
        ArchivePasswords.withJob(note) { observe(containersOf(listOf(item))) }

    /** Runs a job that reads [sources] with what [start] gave it. */
    internal suspend fun reading(spec: JSONObject, ctx: JobContext, sources: List<Location>, block: suspend () -> Unit) {
        if (containersOf(sources).isEmpty()) return block()
        val saved = spec.optJSONArray(VERSIONS) ?: JSONArray() // none from before this was recorded
        versions[ctx.id] = (0 until saved.length()).map(saved::getJSONObject)
            .associate { Location.fromJson(it.getJSONObject("container")) to it.getString("version") }
        try {
            ArchivePasswords.withJob(ctx.id, block)
        } finally {
            versions.remove(ctx.id)
        }
    }

    /** The version of [container] that [job] has to read, or null if it may read any. */
    internal fun version(job: String, container: Location): String? = versions[job]?.get(container)

    /**
     * Asks for each password that is needed to read [members] and that the job doesn't have, or has
     * wrong. Call it before writing anything. Reading the members reports every other problem.
     */
    internal suspend fun unlock(ctx: JobContext, members: List<Location>) {
        for ((container, paths) in members.filterIsInstance<Location.Archive>().groupBy({ it.container }, { it.path })) {
            while (true) {
                ctx.checkpoint()
                val needed = missingPassword(container, paths) ?: break
                val answer = try {
                    ArchivePasswords.await(ctx, needed.container, needed.wrongPassword)
                } catch (e: FsException) {
                    // The answer expired while the job waited for its turn.
                    if (ArchiveErrors.passwordNeeded(e) == null) throw e
                    continue
                }
                answer.usePassword { ArchivePasswords.keep(needed.container, it!!, ctx.id) }
            }
        }
    }

    private fun missingPassword(container: Location, paths: List<String>): PasswordNeeded? = try {
        ArchivePasswords.get(container).usePassword { password ->
            val index = ArchiveFileSystem.open(container, password).use { it.index }
            when {
                paths.none { encrypted(index.nodes[it]) } -> null
                password == null -> PasswordNeeded(container, false)
                ArchiveFileSystem.checkPassword(archiveRootOf(container), password) -> null
                else -> PasswordNeeded(container, true)
            }
        }
    } catch (e: FsException) {
        if (e.cause is InvalidCheckpoint) throw e
        ArchiveErrors.passwordNeeded(e)
    } catch (_: IOException) {
        null
    }

    private fun encrypted(selected: Node?): Boolean {
        val open = ArrayDeque(listOfNotNull(selected))
        while (true) {
            val node = open.removeLastOrNull() ?: return false
            if (node.member?.let { it.encrypted && it.type != EntryType.DIRECTORY } == true) return true
            open.addAll(node.children.values)
        }
    }

    /** Overwrites the passwords [job] was given and lets go of its copies. */
    internal fun release(job: String) {
        ArchivePasswords.release(job)
        ArchiveStaging.release(job)
    }
}
