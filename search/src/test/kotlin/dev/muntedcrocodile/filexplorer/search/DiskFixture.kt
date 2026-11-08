package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.io.RandomAccessFile

/** Real isolated disk fixture, not a successful-IO mock. Only test setup/verification uses paths. */
internal class DiskFixture : StorageBackend by LocalStorageBackend() {
    override val id = "search-disk"
    var listedEntries = 0
    val listingOrder = mutableListOf<Location>()
    var reads = 0
    var bytes = 0L
    var maxRead = Int.MAX_VALUE
    var largestReadRequest = 0
    var partialAfter: Int? = null
    var incompleteSuccess = false
    var weak = false
    var beforeRead: (suspend (Location) -> Unit)? = null
    var afterList: (suspend (Location) -> Unit)? = null
    var denied = mutableSetOf<Location>()
    var transform: (DirectoryEntry) -> DirectoryEntry = { it }
    var afterReadClose: (() -> Unit)? = null
    fun path(location: Location) = Paths.get((location as Location.Local).navigationPath.value)
    fun location(path: Path) = Location.Local(AbsolutePath(path.toString()))
    fun entry(location: Location): DirectoryEntry {
        val p = path(location); val a = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        return transform(DirectoryEntry(location, p.fileName?.toString() ?: "root", EntryMetadata(
            type = Metadata.Reported(when { a.isSymbolicLink -> EntryType.SYMBOLIC_LINK; a.isDirectory -> EntryType.DIRECTORY; a.isRegularFile -> EntryType.REGULAR_FILE; else -> EntryType.OTHER }),
            sizeBytes = Metadata.Reported(a.size()), modified = Metadata.Reported(a.lastModifiedTime().toInstant()),
            owner = Metadata.Reported(Principal((Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS) as Int).toLong(), null)),
            group = Metadata.Reported(Principal((Files.getAttribute(p, "unix:gid", LinkOption.NOFOLLOW_LINKS) as Int).toLong(), null)),
            symlinkTarget = if (a.isSymbolicLink) Metadata.Reported(Files.readSymbolicLink(p).toString()) else unknown()),
            ObjectEvidence(if (weak) null else a.fileKey().toString(), if (weak) null else "${Files.getAttribute(p, "unix:ctime", LinkOption.NOFOLLOW_LINKS)}:${a.size()}:${a.lastModifiedTime()}",
                Metadata.Reported(a.size()), Metadata.Reported(a.lastModifiedTime().toInstant()))))
    }
    override fun accepts(location: Location) = location is Location.Local
    override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = try { Outcome.Success(entry(location)) }
        catch (e: NoSuchFileException) { Outcome.Failed(Failure(FailureCode.NOT_FOUND, "Fixture object missing", location)) }
    override suspend fun parent(location: Location): Outcome<ParentNavigation> = Outcome.Success(path(location).parent?.let { ParentNavigation.Available(location(it)) }
        ?: ParentNavigation.Boundary(BoundaryKind.FILESYSTEM_ROOT, "Fixture root"))
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
        if (location in denied) return Outcome.Failed(Failure(FailureCode.DENIED, "Fixture access denied", location))
        var count = 0; val batch = ArrayList<DirectoryEntry>(64)
        Files.newDirectoryStream(path(location)).use { stream ->
            for (p in stream) {
                val observed = entry(location(p)); batch += observed; listingOrder += observed.location; count++; listedEntries++
                if (partialAfter != null && count == partialAfter) {
                    emit(ListingEvent.Entries(batch.toList()))
                    val failure = Failure(FailureCode.DENIED, "Fixture partial enumeration", location)
                    emit(ListingEvent.Incomplete(failure))
                    return if (incompleteSuccess) Outcome.Success(Unit) else Outcome.Failed(failure)
                }
                if (batch.size == 64) { emit(ListingEvent.Entries(batch.toList())); batch.clear() }
            }
            if (batch.isNotEmpty()) emit(ListingEvent.Entries(batch.toList()))
        }
        afterList?.invoke(location)
        return Outcome.Success(Unit)
    }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> {
        val actual = entry(location)
        if (expected == null || expected.objectToken == null || expected.revisionToken == null)
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Fixture refuses unversioned IO"))
        if (actual.evidence.objectToken != expected.objectToken || actual.evidence.revisionToken != expected.revisionToken)
            return Outcome.Failed(Failure(FailureCode.CHANGED, "Fixture source changed"))
        if (actual.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Not a regular file"))
        reads++
        val file = RandomAccessFile(path(location).toFile(), "r"); file.seek(offset)
        return Outcome.Success(object : ContentReader {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                beforeRead?.invoke(location)
                largestReadRequest = maxOf(largestReadRequest, length)
                val count = file.read(buffer, offset, minOf(length, maxRead)); if (count > 0) bytes += count
                return count
            }
            override fun close() { file.close(); afterReadClose?.invoke() }
        })
    }
}
