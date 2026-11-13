package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual Linux JNI/fstat bytes only. Product graph/Android remains unselected. */
class LocalStrictNativeTest {
    private fun <T> Outcome<T>.ok(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> error(failure.message) }
    private suspend fun fixture(action: suspend (PrivateIoGate, LocalStrictEvidenceContext, java.nio.file.Path) -> Unit) {
        var opening: PrivateIoGateOpening? = null
        val path = Files.createTempFile("strict-real-", ".bin")
        try {
            val gate = PrivateIoGate.open { opening = it }
            var evidence: PrivateIoEvidenceOpening? = null
            val context = gate.initializeEvidence { evidence = it }
            assertNotNull(evidence); assertEquals(0, gate.snapshot().ownedResources)
            assertEquals(Files.readString(java.nio.file.Path.of("/proc/sys/kernel/random/boot_id")).trim(), context.bootId)
            action(gate, context, path)
            gate.closeAndJoin().ok()
        } finally { opening?.closeAndJoin(); Files.delete(path) }
    }
    private fun source(gate: PrivateIoGate, context: LocalStrictEvidenceContext, path: java.nio.file.Path): SourceObject {
        val resource = PrivateIoResource(gate); gate.reserve(resource)
        return try {
            nativeResult(NativePrivateIo.open0(resource.token, privatePathBytes(path.toString()), false))
            val location = Location.Local(AbsolutePath(path.toString()))
            heldEntry(location, resource.stat(false), context.bootId, "android-local-v1").let { SourceObject(it.location, it.evidence) }
        } finally { resource.closeNow().ok() }
    }
    @Test fun structurallyEqualButUnissuedEvidenceContextCannotAcquire() = runBlocking { fixture { gate, context, path ->
        Files.write(path, byteArrayOf(1)); val selected = source(gate, context, path)
        val fake = LocalStrictEvidenceContext(gate, context.bootId)
        val registry = OwnedIoRegistry("android-local-v1")
        val holder = LocalStrictReadOwner(StrictReadRequest(selected, 10), fake, "android-local-v1", registry, registry.reserve(OwnedIoOperation.READ).ok())
        assertTrue(holder.open {} is Outcome.Failed)
        assertEquals(0L, holder.snapshot().readCalls); assertEquals(0, gate.snapshot().ownedResources)
        assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
    } }
    @Test fun actualHeldStrictBytesBudgetAndReceiptNoLazyMetadata() = runBlocking { fixture { gate, context, path ->
        val content = "real-界-😀".toByteArray(); Files.write(path, content)
        val selected = source(gate, context, path)
        val registry = OwnedIoRegistry("android-local-v1")
        val holder = LocalStrictReadOwner(StrictReadRequest(selected, 100), context, "android-local-v1", registry, registry.reserve(OwnedIoOperation.READ).ok())
        var retained: OwnedStrictRead? = null
        holder.open { retained = it }.ok(); assertSame(holder, retained)
        val buffer = ByteArray(100); assertEquals(content.size, holder.read(buffer)); assertArrayEquals(content, buffer.copyOf(content.size))
        assertEquals(-1, holder.read(buffer)); val receipt = holder.finish().ok()
        assertEquals(2L, receipt.readCalls); assertEquals(selected, receipt.request.source); assertTrue(receipt.eofObserved)
        assertEquals(StrictReadCheck.entries, receipt.checks)
        holder.closeAndJoin().ok(); assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
    } }
    @Test fun changedBeforeAcquisitionRefusesWithoutContentReads() = runBlocking { fixture { gate, context, path ->
        Files.write(path, byteArrayOf(1)); val selected = source(gate, context, path)
        Files.write(path, byteArrayOf(2, 3))
        val registry = OwnedIoRegistry("android-local-v1")
        val holder = LocalStrictReadOwner(StrictReadRequest(selected, 10), context, "android-local-v1", registry, registry.reserve(OwnedIoOperation.READ).ok())
        val result = holder.open {}
        assertTrue(result is Outcome.Failed); assertEquals(FailureCode.CHANGED, (result as Outcome.Failed).failure.code)
        assertEquals(0L, holder.snapshot().readCalls); assertEquals(StrictReadState.CLOSED, holder.snapshot().state)
        assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty())
    } }
    @Test fun changedHeldFileAfterReadRefusesReceiptAndExactCapIsNotEof() = runBlocking { fixture { gate, context, path ->
        Files.write(path, byteArrayOf(1, 2)); val selected = source(gate, context, path)
        val registry = OwnedIoRegistry("android-local-v1")
        val holder = LocalStrictReadOwner(StrictReadRequest(selected, 2), context, "android-local-v1", registry, registry.reserve(OwnedIoOperation.READ).ok())
        holder.open {}.ok(); assertEquals(2, holder.read(ByteArray(2))); assertFalse(holder.snapshot().eofObserved)
        Files.write(path, byteArrayOf(9, 8, 7))
        val result = holder.finish(); assertTrue(result is Outcome.Failed)
        assertEquals(FailureCode.CHANGED, (result as Outcome.Failed).failure.code); holder.closeAndJoin().ok()
    } }
}
