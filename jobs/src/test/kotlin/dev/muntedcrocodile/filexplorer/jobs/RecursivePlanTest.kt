package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*

class RecursivePlanTest {
    private class Fixture : AutoCloseable {
        val root = Files.createTempDirectory("recursive-jobs-")
        val tree = Files.createDirectory(root.resolve("tree"))
        val disk = DiskBackend()
        val registry = BackendRegistry(listOf(disk))
        suspend fun source(path: Path) = disk.location(path).let { location -> SourceObject(location, (disk.inspect(location) as Outcome.Success).value.evidence) }
        suspend fun plan(limits: RecursiveJobLimits = RecursiveJobLimits()) = RecursivePlanner(registry, limits).build(listOf(source(tree)))
        override fun close() { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    @Test fun realTreeCapturesRawNamesAndLinksWithoutTraversingCycleAndHardlinksStayIndependent() = runBlocking {
        Fixture().use { f ->
            val directory = Files.createDirectory(f.tree.resolve("sub"))
            val file = Files.writeString(directory.resolve("raw\nβ"), "bytes")
            Files.createLink(f.tree.resolve("hard"), file)
            Files.createSymbolicLink(directory.resolve("cycle"), Paths.get(".."))
            Files.createSymbolicLink(f.tree.resolve("dangling"), Paths.get("missing/../target"))
            val plan = f.plan()
            assertEquals(6, plan.nodes.size); assertEquals(10L, plan.knownBytes)
            val files = plan.nodes.filter { it.type == EntryType.REGULAR_FILE }
            assertEquals(2, files.size); assertEquals(files.first().source.expected.objectToken, files.last().source.expected.objectToken)
            assertNotEquals(files.first().source.location, files.last().source.location)
            assertEquals(setOf("..", "missing/../target"), plan.nodes.mapNotNull { it.linkText }.toSet())
            assertEquals(2, f.disk.listedDirectories)
            assertTrue(plan.postOrder().indexOf(plan.nodes.first()) > plan.postOrder().indexOf(plan.nodes.last()))
            assertEquals(0, f.disk.publications); assertEquals(0, f.disk.deletions)
        }
    }
    @Test fun incompleteEnumerationWithSuccessfulReturnNeverProducesAPlan() = runBlocking {
        Fixture().use { f ->
            Files.writeString(f.tree.resolve("entry"), "bytes"); f.disk.incompleteList = true
            val failure = try { f.plan(); error("Expected plan failure") } catch (e: PlanFailure) { e.failure }
            assertEquals(FailureCode.DENIED, failure.code); assertEquals(0, f.disk.publications)
        }
    }
    @Test fun itemDepthAndReportedByteLimitsRejectBeforeAnySideEffect() = runBlocking {
        Fixture().use { f ->
            Files.write(f.tree.resolve("big"), ByteArray(32)); Files.createDirectory(f.tree.resolve("sub"))
            for (limits in listOf(RecursiveJobLimits(maxItems = 2), RecursiveJobLimits(maxDepth = 0), RecursiveJobLimits(maxBytes = 31), RecursiveJobLimits(maxTextUnits = 1))) {
                val failure = try { f.plan(limits); error("Expected plan failure") } catch (e: PlanFailure) { e.failure }
                assertEquals(FailureCode.UNSUPPORTED, failure.code)
            }
            assertTrue(Files.exists(f.tree.resolve("big"))); assertEquals(0, f.disk.publications); assertEquals(0, f.disk.deletions)
        }
    }
    @Test fun overlappingRootsAndWeakIdentityAreRefused() = runBlocking {
        Fixture().use { f ->
            val file = Files.writeString(f.tree.resolve("file"), "bytes")
            val failure = try { RecursivePlanner(f.registry, RecursiveJobLimits()).build(listOf(f.source(f.tree), f.source(file))); error("Expected failure") }
                catch (e: PlanFailure) { e.failure }
            assertEquals(FailureCode.INVALID_INPUT, failure.code)
            f.disk.weakEvidence = true
            val weak = try { f.plan(); error("Expected failure") } catch (e: PlanFailure) { e.failure }
            assertEquals(FailureCode.UNSUPPORTED, weak.code)
        }
    }
    @Test fun sourceDirectoryChangedDuringListingCannotBecomeACompletePlan() = runBlocking {
        Fixture().use { f ->
            Files.createFile(f.tree.resolve("first")); var changed = false
            f.disk.beforeList = { if (!changed) { changed = true; Files.createFile(f.tree.resolve("late")) } }
            val failure = try { f.plan(); error("Expected failure") } catch (e: PlanFailure) { e.failure }
            assertEquals(FailureCode.CHANGED, failure.code)
        }
    }
    @Test fun tenThousandNodesAreActuallyEnumeratedWithBoundedBatches() = runBlocking {
        Fixture().use { f ->
            repeat(9999) { Files.createFile(f.tree.resolve("$it")) }
            val plan = f.plan(); assertEquals(10_000, plan.nodes.size); assertEquals(0L, plan.knownBytes)
            assertEquals(1, f.disk.listedDirectories); assertEquals(0, f.disk.publications)
        }
    }
    @Test fun cancellationStopsRealEnumerationWithoutMutation() = runBlocking {
        Fixture().use { f ->
            val entered = CompletableDeferred<Unit>()
            f.disk.beforeList = { entered.complete(Unit); awaitCancellation() }
            val job = launch { f.plan() }; entered.await(); job.cancelAndJoin()
            assertEquals(0, f.disk.publications); assertEquals(0, f.disk.deletions)
        }
    }
}
