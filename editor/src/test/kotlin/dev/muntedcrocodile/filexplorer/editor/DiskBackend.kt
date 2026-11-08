package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

/** Host contract backend: REAL isolated disk bytes/inodes, not mocked successful IO.
 * Does not establish Android Os/SAF behavior. Unsupported methods delegate to no-op-free SPI. */
internal class DiskBackend : StorageBackend by LocalStorageBackend() {
    override val id = "test-disk"
    var beforeRead: (suspend (Location, Long) -> Unit)? = null
    var afterReadClose: (() -> Unit)? = null
    var afterPublish: (suspend (Location) -> Unit)? = null
    var beforeDelete: (suspend (SourceObject) -> Unit)? = null
    var afterDelete: (suspend () -> Unit)? = null
    var beforeRename: (suspend () -> Unit)? = null
    var beforeMode: (suspend () -> Unit)? = null
    var afterDirect: (suspend (String) -> Unit)? = null
    var refuseMetadata = false
    var refuseResume = false
    var weakEvidence = false
    var confirmDurability = true
    var failPublicationSync = false
    var resumedWrites = 0
    var publications = 0
    var deletions = 0
    var renames = 0
    var modes = 0
    var owners = 0
    var links = 0
    fun path(location: Location) = Paths.get((location as Location.Local).navigationPath.value)
    fun location(path: Path) = Location.Local(AbsolutePath(path.toString()))
    private fun entry(location: Location): DirectoryEntry {
        val p = path(location)
        val a = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val e = ObjectEvidence(if (weakEvidence) null else a.fileKey().toString(),
            if (weakEvidence) null else "${Files.getAttribute(p, "unix:ctime", LinkOption.NOFOLLOW_LINKS)}:${a.size()}:${a.lastModifiedTime()}",
            Metadata.Reported(a.size()), Metadata.Reported(a.lastModifiedTime().toInstant()))
        return DirectoryEntry(location, p.fileName.toString(), EntryMetadata(type = Metadata.Reported(when {
            a.isSymbolicLink -> EntryType.SYMBOLIC_LINK; a.isDirectory -> EntryType.DIRECTORY; else -> EntryType.REGULAR_FILE
        }), mode = Metadata.Reported(PosixMode((Files.getAttribute(p, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int) and 0xFFF)),
            owner = Metadata.Reported(Principal((Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int).toLong(), null)),
            group = Metadata.Reported(Principal((Files.getAttribute(p, "unix:gid", LinkOption.NOFOLLOW_LINKS) as Int).toLong(), null)),
            symlinkTarget = if (a.isSymbolicLink) Metadata.Reported(Files.readSymbolicLink(p).toString()) else unknown(),
            sizeBytes = e.sizeBytes, modified = e.modified), e)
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
    override suspend fun parent(location: Location): Outcome<ParentNavigation> = Outcome.Success(path(location).parent?.let {
        ParentNavigation.Available(location(it))
    } ?: ParentNavigation.Boundary(BoundaryKind.FILESYSTEM_ROOT, "Fixture root"))
    override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = result { entry(location) }
    override suspend fun capabilities(location: Location) = Outcome.Success(LocationCapabilities(mapOf(Capability.RESUME_WRITE to
        if (refuseResume) CapabilitySupport.Unavailable("No resume") else CapabilitySupport.Supported,
        Capability.CHMOD to if (refuseMetadata) CapabilitySupport.Unavailable("No metadata mutation") else CapabilitySupport.Supported,
        Capability.CHOWN to if (refuseMetadata) CapabilitySupport.Unavailable("No metadata mutation") else CapabilitySupport.Supported)))
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
        Files.newDirectoryStream(path(location)).use { stream -> emit(ListingEvent.Entries(stream.map { entry(location(it)) })) }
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
            MutationReceipt(entry(location(target)), guarantee, if (confirmDurability) PublicationDurability.DATA_AND_NAMESPACE_SYNCED else PublicationDurability.NOT_CONFIRMED)
        }
        if (result is Outcome.Success) afterPublish?.invoke(result.value.observed!!.location)
        return result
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
        if (guarantee != MutationGuarantee.CHECKED || destination !is DestinationExpectation.Existing)
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Fixture has no conditional/no-replace rename"))
        val result = result {
            require(rawName.isNotEmpty() && '/' !in rawName && rawName !in setOf(".", ".."))
            val target = path(parent).resolve(rawName)
            validate(entry(source.location).evidence, source.expected)
            validate(entry(location(target)).evidence, destination.expected)
            Files.move(path(source.location), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            renames++
            MutationReceipt(entry(location(target)), guarantee) // no durability claim for this direct fixture operation
        }
        if (result is Outcome.Success) afterDirect?.invoke("RENAME")
        return result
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
    override suspend fun setModified(source: SourceObject, time: java.time.Instant): Outcome<DirectoryEntry> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Fixture does not set metadata"))
}
