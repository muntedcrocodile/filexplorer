package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.asContextElement
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

/** Host contract backend: REAL isolated disk bytes/inodes, not mocked successful IO.
 * Does not establish Android Os/SAF behavior. Unsupported methods delegate to no-op-free SPI. */
internal class DiskBackend : StorageBackend by LocalStorageBackend() {
    override val id = "test-disk"
    var beforeList: (suspend (Location) -> Unit)? = null
    var incompleteList = false
    var listedDirectories = 0
    var beforeRead: (suspend (Location, Long) -> Unit)? = null
    var afterReadClose: (() -> Unit)? = null
    var afterPublish: (suspend (Location) -> Unit)? = null
    var beforeDelete: (suspend (SourceObject) -> Unit)? = null
    var afterDelete: (suspend () -> Unit)? = null
    var nativeNoReplaceHelper: Path? = null
    var beforeNoReplace: (() -> Unit)? = null
    var beforeRename: (suspend () -> Unit)? = null
    var beforeMode: (suspend () -> Unit)? = null
    var afterDirect: (suspend (String) -> Unit)? = null
    var refuseMetadata = false
    var supportModified = false
    var refuseResume = false
    var weakEvidence = false
    var weakDirectoryEvidence = false
    var sizeOverride: Long? = null
    var unknownSize = false
    var confirmDurability = true
    var failPublicationSync = false
    var resumedWrites = 0
    var inspections = 0
    var publications = 0
    var deletions = 0
    var renames = 0
    var modes = 0
    var owners = 0
    var links = 0
    fun path(location: Location) = mapped(original(location))
    fun location(path: Path) = Location.Local(AbsolutePath(unmap(path).toString()))
    private fun entry(location: Location): DirectoryEntry {
        val p = path(location)
        val a = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val e = ObjectEvidence(if (weakEvidence || (weakDirectoryEvidence && a.isDirectory)) null else a.fileKey().toString(),
            if (weakEvidence || (weakDirectoryEvidence && a.isDirectory)) null else "${Files.getAttribute(p, "unix:ctime", LinkOption.NOFOLLOW_LINKS)}:${a.size()}:${a.lastModifiedTime()}:${Files.getAttribute(p, "unix:nlink", LinkOption.NOFOLLOW_LINKS)}",
            Metadata.Reported(a.size()), Metadata.Reported(a.lastModifiedTime().toInstant()))
        return DirectoryEntry(location, original(location).fileName.toString(), EntryMetadata(type = Metadata.Reported(when {
            a.isSymbolicLink -> EntryType.SYMBOLIC_LINK; a.isDirectory -> EntryType.DIRECTORY; else -> EntryType.REGULAR_FILE
        }), mode = Metadata.Reported(PosixMode((Files.getAttribute(p, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int) and 0xFFF)),
            owner = Metadata.Reported(Principal((Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int).toLong(), null)),
            group = Metadata.Reported(Principal((Files.getAttribute(p, "unix:gid", LinkOption.NOFOLLOW_LINKS) as Int).toLong(), null)),
            symlinkTarget = if (a.isSymbolicLink) Metadata.Reported(Files.readSymbolicLink(p).toString()) else unknown(),
            sizeBytes = if (unknownSize) unknown() else sizeOverride?.let { Metadata.Reported(it) } ?: e.sizeBytes, modified = e.modified), e)
    }
    private fun validate(actual: ObjectEvidence, expected: ObjectEvidence) {
        check(actual.objectToken != null && expected.objectToken != null && actual.revisionToken != null && expected.revisionToken != null)
        if (actual.objectToken != expected.objectToken || actual.revisionToken != expected.revisionToken) throw Changed()
    }
    private class Changed : Exception()
    private inline fun <T> result(action: () -> T): Outcome<T> = try { Outcome.Success(action()) }
        catch (e: Changed) { Outcome.Failed(Failure(FailureCode.CHANGED, "Disk object changed")) }
        catch (e: FileAlreadyExistsException) { Outcome.Failed(Failure(FailureCode.CONFLICT, "Destination exists")) }
        catch (e: DirectoryNotEmptyException) { Outcome.Failed(Failure(FailureCode.CONFLICT, "Directory is not empty")) }
        catch (e: NoSuchFileException) { Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Disk object missing")) }
    override fun accepts(location: Location) = location is Location.Local
    override suspend fun parent(location: Location): Outcome<ParentNavigation> = Outcome.Success(original(location).parent?.let {
        ParentNavigation.Available(location(it))
    } ?: ParentNavigation.Boundary(BoundaryKind.FILESYSTEM_ROOT, "Fixture root"))
    override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = result { inspections++; entry(location) }
    override suspend fun capabilities(location: Location) = Outcome.Success(LocationCapabilities(mapOf(Capability.RESUME_WRITE to
        if (refuseResume) CapabilitySupport.Unavailable("No resume") else CapabilitySupport.Supported,
        Capability.CHMOD to if (refuseMetadata) CapabilitySupport.Unavailable("No metadata mutation") else CapabilitySupport.Supported,
        Capability.CHOWN to if (refuseMetadata) CapabilitySupport.Unavailable("No metadata mutation") else CapabilitySupport.Supported)))
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
        beforeList?.invoke(location); listedDirectories++
        Files.newDirectoryStream(path(location)).use { stream ->
            val batch = ArrayList<DirectoryEntry>(128)
            for (p in stream) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                batch += entry(location(p))
                if (batch.size == 128) { emit(ListingEvent.Entries(batch.toList())); batch.clear() }
            }
            if (batch.isNotEmpty()) emit(ListingEvent.Entries(batch.toList()))
        }
        if (incompleteList) emit(ListingEvent.Incomplete(Failure(FailureCode.DENIED, "Injected incomplete enumeration")))
        return Outcome.Success(Unit)
    }
    override suspend fun create(parent: Location, rawName: String, kind: CreationKind) = result {
        require(rawName.isNotBlank() && '/' !in rawName && rawName !in setOf(".", ".."))
        val p = path(parent).resolve(rawName)
        if (kind == CreationKind.DIRECTORY) Files.createDirectory(p) else Files.createFile(p)
        entry(location(p))
    }
    override suspend fun stage(parent: Location, operationId: String): Outcome<StagedObject> {
        val value = (create(parent, ".stage-${UUID.randomUUID()}", CreationKind.EMPTY_FILE) as Outcome.Success).value
        return Outcome.Success(StagedObject(id, operationId, value.location, value.evidence))
    }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> = result {
        expected?.let { validate(entry(location).evidence, it) }
        val file = RandomAccessFile(path(location).toFile(), "r"); file.seek(offset)
        object : ContentReader {
            var position = offset
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                beforeRead?.invoke(location, position)
                val n = file.read(buffer, offset, length); if (n > 0) position += n
                return n
            }
            override fun close() { file.close(); afterReadClose?.invoke() }
        }
    }
    override suspend fun openWrite(stage: StagedObject, resume: ResumePoint?): Outcome<ContentWriter> {
        if (resume != null && refuseResume) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Resume unsupported"))
        return result {
            val expected = resume?.expected ?: stage.initialEvidence
            validate(entry(stage.location).evidence, expected)
            val file = RandomAccessFile(path(stage.location).toFile(), "rw")
            try {
                val offset = resume?.offset ?: 0
                check(file.length() == offset)
                if (resume != null) {
                    val hash = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
                    while (true) { val n = file.read(buffer); if (n < 0) break; hash.update(buffer, 0, n) }
                    check(hash.digest().joinToString("") { "%02x".format(it) } == resume.prefixSha256.hex)
                    resumedWrites++
                }
                file.seek(offset)
                object : ContentWriter {
                    override suspend fun write(buffer: ByteArray, offset: Int, length: Int) { file.write(buffer, offset, length) }
                    override suspend fun checkpoint(): ObjectEvidence { file.fd.sync(); return entry(stage.location).evidence }
                    override fun close() = file.close()
                }
            } catch (e: Exception) { file.close(); throw e }
        }
    }
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: Location, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> {
        if (guarantee != MutationGuarantee.CHECKED) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Conditional unavailable"))
        val result = result {
            validate(entry(stage.location).evidence, expected)
            val target = path(parent).resolve(rawName)
            if (target == path(stage.location) || (destination is DestinationExpectation.Existing && destination.expected.objectToken == expected.objectToken))
                return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Stage publication cannot be a same-name/inode no-op"))
            when (destination) {
                DestinationExpectation.Absent -> Files.createLink(target, path(stage.location))
                is DestinationExpectation.Existing -> {
                    validate(entry(location(target)).evidence, destination.expected)
                    Files.move(path(stage.location), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
            }
            publications++
            if (failPublicationSync) return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Injected post-publication sync failure"))
            // Never fabricate durability: flush real file data and BOTH actual namespace directories.
            java.nio.channels.FileChannel.open(target, StandardOpenOption.READ).use { it.force(true) }
            for (directory in listOf(path(stage.location).parent, path(parent)).distinct()) {
                java.nio.channels.FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
            }
            val observed = entry(location(target))
            val proof = if (destination == DestinationExpectation.Absent) PublicationStage(stage, PublicationStageDisposition.RETAINED_ALIAS,
                ObservedObject(stage.location, entry(stage.location).evidence)) else PublicationStage(stage, PublicationStageDisposition.CONSUMED)
            MutationReceipt(observed, guarantee, if (confirmDurability) PublicationDurability.DATA_AND_NAMESPACE_SYNCED else PublicationDurability.NOT_CONFIRMED, if (reportPublicationProof) proof else null)
        }
        if (result is Outcome.Success) afterPublish?.invoke(result.value.observed!!.location)
        return result
    }
    var reportPublicationProof = true
    var beforeStageCleanup: (suspend () -> Unit)? = null
    var beforeStageUnlink: (() -> Unit)? = null
    var afterStageUnlink: (suspend () -> Unit)? = null
    var afterStageCleanup: (suspend () -> Unit)? = null
    var stageCleanups = 0
    var refuseStageCleanup = false
    var failStageCleanupSync = false
    var confirmCleanupDurability = true
    override suspend fun cleanupPublishedStage(stage: StagedObject, expectedAlias: ObjectEvidence, published: SourceObject,
        parent: DirectoryBinding, guarantee: MutationGuarantee): Outcome<MutationReceipt> {
        if (guarantee != MutationGuarantee.CHECKED || refuseStageCleanup) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "No supported alias cleanup"))
        return bound(parent) {
            beforeStageCleanup?.invoke()
            val alias = path(stage.location); val target = path(published.location)
            if (stage.backendId != id || stage.operationId.isBlank() || alias == target || alias.parent != path(parent.parent.location) || target.parent != path(parent.parent.location))
                return@bound Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Exact distinct owned alias/publication under chosen parent required"))
            if (stage.initialEvidence.objectToken != expectedAlias.objectToken || expectedAlias.objectToken != published.expected.objectToken)
                return@bound Outcome.Failed(Failure(FailureCode.CHANGED, "Not the owned published inode"))
            try { validate(entry(stage.location).evidence, expectedAlias); validate(entry(published.location).evidence, published.expected) }
            catch (_: Changed) { return@bound Outcome.Failed(Failure(FailureCode.CHANGED, "Alias/publication changed before cleanup")) }
            if (Files.isSymbolicLink(alias) || Files.isSymbolicLink(target) || !Files.isRegularFile(alias, LinkOption.NOFOLLOW_LINKS))
                return@bound Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Regular alias only"))
            java.nio.channels.FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { fd ->
                val links = Files.getAttribute(target, "unix:nlink") as Int
                beforeStageUnlink?.invoke()
                Files.newDirectoryStream(path(parent.parent.location)).use { stream ->
                    if (stream !is SecureDirectoryStream<Path>) return@bound Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Host requires file-only secure directory unlink"))
                    stream.deleteFile(alias.fileName)
                }; stageCleanups++
                afterStageUnlink?.invoke()
                if (failStageCleanupSync) return@bound Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Injected cleanup sync failure"))
                if (Files.getAttribute(target, "unix:nlink") != links - 1 || Files.exists(alias, LinkOption.NOFOLLOW_LINKS))
                    return@bound Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Cleanup namespace transition uncertain"))
                fd.force(true)
                java.nio.channels.FileChannel.open(path(parent.parent.location), StandardOpenOption.READ).use { it.force(true) }
                val observed = entry(published.location)
                if (observed.evidence.objectToken != published.expected.objectToken) return@bound Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Published object replaced"))
                afterStageCleanup?.invoke()
                Outcome.Success(MutationReceipt(observed, guarantee, if (confirmDurability && confirmCleanupDurability) PublicationDurability.DATA_AND_NAMESPACE_SYNCED else PublicationDurability.NOT_CONFIRMED))
            }
        }
    }
    override suspend fun delete(source: SourceObject, guarantee: MutationGuarantee): Outcome<MutationReceipt> {
        beforeDelete?.invoke(source)
        if (guarantee != MutationGuarantee.CHECKED) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Conditional unavailable"))
        val result = result { validate(entry(source.location).evidence, source.expected); Files.delete(path(source.location)); deletions++; MutationReceipt(null, guarantee) }
        if (result is Outcome.Success) afterDelete?.invoke()
        return result
    }
    override suspend fun rename(source: SourceObject, parent: Location, rawName: String, destination: DestinationExpectation,
        guarantee: MutationGuarantee): Outcome<MutationReceipt> {
        beforeRename?.invoke()
        if (guarantee != MutationGuarantee.CHECKED || (destination == DestinationExpectation.Absent && nativeNoReplaceHelper == null))
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Fixture has no conditional/no-replace rename"))
        if (destination == DestinationExpectation.Absent) return nativeRename(source, parent, rawName, guarantee)
        val result = result {
            require(rawName.isNotEmpty() && '/' !in rawName && rawName !in setOf(".", ".."))
            val target = path(parent).resolve(rawName)
            validate(entry(source.location).evidence, source.expected)
            validate(entry(location(target)).evidence, (destination as DestinationExpectation.Existing).expected)
            Files.move(path(source.location), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            renames++
            MutationReceipt(entry(location(target)), guarantee) // no durability claim for this direct fixture operation
        }
        if (result is Outcome.Success) afterDirect?.invoke("RENAME")
        return result
    }
    /** Optional actual production-C primitive for the bounded native rename regression suite.
     * Other fixture tests retain their original explicit unsupported capability. */
    private suspend fun nativeRename(source: SourceObject, parent: Location, rawName: String, guarantee: MutationGuarantee): Outcome<MutationReceipt> {
        val helper = nativeNoReplaceHelper!!
        require(Files.isExecutable(helper)) { "Prepare storage:compileNoReplaceHost before native jobs tests" }
        require(rawName.isNotEmpty() && '/' !in rawName && '\u0000' !in rawName && rawName !in setOf(".", ".."))
        val from = path(source.location); val to = path(parent).resolve(rawName)
        try { validate(entry(source.location).evidence, source.expected) }
        catch (_: Changed) { return Outcome.Failed(Failure(FailureCode.CHANGED, "Source changed before native rename")) }
        beforeNoReplace?.invoke() // precise check-to-syscall boundary; CHECKED cannot stop this race
        fun external(path: Path) = path.toString().replace("/proc/self/fd/", "/proc/${ProcessHandle.current().pid()}/fd/")
        val process = ProcessBuilder(helper.toString(), external(from.parent), from.fileName.toString(), external(path(parent)), rawName).start()
        if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly(); return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Native fixture reply uncertain"))
        }
        val reply = process.inputStream.use { String(it.readNBytes(32), Charsets.US_ASCII).trim().toIntOrNull() }
        val code = if (process.exitValue() != 0) FailureCode.AMBIGUOUS_OUTCOME else when (reply) {
            0 -> null; 1 -> FailureCode.CONFLICT; 2 -> FailureCode.UNSUPPORTED; 3 -> FailureCode.DENIED
            4 -> FailureCode.CHANGED; 5 -> FailureCode.INVALID_INPUT; else -> FailureCode.AMBIGUOUS_OUTCOME
        }
        if (code != null) return Outcome.Failed(Failure(code, "Actual native rename refused or uncertain"))
        renames++
        val observed = entry(location(to))
        if (observed.evidence.objectToken != source.expected.objectToken)
            return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Actual renamed identity differs from approved source"))
        afterDirect?.invoke("RENAME")
        return Outcome.Success(MutationReceipt(observed, guarantee)) // No durability claim from this host adapter.
    }
    override suspend fun setMode(source: SourceObject, mode: PosixMode): Outcome<DirectoryEntry> {
        beforeMode?.invoke()
        if (refuseMetadata) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Metadata unavailable"))
        val result = result {
            validate(entry(source.location).evidence, source.expected)
            check(!Files.isSymbolicLink(path(source.location)))
            Files.setAttribute(path(source.location), "unix:mode", mode.bits, LinkOption.NOFOLLOW_LINKS)
            modes++; entry(source.location)
        }
        if (result is Outcome.Success) afterDirect?.invoke("SET_MODE")
        return result
    }
    override suspend fun setOwner(source: SourceObject, uid: Int?, gid: Int?): Outcome<DirectoryEntry> {
        if (refuseMetadata) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Metadata unavailable"))
        val result = result {
            validate(entry(source.location).evidence, source.expected)
            check(!Files.isSymbolicLink(path(source.location)))
            uid?.let { Files.setAttribute(path(source.location), "unix:uid", it, LinkOption.NOFOLLOW_LINKS) }
            gid?.let { Files.setAttribute(path(source.location), "unix:gid", it, LinkOption.NOFOLLOW_LINKS) }
            owners++; entry(source.location)
        }
        if (result is Outcome.Success) afterDirect?.invoke("SET_OWNER")
        return result
    }
    override suspend fun createLink(parent: Location, rawName: String, target: LinkTarget, guarantee: MutationGuarantee): Outcome<DirectoryEntry> {
        if (target is LinkTarget.Hard && guarantee != MutationGuarantee.CHECKED)
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Conditional hard link unavailable"))
        val result = result {
            require(rawName.isNotEmpty() && '/' !in rawName && rawName !in setOf(".", ".."))
            val destination = path(parent).resolve(rawName)
            when (target) {
                is LinkTarget.Symbolic -> {
                    val rawTarget = Paths.get(target.rawTarget)
                    require(rawTarget.toString() == target.rawTarget) // refuse Java normalization, never claim raw text survives otherwise
                    Files.createSymbolicLink(destination, rawTarget)
                }
                is LinkTarget.Hard -> { validate(entry(target.source.location).evidence, target.source.expected); Files.createLink(destination, path(target.source.location)) }
            }
            links++; entry(location(destination))
        }
        if (result is Outcome.Success) afterDirect?.invoke("CREATE_LINK")
        return result
    }
    override suspend fun setModified(source: SourceObject, time: java.time.Instant): Outcome<DirectoryEntry> {
        if (!supportModified) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Fixture does not set metadata"))
        return result { validate(entry(source.location).evidence, source.expected); Files.setLastModifiedTime(path(source.location), java.nio.file.attribute.FileTime.from(time)); entry(source.location) }
    }
    private val boundPaths = ThreadLocal<List<Pair<Path, Path>>>()
    private fun original(location: Location) = Paths.get((location as Location.Local).navigationPath.value)
    private fun mapped(path: Path): Path {
        val match = boundPaths.get()?.sortedByDescending { it.first.nameCount }?.firstOrNull { path.startsWith(it.first) }
        return if (match == null) path else match.second.resolve(match.first.relativize(path))
    }
    private fun unmap(path: Path): Path {
        val match = boundPaths.get()?.firstOrNull { path.startsWith(it.second) }
        return if (match == null) path else match.first.resolve(match.second.relativize(path))
    }
    var beforeBoundEffect: (suspend () -> Unit)? = null
    var afterBoundEffect: (suspend () -> Unit)? = null
    var directorySyncs = 0
    var confirmDirectoryDurability = true
    var refuseDirectorySync = false
    var failDirectorySync = false
    /** Host-only real descriptor adapter. Private fixture dirs have exactly one held READ directory
     * descriptor when discovered via procfs; otherwise refuse instead of guessing a descriptor.
     * Every effect is routed through those held descriptors, not inspect-then-pathname fallback. */
    private suspend fun <T> bound(binding: DirectoryBinding, effect: suspend () -> Outcome<T>): Outcome<T> {
        val held = ArrayList<java.nio.channels.FileChannel>()
        val paths = ArrayList<Pair<Path, Path>>()
        fun token(path: Path) = Files.readAttributes(path, BasicFileAttributes::class.java).fileKey().toString()
        fun checkChain() {
            val chain = listOf(binding.anchor) + binding.descendants
            chain.forEachIndexed { index, identity ->
                val path = original(identity.location)
                if (Files.isSymbolicLink(path) || !Files.isDirectory(path) || token(path) != identity.objectToken) throw BoundChanged()
                if (index > 0 && path.parent != original(chain[index - 1].location)) throw BoundChanged()
                if (token(paths[index].second) != identity.objectToken) throw BoundChanged()
            }
        }
        var effected = false
        try {
            for ((index, identity) in (listOf(binding.anchor) + binding.descendants).withIndex()) {
                val raw = original(identity.location)
                val target = if (index == 0) raw else paths.last().second.resolve(raw.fileName)
                val channel = java.nio.channels.FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                held += channel
                val matching = Files.newDirectoryStream(Paths.get("/proc/self/fd")).use { stream -> stream.filter { fd ->
                    runCatching { Files.readAttributes(fd, BasicFileAttributes::class.java).isDirectory && token(fd) == identity.objectToken }.getOrDefault(false)
                }.toList() }
                check(matching.size == 1) { "Fixture cannot identify unique held descriptor" }
                paths += raw to matching.single().resolve(".")
            }
            checkChain(); beforeBoundEffect?.invoke(); checkChain()
            return kotlinx.coroutines.withContext(boundPaths.asContextElement(paths)) {
                val result = effect()
                effected = result is Outcome.Success || (result is Outcome.Failed && result.failure.code == FailureCode.AMBIGUOUS_OUTCOME)
                afterBoundEffect?.invoke(); checkChain()
                result
            }
        } catch (_: BoundChanged) { return Outcome.Failed(Failure(if (effected) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.CHANGED, "Bound directory changed")) }
          finally { held.asReversed().forEach { it.close() } }
    }
    private class BoundChanged : Exception()
    var afterMkdirBeforeOpen: ((Location) -> Unit)? = null
    var afterCreationFd: ((Location) -> Unit)? = null
    override suspend fun create(parent: DirectoryBinding, rawName: String, kind: CreationKind, guarantee: MutationGuarantee): Outcome<MutationReceipt> {
        if (kind == CreationKind.DIRECTORY && guarantee != MutationGuarantee.CHECKED)
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Directory mkdir/open association requires explicit CHECKED"))
        return bound(parent) {
            var mutated = false
            try {
                require(rawName.isNotEmpty() && '/' !in rawName && rawName !in setOf(".", ".."))
                val target = path(parent.parent.location).resolve(rawName)
                val location = location(target)
                val channel = if (kind == CreationKind.DIRECTORY) {
                    Files.createDirectory(target); mutated = true; afterMkdirBeforeOpen?.invoke(location)
                    java.nio.channels.FileChannel.open(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                } else java.nio.channels.FileChannel.open(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE).also { mutated = true }
                channel.use {
                    val observed = entry(location)
                    val key = observed.evidence.objectToken
                    val descriptors = Files.newDirectoryStream(Paths.get("/proc/self/fd")).use { stream -> stream.filter { fd ->
                        runCatching { Files.readAttributes(fd, BasicFileAttributes::class.java).fileKey().toString() == key }.getOrDefault(false)
                    }.toList() }
                    check(descriptors.size == 1) { "Fixture cannot bind unique creation descriptor" }
                    val held = descriptors.single()
                    afterCreationFd?.invoke(location)
                    if (Files.readAttributes(held, BasicFileAttributes::class.java).fileKey().toString() != entry(location).evidence.objectToken) throw BoundChanged()
                    channel.force(true)
                    for (directory in listOf(parent.anchor) + parent.descendants)
                        java.nio.channels.FileChannel.open(path(directory.location), StandardOpenOption.READ).use { fd -> fd.force(true) }
                    original(parent.anchor.location).parent?.let { namespace ->
                        java.nio.channels.FileChannel.open(mapped(namespace), StandardOpenOption.READ).use { fd -> fd.force(true) }
                    }
                    validate(entry(location).evidence, observed.evidence)
                    Outcome.Success(MutationReceipt(observed, guarantee, PublicationDurability.DATA_AND_NAMESPACE_SYNCED))
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
              catch (_: FileAlreadyExistsException) { Outcome.Failed(Failure(FailureCode.CONFLICT, "Destination exists")) }
              catch (_: Exception) { Outcome.Failed(Failure(if (mutated) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.IO, "Bound creation unconfirmed")) }
        }
    }
    override suspend fun stage(parent: DirectoryBinding, operationId: String, guarantee: MutationGuarantee): Outcome<StagedObject> =
        when (val result = create(parent, ".stage-${UUID.randomUUID()}", CreationKind.EMPTY_FILE, guarantee)) {
            is Outcome.Failed -> result
            is Outcome.Success -> Outcome.Success(StagedObject(id, operationId, result.value.observed!!.location, result.value.observed!!.evidence))
        }
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: DirectoryBinding, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = bound(parent) { publish(stage, expected, parent.parent.location, rawName, destination, guarantee) }
    override suspend fun rename(source: SourceObject, parent: DirectoryBinding, rawName: String,
        destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = bound(parent) { rename(source, parent.parent.location, rawName, destination, guarantee) }
    override suspend fun createLink(parent: DirectoryBinding, rawName: String, target: LinkTarget, guarantee: MutationGuarantee): Outcome<MutationReceipt> = bound(parent) {
        when (val result = createLink(parent.parent.location, rawName, target, guarantee)) {
            is Outcome.Failed -> result
            is Outcome.Success -> Outcome.Success(MutationReceipt(result.value, guarantee))
        }
    }
    override suspend fun syncDirectory(directory: DirectoryBinding): Outcome<MutationReceipt> {
        if (refuseDirectorySync) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Directory sync unavailable"))
        return bound(directory) {
            val actual = entry(directory.parent.location)
            java.nio.channels.FileChannel.open(path(directory.parent.location), StandardOpenOption.READ).use { it.force(true) }
            val namespaceParent = original(directory.parent.location).parent
            if (namespaceParent != null) java.nio.channels.FileChannel.open(mapped(namespaceParent), StandardOpenOption.READ).use { it.force(true) }
            directorySyncs++
            if (failDirectorySync) Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Injected directory force failure"))
            else Outcome.Success(MutationReceipt(actual, MutationGuarantee.CONDITIONAL, if (confirmDirectoryDurability) PublicationDurability.DATA_AND_NAMESPACE_SYNCED else PublicationDurability.NOT_CONFIRMED))
        }
    }

}
