package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.util.ArrayDeque

/** Serial breadth-first live traversal. No protocol clients, user-file paths or mutable global queue.
 * Success carries a summary: complete=false is never an exhaustive no-match. Cancellation propagates. */
class SearchService(private val workspace: FileWorkspace) {
    /** Own mutable caller sets before the first dispatch; both entry points use the same snapshot. */
    private fun frozen(request: SearchRequest): SearchRequest {
        val types = request.filters.types?.let { supplied ->
            val copy = linkedSetOf<EntryType>(); val iterator = supplied.iterator(); var count = 0
            while (iterator.hasNext()) { require(count++ < EntryType.entries.size); val type = iterator.next(); require(type in EntryType.entries); copy += type }
            java.util.Collections.unmodifiableSet(copy)
        }
        val name = when (val value = request.name) { is NameQuery.Literal -> value.copy(); is NameQuery.Glob -> value.copy(); is NameQuery.Regex -> value.copy() }
        val content = request.content?.let { it.copy(permission = when (val permission = it.permission) {
            ContentPermission.LocalOnly -> permission; is ContentPermission.AllowRemoteCost -> permission.copy()
        }) }
        return request.copy(name = name, filters = request.filters.copy(types = types), content = content, limits = request.limits.copy())
    }
    suspend fun search(request: SearchRequest, emit: suspend (SearchEvent) -> Unit): Outcome<SearchSummary> {
        val owned = try { frozen(request) } catch (_: IllegalArgumentException) { return invalid() }
            catch (_: java.util.ConcurrentModificationException) { return invalid() }
        return searchOwned(null, owned, emit)
    }
    /** A chosen root observation, NOT a held/atomic directory binding or immutable tree snapshot. */
    suspend fun search(root: SourceObject, request: SearchRequest, emit: suspend (SearchEvent) -> Unit): Outcome<SearchSummary> {
        val selected = root.copy()
        val owned = try { frozen(request) } catch (_: IllegalArgumentException) { return invalid() }
            catch (_: java.util.ConcurrentModificationException) { return invalid() }
        if (selected.location != owned.root) return invalid()
        return searchOwned(selected, owned, emit)
    }
    private fun invalid() = Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid search query or limits"))
    private suspend fun searchOwned(root: SourceObject?, owned: SearchRequest, emit: suspend (SearchEvent) -> Unit): Outcome<SearchSummary> = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        try {
            Outcome.Success(Run(owned, NameMatcher(owned.name), emit, root).execute())
        } catch (e: SearchRejected) { Outcome.Failed(Failure(e.failure.code, "Search query or workspace operation unavailable", e.failure.location)) }
          catch (e: IllegalArgumentException) { invalid() }
          catch (e: ConsumerFailure) { throw e.cause!! }
    }
    private class Stop : Exception()
    private class ConsumerFailure(cause: Exception) : Exception(cause)
    private data class Pending(val source: ObservedObject, val depth: Int)
    private suspend fun <T> call(location: Location, action: suspend () -> Outcome<T>): Outcome<T> = try { action() }
        catch (e: java.io.IOException) { Outcome.Failed(Failure(FailureCode.IO, "Workspace IO failed", location)) }
        catch (e: SecurityException) { Outcome.Failed(Failure(FailureCode.DENIED, "Workspace access denied", location)) }
    private inner class Run(val request: SearchRequest, val matcher: NameMatcher, val sink: suspend (SearchEvent) -> Unit, val selectedRoot: SourceObject?) {
        val limits = request.limits
        val queue = ArrayDeque<Pending>()
        val addresses = HashSet<Location>(); val identities = HashSet<String>()
        var addressUnits = 0L; var items = 0L; var results = 0L; var directories = 0; var contentFiles = 0
        var contentBytes = 0L; var remoteBytes = 0L; var issues = 0L; var stopped = false
        suspend fun event(event: SearchEvent) {
            try { sink(event) } catch (e: CancellationException) { throw e } catch (e: Exception) { throw ConsumerFailure(e) }
        }
        suspend fun issue(code: SearchIssueCode, location: Location, failure: Failure? = null) {
            issues++; event(SearchEvent.Incomplete(SearchIssue(code, location, failure?.let { Failure(it.code, "Workspace search operation incomplete", location) })))
        }
        fun summary() = SearchSummary(issues == 0L, items, results, directories, contentFiles, contentBytes, remoteBytes, issues)
        fun units(location: Location, depth: Int = 0): Long {
            if (depth > 16) return Long.MAX_VALUE / 2
            return when (location) {
                is Location.Local -> location.navigationPath.value.length.toLong()
                is Location.Document -> location.documentUri.length.toLong() + location.grantUri.length
                is Location.Remote -> location.path.value.length.toLong() + location.endpoint.id.value.length + location.endpoint.host.length + (location.endpoint.share?.length ?: 0) + 32
                is Location.Archive -> units(location.container, depth + 1) + location.memberPath.length
            }
        }
        fun sameContext(a: Location, b: Location): Boolean = when {
            a is Location.Local && b is Location.Local -> true
            a is Location.Remote && b is Location.Remote -> a.endpoint == b.endpoint
            a is Location.Document && b is Location.Document -> a.grantUri == b.grantUri && java.net.URI(a.documentUri).rawAuthority == java.net.URI(b.documentUri).rawAuthority
            else -> false
        }
        suspend fun enqueue(entry: DirectoryEntry, depth: Int) {
            if (entry.location in addresses || (entry.evidence.objectToken != null && entry.evidence.objectToken in identities)) {
                issue(SearchIssueCode.REPEATED_DIRECTORY, entry.location); return
            }
            if (depth > limits.maxDepth) { issue(SearchIssueCode.DEPTH_LIMIT, entry.location); return }
            if (addresses.size >= limits.maxDirectories) { issue(SearchIssueCode.DIRECTORY_LIMIT, entry.location); return }
            if (queue.size >= limits.maxPendingDirectories) { issue(SearchIssueCode.PENDING_LIMIT, entry.location); return }
            val evidence = entry.evidence
            val cost = units(entry.location) + (evidence.objectToken?.length ?: 0) + (evidence.revisionToken?.length ?: 0) +
                ((evidence.sizeBytes as? Metadata.Synthetic)?.explanation?.length ?: 0) +
                ((evidence.modified as? Metadata.Synthetic)?.explanation?.length ?: 0) + 64
            if (cost > limits.maxTrackedAddressUnits - addressUnits) { issue(SearchIssueCode.ADDRESS_MEMORY_LIMIT, entry.location); return }
            addresses += entry.location; entry.evidence.objectToken?.let(identities::add); addressUnits += cost
            // Retain only exact address/evidence, not full directory metadata/raw display names.
            queue.addLast(Pending(ObservedObject(entry.location, evidence), depth))
        }
        fun changed(actual: ObjectEvidence, expected: ObjectEvidence): Boolean =
            if (expected.objectToken != null && expected.revisionToken != null)
                actual.objectToken != expected.objectToken || actual.revisionToken != expected.revisionToken
            else actual != expected
        fun directoryChanged(location: Location, actual: ObjectEvidence, expected: ObjectEvidence): Boolean =
            if (selectedRoot != null && location == selectedRoot.location) actual != expected else changed(actual, expected)
        suspend fun execute(): SearchSummary {
            if (request.root is Location.Archive) issue(SearchIssueCode.INVALID_ROOT, request.root)
            else when (val root = call(request.root) { workspace.inspect(request.root) }) {
                is Outcome.Failed -> issue(SearchIssueCode.ACCESS_OR_LISTING, request.root, root.failure)
                is Outcome.Success -> {
                    if (selectedRoot != null && (root.value.location != selectedRoot.location || root.value.evidence != selectedRoot.expected))
                        throw SearchRejected(Failure(FailureCode.CHANGED, "Chosen search root changed", request.root))
                    if (root.value.location == request.root && root.value.metadata.type is Metadata.Reported && root.value.metadata.type.valueOrNull() == EntryType.DIRECTORY)
                        enqueue(if (selectedRoot == null) root.value else root.value.copy(evidence = selectedRoot.expected), 0)
                    else issue(SearchIssueCode.INVALID_ROOT, request.root)
                }
            }
            while (queue.isNotEmpty() && !stopped) {
                currentCoroutineContext().ensureActive(); yield()
                val pending = queue.removeFirst(); val directory = pending.source
                val current = when (val result = call(directory.location) { workspace.inspect(directory.location) }) {
                    is Outcome.Failed -> { issue(SearchIssueCode.ACCESS_OR_LISTING, directory.location, result.failure); continue }
                    is Outcome.Success -> result.value
                }
                if (current.location != directory.location || current.metadata.type !is Metadata.Reported || current.metadata.type.valueOrNull() != EntryType.DIRECTORY || directoryChanged(directory.location, current.evidence, directory.evidence)) {
                    issue(SearchIssueCode.CHANGED_SOURCE, directory.location); continue
                }
                directories++
                var emittedFailure: Failure? = null
                try {
                    val listed = call(directory.location) { workspace.list(directory.location) { listing ->
                        when (listing) {
                            is ListingEvent.Entries -> for (entry in listing.entries) {
                                currentCoroutineContext().ensureActive()
                                if (stopped) throw Stop()
                                if (items >= limits.maxItems) { issue(SearchIssueCode.ITEM_LIMIT, entry.location); stopped = true; throw Stop() }
                                items++
                                visit(entry, directory, pending.depth + 1)
                            }
                            is ListingEvent.Incomplete -> { emittedFailure = listing.failure; issue(SearchIssueCode.ACCESS_OR_LISTING, directory.location, listing.failure) }
                            is ListingEvent.Totals -> Unit
                        }
                    } }
                    if (listed is Outcome.Failed && listed.failure != emittedFailure) issue(SearchIssueCode.ACCESS_OR_LISTING, directory.location, listed.failure)
                } catch (e: Stop) { }
                when (val after = call(directory.location) { workspace.inspect(directory.location) }) {
                    is Outcome.Failed -> issue(SearchIssueCode.ACCESS_OR_LISTING, directory.location, after.failure)
                    is Outcome.Success -> if (after.value.location != directory.location || directoryChanged(directory.location, after.value.evidence, directory.evidence)) issue(SearchIssueCode.CHANGED_SOURCE, directory.location)
                }
            }
            return summary().also { event(SearchEvent.Finished(it)) }
        }
        suspend fun confirmedParent(address: Location, parent: ObservedObject): Boolean {
            if (address == parent.location) return true
            if (!sameContext(address, parent.location) || parent.evidence.objectToken == null || parent.evidence.revisionToken == null) return false
            // Prove a backend-reported alias (e.g. trailing-slash navigation), never normalize a display/path string.
            return when (val inspected = call(address) { workspace.inspect(address) }) {
                is Outcome.Failed -> false
                is Outcome.Success -> inspected.value.location == address && inspected.value.metadata.type is Metadata.Reported &&
                    inspected.value.metadata.type.valueOrNull() == EntryType.DIRECTORY && !changed(inspected.value.evidence, parent.evidence)
            }
        }
        suspend fun visit(entry: DirectoryEntry, parent: ObservedObject, depth: Int) {
            if (!sameContext(parent.location, entry.location)) { issue(SearchIssueCode.OUTSIDE_BOUNDARY, entry.location); return }
            when (val navigation = call(entry.location) { workspace.parent(entry.location) }) {
                is Outcome.Failed -> { issue(SearchIssueCode.OUTSIDE_BOUNDARY, entry.location, navigation.failure); return }
                is Outcome.Success -> {
                    val address = (navigation.value as? ParentNavigation.Available)?.location
                    if (address == null || !confirmedParent(address, parent)) { issue(SearchIssueCode.OUTSIDE_BOUNDARY, entry.location); return }
                }
            }
            val type = entry.metadata.type
            if (type is Metadata.Reported && type.value == EntryType.DIRECTORY) enqueue(entry, depth)
            else if (type !is Metadata.Reported) issue(SearchIssueCode.UNKNOWN_ENTRY_TYPE, entry.location)
            // A symbolic link is a candidate name, NEVER a traversal/content-read target.
            if (entry.rawName.length > limits.maxRawNameUnits) { issue(SearchIssueCode.OVERSIZED_NAME, entry.location); return }
            if (!matcher.matches(entry.rawName)) return
            val filter = request.filters.match(entry.metadata)
            if (filter.unknown) issue(SearchIssueCode.UNKNOWN_METADATA, entry.location)
            if (!filter.matched) return
            val content = if (request.content != null) {
                if (type !is Metadata.Reported || type.value != EntryType.REGULAR_FILE) return
                scan(entry, request.content) ?: return
            } else null
            if (results >= limits.maxResults) { issue(SearchIssueCode.RESULT_LIMIT, entry.location); stopped = true; throw Stop() }
            results++; event(SearchEvent.Match(SearchMatch(entry, filter.facts, content)))
        }
        suspend fun scan(entry: DirectoryEntry, query: LiteralContentQuery): ContentMatch? {
            val remote = entry.location !is Location.Local
            if (remote && query.permission !is ContentPermission.AllowRemoteCost) { issue(SearchIssueCode.CONTENT_PERMISSION, entry.location); return null }
            if (entry.evidence.objectToken == null || entry.evidence.revisionToken == null) { issue(SearchIssueCode.WEAK_CONTENT_EVIDENCE, entry.location); return null }
            if (contentBytes >= query.maxTotalBytes || (remote && remoteBytes >= (query.permission as ContentPermission.AllowRemoteCost).maxObservedBytes)) { issue(SearchIssueCode.CONTENT_BUDGET, entry.location); return null }
            if (contentFiles >= limits.maxContentFiles) { issue(SearchIssueCode.CONTENT_BUDGET, entry.location); return null }
            contentFiles++
            var fileBytes = 0L
            return try {
                val (offset, verified) = ContentScanner(workspace).scan(entry, query) { reader, buffer, offset, length ->
                    currentCoroutineContext().ensureActive()
                    val remoteRemaining = if (remote) (query.permission as ContentPermission.AllowRemoteCost).maxObservedBytes - remoteBytes else Long.MAX_VALUE
                    val allowed = minOf(length.toLong(), query.maxBytesPerFile - fileBytes, query.maxTotalBytes - contentBytes, remoteRemaining).toInt()
                    if (allowed <= 0) throw ContentProblem(SearchIssueCode.CONTENT_BUDGET, FailureCode.UNSUPPORTED)
                    val count = reader.read(buffer, offset, allowed)
                    if (count < -1 || count > allowed || count == 0) throw InvalidContentReadCount()
                    if (count > 0) {
                        fileBytes += count; contentBytes += count; if (remote) remoteBytes += count
                        event(SearchEvent.ContentProgress(entry.location, fileBytes, contentBytes, remoteBytes))
                    }
                    count
                }
                offset?.let { ContentMatch(it, fileBytes, if (remote) fileBytes else 0, verified) }
            } catch (_: InvalidContentReadCount) {
                stopped = true
                issue(SearchIssueCode.CONTENT_READ, entry.location, Failure(FailureCode.IO, "Content reader contract violation; traversal stopped", entry.location)); null
            } catch (e: ContentProblem) { issue(e.issue, entry.location, Failure(e.failureCode, "Content search incomplete", entry.location)); null }
              catch (e: SearchRejected) { issue(if (e.failure.code == FailureCode.CHANGED) SearchIssueCode.CHANGED_SOURCE else SearchIssueCode.CONTENT_READ, entry.location, e.failure); null }
              catch (e: java.nio.charset.CharacterCodingException) { issue(SearchIssueCode.CONTENT_ENCODING, entry.location); null }
              catch (e: java.io.IOException) { issue(SearchIssueCode.CONTENT_READ, entry.location); null }
              catch (e: SecurityException) { issue(SearchIssueCode.CONTENT_READ, entry.location, Failure(FailureCode.DENIED, "Content access denied")); null }
        }
    }
}
