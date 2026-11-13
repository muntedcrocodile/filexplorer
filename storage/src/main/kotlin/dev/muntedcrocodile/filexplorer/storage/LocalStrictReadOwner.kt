package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.math.BigInteger
import java.time.Instant

/** Genuine native held reader, not an observed/legacy adapter. Product dispatch remains
 * disabled until the actual private graph and all acquisition routes are sealed. */
internal class LocalStrictReadOwner(
    private val chosen: StrictReadRequest,
    private val context: LocalStrictEvidenceContext,
    private val backend: String,
    registry: OwnedIoRegistry,
    slot: OwnedIoRegistry.Slot,
) : OwnedStrictReadOwner(chosen, backend, registry, slot) {
    private var actual: NativeStrictResource? = null
    private var offset = 0L
    override suspend fun acquireStrict(): DirectoryEntry {
        context.issuer.requireEvidence(context)
        val source = chosen.source.location as? Location.Local ?: unsupported("Strict native reader requires Local source")
        val bytes = privatePathBytes(source.navigationPath.value)
        val resource = ownResource({ NativeStrictResource(context.issuer) }) { it.close() }
        actual = resource
        resource.metadata(bytes)
        if(!resource.posix())unsupported("Strict native evidence unavailable on this filesystem")
        if(resource.stat(true).values[2].toInt() and 0xF000 != 0x8000)unsupported("Strict native read requires an ordinary file")
        val before=heldEntry(source,resource.stat(true),context.bootId,backend)
        val expected=chosen.source.expected;val found=before.evidence
        if(found.objectToken!=expected.objectToken || found.revisionToken!=expected.revisionToken ||
            (expected.sizeBytes !is Metadata.Unknown && expected.sizeBytes!=found.sizeBytes) ||
            (expected.modified !is Metadata.Unknown && expected.modified!=found.modified))
            fail(FailureCode.CHANGED,"Original strict source changed before content acquisition")
        resource.promote()
        return heldEntry(source, resource.stat(), context.bootId, backend)
    }
    override suspend fun readStrictActual(buffer: ByteArray, length: Int): Int {
        val n = actual!!.read(buffer, length, offset)
        if (n > 0) offset = Math.addExact(offset, n.toLong())
        return n
    }
    override suspend fun inspectStrictAfter(): DirectoryEntry {
        val location=chosen.source.location as Location.Local
        val held=heldEntry(location,actual!!.stat(),context.bootId,backend)
        val current=ownResource({NativeStrictResource(context.issuer)}){it.close()}
        current.metadata(privatePathBytes(location.navigationPath.value))
        val named=heldEntry(location,current.stat(true),context.bootId,backend)
        if(named.evidence!=held.evidence)fail(FailureCode.CHANGED,"Original strict path association changed")
        return held
    }
    override fun signalStrictAbort() {} // Exact regular read task joined; never close concurrently/retry FD numbers.
}

private class NativeStrictResource(private val gate: PrivateIoGate) {
    private val resource = PrivateIoResource(gate)
    fun metadata(path: ByteArray) = synchronized(gate.monitor) {
        gate.reserve(resource) // Actual wrapper already captured BEFORE Native slot or metadata.
        resource.requireOpen(); nativeResult(NativePrivateIo.userMetadata0(resource.token, path))
    }
    fun posix():Boolean = synchronized(gate.monitor){NativePrivateIo.userPosix0(resource.token).also{if(it<0)nativeResult(-it)}==1}
    fun promote()=synchronized(gate.monitor){resource.requireOpen();nativeResult(NativePrivateIo.userPromote0(resource.token,false))}
    fun stat(metadata:Boolean=false): PrivateIoStat = synchronized(gate.monitor) { resource.stat(metadata) }
    fun read(buffer: ByteArray, length: Int, position: Long): Int = synchronized(gate.monitor) {
        resource.requireOpen()
        val n = NativePrivateIo.userRead0(resource.token, buffer, length, position)
        if (n < 0) nativeResult(-n)
        if (n == 0) -1 else n
    }
    fun close() { if (resource.closeNow() is Outcome.Failed) fail(FailureCode.IO, "Strict native descriptor close unconfirmed") }
}

/** Pure numeric held-stat projection: no principal lookup, realpath, lazy boot IO,
 * symlink following, random token, or synthetic-to-reported conversion. */
internal fun heldEntry(location: Location.Local, stat: PrivateIoStat, boot: String, backend: String): DirectoryEntry {
    val v = stat.values
    stat.requireRegular()
    fun instant(sec: Int) = Instant.ofEpochSecond(v[sec], v[sec + 1])
    val size: Metadata<Long> = if (v[6] >= 0) Metadata.Reported(v[6]) else Metadata.Unknown(UnknownReason.NOT_REPORTED)
    val mtime = Metadata.Reported(instant(10))
    return DirectoryEntry(location, location.navigationPath.value.substringAfterLast('/'), EntryMetadata(
        type = Metadata.Reported(EntryType.REGULAR_FILE), mode = Metadata.Reported(PosixMode(v[2].toInt() and 0xFFF)),
        linkCount = Metadata.Reported(v[3]), owner = Metadata.Reported(Principal(v[4], null)), group = Metadata.Reported(Principal(v[5], null)),
        sizeBytes = size, modified = mtime, accessed = Metadata.Reported(instant(8)), changed = Metadata.Reported(instant(12)),
        device = Metadata.Reported(BigInteger(java.lang.Long.toUnsignedString(v[0]))),
        inode = Metadata.Reported(BigInteger(java.lang.Long.toUnsignedString(v[1]))),
        allocatedBlocks = if (v[7] >= 0) Metadata.Reported(BlockCount(v[7], 512)) else Metadata.Unknown(UnknownReason.NOT_REPORTED)),
        ObjectEvidence("$backend:$boot:${v[0]}:${v[1]}", "${v[12]}:${v[13]}:${v[10]}:${v[11]}:${v[6]}:${v[2]}:${v[4]}:${v[5]}:${v[3]}", size, mtime))
}
