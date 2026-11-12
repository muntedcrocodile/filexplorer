package dev.muntedcrocodile.filexplorer.runtime

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.OpenOption
import java.nio.channels.FileChannel
import java.io.IOException
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RuntimeRootOpeningTest {
    private class FaultIo(val target: String? = null, val after: Boolean = false) : RuntimeRootIo {
        val resources = IdentityHashMap<FileChannel, String>()
        val attempts = IdentityHashMap<FileChannel, Int>()
        val primary = IOException("Injected actual close fault")
        override fun channel(path: Path, options: Set<OpenOption>): FileChannel =
            super.channel(path, options).also { resources[it] = path.fileName.toString() }
        override fun close(actual: FileChannel) {
            attempts[actual] = (attempts[actual] ?: 0) + 1
            if (resources[actual] == target) {
                if (after) actual.close()
                throw primary
            }
            actual.close()
        }
        fun attempts(name: String) = resources.filterValues { it == name }.keys.sumOf { attempts[it] ?: 0 }
        fun testOnlyNativeCleanup() { resources.keys.forEach { it.close() } }
    }
    private fun blocked(path: Path): Boolean {
        val code = "import fcntl,sys\nf=open(sys.argv[1], 'r+b')\ntry:\n fcntl.lockf(f, fcntl.LOCK_EX|fcntl.LOCK_NB)\nexcept BlockingIOError:\n sys.exit(23)\nsys.exit(0)\n"
        val process = ProcessBuilder("/usr/bin/python3", "-c", code, path.resolve("runtime.owner").toString()).start()
        try { check(process.waitFor(5, TimeUnit.SECONDS)); return process.exitValue() == 23 }
        finally { if (process.isAlive) { process.destroyForcibly(); check(process.waitFor(5, TimeUnit.SECONDS)) } }
    }

    @Test fun duplicateSameProcessOpeningCannotReleaseOriginalKernelExclusion() {
        val parent = Files.createTempDirectory("runtime-root-duplicate-")
        val path = parent.resolve("runtime"); val original = PrivateRuntimeRoot(path)
        try {
            assertTrue(blocked(path))
            try { PrivateRuntimeRoot(path); fail("Duplicate root acquired") } catch (_: IllegalStateException) { }
            assertTrue("Closing a duplicate descriptor must not release the original record lock", blocked(path))
        } finally { original.close(); parent.toFile().deleteRecursively() }
    }

    @Test fun failedActualMarkerCloseRetainsOriginalOwnerAndNeverRetriesEvenAfterNativeClose() {
        for (after in listOf(false, true)) {
            val parent = Files.createTempDirectory("runtime-root-query-"); val path = parent.resolve("runtime")
            val io = FaultIo("layout-v1", after); val claims = RuntimeRootClaims(); val opening = RuntimeRootOpening(io, claims)
            var captured = false; var sourceCalls = 0
            try {
                val actual = try { PrivateRuntimeRoot.openOwned({ check(captured); sourceCalls++; path }, opening) {
                    captured = true; assertFalse(Files.exists(path)); assertFalse(it.snapshot().ownerChannelRetained)
                }; error("Close fault missing") } catch (error: IOException) { error }
                assertSame(io.primary, actual); assertEquals(1, sourceCalls)
                assertTrue(actual.suppressed.any { it is RetainedRuntimeRootOpening && it.opening === opening })
                val facts = opening.snapshot(); assertEquals(RuntimeRootOpeningState.CLOSE_FAILED, facts.state)
                assertEquals(1, facts.uncertainQueries); assertTrue(facts.ownerChannelRetained)
                assertEquals(RuntimeRootExclusion.HELD, facts.exclusion); assertTrue(blocked(path))
                repeat(2) { try { opening.close(); fail() } catch (_: IOException) { } }
                assertEquals(1, io.attempts("layout-v1")); assertEquals(0, io.attempts("runtime.owner"))
                val before = io.resources.size
                try { PrivateRuntimeRoot.openOwned({ path }, RuntimeRootOpening(io, claims)) {}; fail() }
                catch (_: IllegalStateException) { }
                assertEquals(before, io.resources.size); assertTrue(blocked(path))
            } finally { io.testOnlyNativeCleanup(); parent.toFile().deleteRecursively() }
        }
    }

    @Test fun unexpectedJvmOverlapAfterDescriptorAcquisitionRetainsItWithoutDroppingAnotherOwnerLock() {
        val parent = Files.createTempDirectory("runtime-root-external-owner-"); val path = parent.resolve("runtime")
        PrivateRuntimeRoot(path).close() // genuine committed layout, no active canonical member
        val external = FileChannel.open(path.resolve("runtime.owner"), java.nio.file.StandardOpenOption.WRITE)
        val lock = external.lock(); val io = FaultIo(); val opening = RuntimeRootOpening(io, RuntimeRootClaims())
        try {
            assertTrue(blocked(path))
            try { PrivateRuntimeRoot.openOwned({ path }, opening) {}; fail() }
            catch (_: java.nio.channels.OverlappingFileLockException) { }
            assertEquals(0, io.attempts("runtime.owner")); assertTrue(blocked(path))
            repeat(2) { try { opening.close(); fail() } catch (_: IOException) { } }
            assertEquals(0, io.attempts("runtime.owner")); assertTrue(opening.snapshot().ownerChannelRetained)
            assertEquals(RuntimeRootExclusion.UNKNOWN, opening.snapshot().exclusion)
            assertEquals(RuntimeRootOpeningState.CLOSE_FAILED, opening.snapshot().state)
        } finally {
            // Test owns this unrelated raw lock and the refused descriptor. Cleanup is not
            // a production ownership upgrade or a permission to close either on overlap.
            io.testOnlyNativeCleanup(); lock.release(); external.close(); parent.toFile().deleteRecursively()
        }
    }

    @Test fun uncertainLastOwnerCloseCannotBecomeKnownClosedFromLaterNoOp() {
        for (after in listOf(false, true)) {
            val parent = Files.createTempDirectory("runtime-root-last-"); val path = parent.resolve("runtime")
            val io = FaultIo("runtime.owner", after); val claims = RuntimeRootClaims(); val opening = RuntimeRootOpening(io, claims)
            val actual = PrivateRuntimeRoot.openOwned({ path }, opening) {}
            try {
                repeat(3) { try { actual.close(); fail() } catch (_: IOException) { } }
                assertEquals(1, io.attempts("runtime.owner"))
                val facts = opening.snapshot(); assertTrue(facts.ownerChannelRetained)
                assertEquals(RuntimeRootOpeningState.CLOSE_FAILED, facts.state); assertEquals(RuntimeRootExclusion.UNKNOWN, facts.exclusion)
                // Before/after fault injection distinguishes a retained lock from an already
                // released kernel lock. Both retain logical membership and refuse a new owner.
                assertEquals(!after, blocked(path))
                val before = io.resources.size
                try { PrivateRuntimeRoot.openOwned({ path }, RuntimeRootOpening(io, claims)) {}; fail() }
                catch (_: IllegalStateException) { }
                assertEquals(before, io.resources.size)
            } finally { io.testOnlyNativeCleanup(); parent.toFile().deleteRecursively() }
        }
    }

    @Test fun captureAndStopPrecedeSourceEvaluationAndPreservePrimaryFailure() {
        val parent = Files.createTempDirectory("runtime-root-predispatch-"); val path = parent.resolve("runtime")
        val io = FaultIo(); val opening = RuntimeRootOpening(io, RuntimeRootClaims()); var sourceCalls = 0
        try {
            try { PrivateRuntimeRoot.openOwned({ sourceCalls++; path }, opening) { it.close() }; fail() }
            catch (_: IllegalStateException) { }
            assertEquals(0, sourceCalls); assertFalse(Files.exists(path)); assertTrue(io.resources.isEmpty())
            assertEquals(RuntimeRootOpeningState.CLOSED, opening.snapshot().state)
            val second = RuntimeRootOpening(io, RuntimeRootClaims()); val primary = IOException("Root supplier failure")
            val failure = try { PrivateRuntimeRoot.openOwned({ throw primary }, second) {}; error("Failure missing") }
                catch (actual: IOException) { actual }
            assertSame(primary, failure); assertEquals(RuntimeRootOpeningState.CLOSED, second.snapshot().state)
            assertTrue(io.resources.isEmpty())
        } finally { io.testOnlyNativeCleanup(); parent.toFile().deleteRecursively() }
    }

    @Test fun factsRemainResponsiveDuringActualLastCloseAndReleaseOnlyAfterAcknowledgement() {
        val parent = Files.createTempDirectory("runtime-root-close-gate-"); val path = parent.resolve("runtime")
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val delegates = mutableListOf<FileChannel>(); var owner: FileChannel? = null
        val io = object : RuntimeRootIo {
            override fun channel(path: Path, options: Set<OpenOption>) = super.channel(path, options).also {
                delegates += it; if (path.fileName.toString() == "runtime.owner") owner = it
            }
            override fun close(actual: FileChannel) {
                if (actual === owner) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                actual.close()
            }
        }
        val opening = RuntimeRootOpening(io, RuntimeRootClaims()); val actual = PrivateRuntimeRoot.openOwned({ path }, opening) {}
        val executor = Executors.newFixedThreadPool(2)
        try {
            val closing = executor.submit { actual.close() }; assertTrue(entered.await(5, TimeUnit.SECONDS))
            val facts = executor.submit<RuntimeRootOpeningSnapshot> { opening.snapshot() }.get(1, TimeUnit.SECONDS)
            assertEquals(RuntimeRootOpeningState.CLOSING, facts.state); assertEquals(RuntimeRootExclusion.UNKNOWN, facts.exclusion)
            assertTrue(facts.ownerChannelRetained); assertTrue(blocked(path))
            release.countDown(); closing.get(5, TimeUnit.SECONDS)
            assertEquals(RuntimeRootOpeningState.CLOSED, opening.snapshot().state); assertFalse(blocked(path))
            assertFalse(opening.snapshot().ownerChannelRetained); actual.close()
        } finally { release.countDown(); executor.shutdown(); check(executor.awaitTermination(5, TimeUnit.SECONDS)); delegates.forEach { it.close() }; parent.toFile().deleteRecursively() }
    }
}
