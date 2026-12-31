// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.DocumentTransfer
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.publishDocument
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.Connection
import dev.muntedcrocodile.filexplorer.remote.HttpAuth
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.RemoteStat
import dev.muntedcrocodile.filexplorer.remote.SmbSession
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import dev.muntedcrocodile.filexplorer.remote.deleteSmbEntry
import dev.muntedcrocodile.filexplorer.remote.WebDavSession
import dev.muntedcrocodile.filexplorer.remote.WebDavXml
import dev.muntedcrocodile.filexplorer.remote.webDavIsolationName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

class BackendTransferTest {
    private val root = TestEnv.init()
    private val dir = Location.Document("content://test/tree/${root.fileName}", "folder")
    private fun doc(name: String) = dir.copy(documentId = "folder/$name")
    @After fun cleanup() { root.toFile().deleteRecursively() }

    @Test fun externalStorageAndLocalPathsAliasInEitherDirection() {
        val tree = "content://com.android.externalstorage.documents/tree/any"
        for ((volume, path) in mapOf("primary" to "/storage/emulated/0", "1234-ABCD" to "/storage/1234-ABCD")) {
            val file = Entry(Location.Local("$path/DCIM/name"), "name", EntryType.FILE)
            val document = file.copy(location = Location.Document(tree, "$volume:DCIM/name"))
            assertTrue(aliases(file, document))
            assertTrue(aliases(document, file))
            assertFalse(aliases(document, file.copy(location = Location.Local("$path/another"))))
        }
    }

    @Test fun opaqueDocumentsWithTheSameObservationAreUnsafeToReplace() {
        val source = Entry(doc("a"), "a", EntryType.FILE, 4, 12)
        val destination = source.copy(location = Location.Local("/local/a"))
        assertTrue(indistinguishable(source, destination))
        assertTrue(indistinguishable(source, source.copy(location = doc("different-id"))))
        assertFalse(indistinguishable(source, destination.copy(modified = 13)))
    }

    @Test fun remoteAliasesUseTheAccountAndNormalizedPath() {
        val a = Location.Remote("a", "/a/../docs/item")
        val b = Location.Remote("b", "/docs/item")
        val profile = Connection("a", Protocol.SMB, "a", "server", username = "user", share = "share")
        assertTrue(remoteAliases(a, b) { profile.copy(id = it, label = it) })
        for (other in listOf(profile.copy(port = 22), profile.copy(username = "different"), profile.copy(share = "other")))
            assertFalse(remoteAliases(a, b) { if (it == "a") profile else other })
    }

    @Test fun webDavAliasesCompareTheEffectiveResourceUrl() {
        val first = Connection("a", Protocol.WEBDAV, "one", "server", username = "user", basePath = "/dav")
        val other = first.copy(id = "b", basePath = "/dav/team")
        val a = Location.Remote("a", "/team/report #1.txt")
        val b = Location.Remote("b", "/dir/../report #1.txt")
        assertTrue(remoteAliases(a, b) { if (it == "a") first else other })
        assertFalse(remoteAliases(a, b.copy(path = a.path)) { if (it == "a") first else other })
    }

    @Test fun trustedSftpKeyIdentifiesAnAliasAcrossHostAndPortChanges() {
        val a = Location.Remote("a", "/dir/../same")
        val b = Location.Remote("b", "/same")
        val key = TrustedHostKey("ssh-ed25519", "SHA256:pinned")
        val first = Connection("a", Protocol.SFTP, "one", "server", username = "user", hostKey = key)
        val other = first.copy(id = "b", host = "192.0.2.1", port = 2222)
        fun alias(profile: Connection) = remoteAliases(a, b) { if (it == "a") first else profile }
        assertTrue(alias(other))
        assertFalse(alias(other.copy(username = "other")))
        assertFalse(alias(other.copy(hostKey = null)))
        assertFalse(alias(other.copy(hostKey = key.copy(fingerprint = "SHA256:other"))))
    }

    @Test fun smbOnlyReportsMissingPathsOnAConnectedShare() {
        fun error(status: NtStatus, connected: Boolean) = SmbSession.smbError("/file",
            SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, "fixture", null), connected).error
        for (connected in listOf(true, false)) {
            assertEquals(FsError.DISCONNECTED, error(NtStatus.STATUS_BAD_NETWORK_NAME, connected))
            assertNotEquals(FsError.NOT_FOUND, error(NtStatus.STATUS_NOT_FOUND, connected))
        }
        val treeError = SMBApiException(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND.value,
            SMB2MessageCommandCode.SMB2_TREE_CONNECT, "fixture", null)
        assertEquals(FsError.DISCONNECTED, SmbSession.smbError("/file", treeError).error)
        assertEquals(FsError.DISCONNECTED, error(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, false))
        assertEquals(FsError.NOT_FOUND, error(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, true))
    }

    @Test fun smbHandleMustMatchIndexAndVersionBeforeDisposition() {
        val expected = Entry(Location.Remote("share", "/file"), "file", EntryType.FILE,
            size = 5, modified = 10, changed = 20, inode = 30, links = 1, smbWriteTime = 100001, smbChangeTime = 200001)
        val same = RemoteStat("/file", "file", EntryType.FILE, size = 5, modified = 10,
            changed = 20, inode = 30, links = 1, smbWriteTime = 100001, smbChangeTime = 200001)
        for (actual in listOf(same, same.copy(inode = null), same.copy(inode = 31), same.copy(modified = 11),
                same.copy(smbWriteTime = 100002), same.copy(smbChangeTime = 200002),
                same.copy(changed = 21), same.copy(size = 4), same.copy(type = EntryType.DIRECTORY))) {
            var closed = false
            var deleted = false
            val failure = runCatching {
                deleteSmbEntry("/file", expected, backup = false, open = { _, _, _ -> AutoCloseable { closed = true } },
                    stat = { actual },
                    markDeleted = { assertFalse(closed); deleted = true })
            }.exceptionOrNull()
            assertTrue(closed)
            assertEquals(actual == same, deleted)
            if (actual != same) assertEquals(FsError.INVALID, (failure as FsException).error)
        }
        assertThrows(FsException::class.java) {
            deleteSmbEntry("/file", expected.copy(inode = null), backup = false, open = { _, _, _ -> AutoCloseable {} },
                stat = { same.copy(inode = null) }, markDeleted = { fail("deleted without an index") })
        }
    }

    @Test fun failedRemoteStageCleanupUsesTheObservedFileIndex() {
        val dir = Location.Remote(root.fileName.toString(), "/dest")
        val source = Files.writeString(root.resolve("source"), "abc")
        var staged: Entry? = null
        var observed: Entry? = null
        var unchecked = false
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location is Location.Remote && location.connectionId == dir.connectionId
            override fun capabilities(location: Location) = Capabilities(write = true, publishNoReplace = true)
            override fun child(dir: Location, name: String) = (dir as Location.Remote).copy(path = "/dest/$name")
            override fun createFile(dir: Location, name: String): Location = child(dir, name).also {
                staged = Entry(it, name, EntryType.FILE, size = 0, modified = 1, inode = 123, smbWriteTime = 10001)
            }
            override fun stat(location: Location) = when (location) {
                dir -> Entry(dir, dir.name, EntryType.DIRECTORY)
                staged?.location -> requireNotNull(staged)
                else -> throw FsException(FsError.NOT_FOUND, "missing")
            }
            override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? =
                throw FsException(FsError.IO, "write failed")
            override fun deleteObserved(expected: Entry) { observed = expected }
            override fun delete(location: Location) { unchecked = true }
        })
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson())).put("dest", dir.toJson())
            .put("move", true)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec, job) }
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertFalse(unchecked)
        assertEquals(123L, observed?.inode)
        assertEquals(10001L, observed?.smbWriteTime)
        assertTrue(Files.exists(source))
    }

    @Test fun localSyncIncludesTheFileAndParentAndPropagatesFailure() {
        val file = Entry(root.resolve("test").loc(), "test", EntryType.FILE)
        val calls = mutableListOf<Pair<String, Boolean>>()
        assertThrows(FsException::class.java) {
            syncLocalDestination(file, root.loc()) { path, directory ->
                calls.add(path to directory)
                if (directory) throw FsException(FsError.IO, "sync failed")
            }
        }
        assertEquals(listOf(file.location.display to false, root.toString() to true), calls)
    }

    @Test fun legacyChecksumNeverSubstitutesTheCurrentSize() {
        val location = Files.writeString(root.resolve("now"), "different content").loc()
        val base = FakeJobContext(recovered = true)
        base.results.add(ItemResult(location.display, ItemOutcome.DONE))
        var last = ""
        val job = object : JobContext by base {
            override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
                last = "$bytesDone/$bytesTotal $itemsDone/$itemsTotal"
            }
        }
        val spec = JSONObject().put("algorithm", "SHA-256").put("targets", JSONArray().put(location.toJson()))
        runBlocking { ChecksumJob.run(spec, job) }
        assertEquals("0/null 1/1", last)
    }

    private inner class Provider : FileSystem by JavaIoFileSystem {
        var listings = 0
        var complete = true
        var forbiddenLookup: Location? = null
        var movedAway: Location? = null
        var folderDeletes = 0
        var excluded: Location? = null
        var failWriteAt: Int? = null
        var failStatAfterCreate = false
        var failCreate = false
        var indexedLookup = false
        private val unobservable = mutableSetOf<Location>()
        val bytes = mutableMapOf<Location, ByteArray>()
        /** Nested folders below the root, addressed as folder/sub. */
        val folders = mutableSetOf<Location>()
        /** Display names that differ from the document ID, as after a rename. */
        val names = mutableMapOf<Location, String>()
        override fun handles(location: Location) = location is Location.Document && location.treeUri == dir.treeUri
        override fun parent(location: Location): Location? {
            if (location == dir) return null
            val id = (location as Location.Document).documentId
            return if (id.count { it == '/' } > 1) location.copy(documentId = id.substringBeforeLast('/')) else dir
        }
        override fun list(dir: Location): Listing {
            listings++
            return Listing((folders + bytes.keys).filter { it != excluded && parent(it) == dir }.map { stat(it) },
                complete = complete)
        }
        override fun child(dir: Location, name: String): Location =
            if (indexedLookup && dir == this@BackendTransferTest.dir) doc(name) else error("Unindexed provider lookup")
        override fun stat(location: Location): Entry {
            // A deleted ID can fail the provider's isChildDocument check.
            if (location == forbiddenLookup) throw FsException(FsError.ACCESS_DENIED, "not in tree")
            if (location == dir) return Entry(dir, "folder", EntryType.DIRECTORY)
            // Only the first observation after creation fails.
            if (unobservable.remove(location)) throw FsException(FsError.IO, "Provider process died")
            val name = names[location] ?: location.name
            if (location == movedAway) return Entry(location, name, EntryType.FILE, 1)
            if (location in folders) return Entry(location, name, EntryType.DIRECTORY)
            val data = bytes[location] ?: throw FsException(FsError.NOT_FOUND, "missing")
            return Entry(location, name, EntryType.FILE, data.size.toLong(), synthetic = setOf("deletable"))
        }
        override fun capabilities(location: Location) = Capabilities(write = true, publishNoReplace = true, publishByCopy = true)
        override fun createFile(dir: Location, name: String): Location {
            val location = doc(name)
            if (location in bytes) throw FsException(FsError.EXISTS, "conflict")
            if (failCreate) throw FsException(FsError.IO, "Provider process died")
            bytes[location] = byteArrayOf()
            if (failStatAfterCreate) unobservable.add(location)
            return location
        }
        override fun openInput(location: Location, offset: Long) = bytes.getValue(location).inputStream()
        override fun openOutput(location: Location) = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                val limit = failWriteAt
                if (limit != null && size() + len > limit) {
                    super.write(b, off, limit - size())
                    bytes[location] = toByteArray()
                    throw java.io.IOException("Provider write failed")
                }
                super.write(b, off, len)
            }
            override fun close() { bytes[location] = toByteArray() }
        }
        override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit) =
            super<FileSystem>.writeWithReceipt(location, write)
        override fun delete(location: Location) {
            if (location == dir) folderDeletes++
            bytes.remove(location)
            folders.remove(location)
        }
        override fun deleteObserved(expected: Entry) = super<FileSystem>.deleteObserved(expected)
    }

    @Test fun interruptedSafChildDeletionRequiresACompleteSurvivingParentListing() {
        val provider = Provider()
        val child = doc("child")
        provider.bytes[child] = byteArrayOf(1)
        FileSystems.register(provider)
        val spec = runBlocking { Operations.prepareDelete(listOf(provider.stat(dir))) }
        assertEquals(listOf("folder/", "folder/child"), Operations.deletePaths(spec))
        provider.bytes.clear()
        for (complete in listOf(false, true)) for (denied in listOf(true, false)) {
            provider.forbiddenLookup = if (denied) child else null
            provider.complete = complete
            val state = JSONObject().put("deleting", "1")
            val job = FakeJobContext(recovered = true, state = state)
            runBlocking { DeleteJob.run(spec, job) }
            val confirmed = complete && !denied
            assertEquals(if (confirmed) ItemOutcome.DONE else ItemOutcome.FAILED, job.results.first().outcome)
            assertEquals(if (confirmed) 1 else 0, provider.folderDeletes)
        }
    }

    @Test fun interruptedMoveDoesNotTreatAnUnavailableDocumentAsDeleted() {
        val provider = Provider()
        val (spec, next) = interruptedSafCopy(provider, move = true)
        next.state.getJSONObject("item1").put("phase", "deleting")
        provider.excluded = doc("a")
        FileSystems.register(object : FileSystem by provider {
            override fun stat(location: Location): Entry {
                if (location == doc("a")) throw FsException(FsError.IO, "Provider stopped")
                return provider.stat(location)
            }
        })
        runBlocking { TransferJob.run(spec, next) }
        val result = next.results.last { it.name == "folder/a" }
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertTrue(result.message.orEmpty().contains("Provider stopped"))
        assertTrue(doc("a") in provider.bytes)
        assertEquals("first", Files.readString(root.resolve("folder/a")))
    }

    @Test fun aProviderFailureDoesNotConfirmAnInterruptedDeletion() {
        val provider = Provider()
        val child = doc("child")
        provider.bytes[child] = byteArrayOf(1)
        FileSystems.register(provider)
        val spec = runBlocking { Operations.prepareDelete(listOf(provider.stat(dir))) }
        provider.excluded = child
        FileSystems.register(object : FileSystem by provider {
            override fun stat(location: Location): Entry {
                if (location == child) throw FsException(FsError.IO, "Provider stopped")
                return provider.stat(location)
            }
        })
        val job = FakeJobContext(recovered = true, state = JSONObject().put("deleting", "1"))
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals(ItemOutcome.FAILED, job.results.first().outcome)
        assertTrue(job.results.first().message.orEmpty().contains("Provider stopped"))
        assertEquals(0, provider.folderDeletes)
        assertTrue(child in provider.bytes)
    }

    @Test fun anInterruptedDocumentDeleteNeedsItsTreeRootToConfirmAbsence() {
        val tree = Location.Document("content://provider/tree/card%3Aa%2Bb+c", "card:a+b+c")
        val picked = tree.copy(documentId = "card:a+b+c/file")
        var present = true
        var available = true
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == tree || location == picked
            override fun parent(location: Location): Location? = null
            override fun stat(location: Location): Entry {
                if (!available || (location == picked && !present)) throw FsException(FsError.NOT_FOUND, "missing")
                return if (location == tree) Entry(tree, "c", EntryType.DIRECTORY) else Entry(picked, "file", EntryType.FILE, 1)
            }
        })
        val spec = runBlocking { Operations.prepareDelete(listOf(FileSystems.of(picked).stat(picked))) }
        present = false
        fun resume() = FakeJobContext(recovered = true, state = JSONObject().put("deleting", "0"))
        available = false
        val failure = assertThrows(FsException::class.java) { runBlocking { DeleteJob.run(spec, resume()) } }
        assertTrue(failure.cause is dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint)
        available = true
        val job = resume()
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals(ItemOutcome.DONE, job.results.single().outcome)
    }

    @Test fun interruptedSafChildMovedToASiblingFolderStaysUncertain() {
        val provider = Provider()
        val child = doc("child")
        provider.bytes[child] = byteArrayOf(1)
        FileSystems.register(provider)
        val spec = runBlocking { Operations.prepareDelete(listOf(provider.stat(dir))) }
        // The parent no longer lists the child, but its stable ID still resolves elsewhere in the grant.
        provider.bytes.clear()
        provider.movedAway = child
        val job = FakeJobContext(recovered = true, state = JSONObject().put("deleting", "1"))
        runBlocking { DeleteJob.run(spec, job) }
        assertEquals(ItemOutcome.FAILED, job.results.first().outcome)
        assertEquals(0, provider.folderDeletes)
    }

    @Test fun externalDocumentDeleteUsesTheConfirmedLocalInodeOrRequiresReconfirmation() {
        val id = root.fileName.toString()
        val location = Location.Document("content://com.android.externalstorage.documents/tree/$id", "primary:$id")
        val local = Location.Local("/storage/emulated/0/$id")
        var inode: Long? = 1
        val provider = object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == local || location == Location.Document(
                "content://com.android.externalstorage.documents/tree/$id", "primary:$id")
            override fun stat(location: Location) = Entry(location, id, EntryType.FILE, 1, 2,
                inode = if (location == local) inode else null, device = if (location == local) 42 else null)
            override fun deleteObserved(expected: Entry) = error("Deleted an unconfirmed document")
        }
        FileSystems.register(provider)
        for (original in listOf(1L, null)) {
            inode = original
            val spec = runBlocking { Operations.prepareDelete(listOf(provider.stat(location))) }
            if (original != null) assertEquals(original, spec.getJSONArray("plan").getJSONObject(0).getLong("inode"))
            inode = 2
            val job = FakeJobContext(recovered = true)
            runBlocking { DeleteJob.run(spec, job) }
            assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        }
    }

    /** The document is replaced after its last observation, or not at all. */
    @Test fun aDocumentReplacedJustBeforeItsDeletionIsKept() {
        val id = root.fileName.toString()
        val location = Location.Document("content://com.android.externalstorage.documents/tree/$id", "primary:$id")
        val local = Location.Local("/storage/emulated/0/$id")
        var inode = 1L
        var deleted = false
        val provider = object : FileSystem by JavaIoFileSystem {
            override fun handles(l: Location) = l == local || l == location
            override fun stat(l: Location) = Entry(l, id, EntryType.FILE, 1, 2,
                inode = if (l == local) inode else null, device = if (l == local) 42 else null)
            override fun deleteObserved(expected: Entry) { deleted = true }
        }
        FileSystems.register(provider)
        for (replaced in listOf(true, false)) {
            inode = 1
            val spec = runBlocking { Operations.prepareDelete(listOf(provider.stat(location))) }
            val fake = FakeJobContext()
            runBlocking {
                DeleteJob.run(spec, object : JobContext by fake {
                    override fun saveState(vararg paths: List<String>) { if (replaced && state.has("deleting")) inode = 2 }
                })
            }
            assertEquals(!replaced, deleted)
            val result = fake.results.single()
            assertEquals(if (replaced) ItemOutcome.FAILED else ItemOutcome.DONE, result.outcome)
            if (replaced) assertEquals("Source changed. Original kept.", result.message)
        }
    }

    @Test fun failedSafWriteReportsItsUnprovenStage() {
        val provider = Provider()
        provider.failWriteAt = 3
        FileSystems.register(provider)
        val source = Files.writeString(root.resolve("file"), "verified")
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson())).put("dest", dir.toJson())
            .put("move", true)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec, job) }
        // A partly written document has no inode and a new size, so it is never deleted.
        val stage = provider.bytes.keys.single()
        assertTrue(stage.name.startsWith(".fx-stage-"))
        assertEquals("ver", provider.bytes.getValue(stage).decodeToString())
        val result = job.results.single()
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertTrue(result.message!!, result.message!!.contains(stage.name))
        assertEquals("verified", Files.readString(source))
    }

    @Test fun safStageWithItsCreationObservationIsRemovedOnFailure() {
        val provider = Provider()
        // The provider rejects the first write, so the stage still matches its creation observation.
        provider.failWriteAt = 0
        FileSystems.register(provider)
        val source = Files.writeString(root.resolve("file"), "verified")
        val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson())).put("dest", dir.toJson())
            .put("move", true)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec, job) }
        assertTrue(provider.bytes.isEmpty())
        assertEquals(ItemOutcome.FAILED, job.results.single().outcome)
        assertFalse(job.results.single().message!!.contains(".fx-stage-"))
    }

    private fun interruptedSafCopy(provider: Provider, move: Boolean = false): Pair<JSONObject, FakeJobContext> {
        provider.bytes[doc("a")] = "first".toByteArray()
        provider.bytes[doc("b")] = "second".toByteArray()
        FileSystems.register(provider)
        FileSystems.register(TransferTestFs(root))
        val spec = JSONObject().put("sources", JSONArray().put(dir.toJson())).put("dest", root.loc().toJson())
            .put("move", move)
        val first = FakeJobContext()
        val cut = object : JobContext by first {
            override fun commit(result: ItemResult, vararg paths: List<String>) {
                first.commit(result, *paths)
                throw CancellationException()
            }
        }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, cut) } }
        assertEquals("first", Files.readString(root.resolve("folder/a")))
        val next = FakeJobContext(recovered = true, state = first.state)
        next.results.addAll(first.results)
        return spec to next
    }

    @Test fun safSourceDeletedWhilePausedFailsOnlyThatItem() {
        val provider = Provider()
        val (spec, next) = interruptedSafCopy(provider)
        provider.bytes.remove(doc("b"))
        runBlocking { TransferJob.run(spec, next) }
        val gone = next.results.single { it.name == "folder/b" }
        assertEquals(ItemOutcome.FAILED, gone.outcome)
        assertEquals("Source no longer exists", gone.message)
        assertFalse(Files.exists(root.resolve("folder/b")))
        assertEquals("first", Files.readString(root.resolve("folder/a")))
        assertTrue(next.results.any { it.name == "folder" })
    }

    @Test fun safChildDeletedBeforeDeleteJobFailsOnlyThatChild() {
        val provider = Provider()
        provider.bytes[doc("a")] = byteArrayOf(1)
        provider.bytes[doc("b")] = byteArrayOf(2)
        FileSystems.register(provider)
        val spec = runBlocking { Operations.prepareDelete(listOf(provider.stat(dir))) }
        provider.bytes.remove(doc("b"))
        val job = FakeJobContext()
        runBlocking { DeleteJob.run(spec, job) }
        val byName = job.results.associateBy { it.name }
        assertEquals(ItemOutcome.FAILED, byName.getValue("folder/b").outcome)
        assertEquals("Source no longer exists", byName.getValue("folder/b").message)
        assertEquals(ItemOutcome.DONE, byName.getValue("folder/a").outcome)
        assertEquals(ItemOutcome.SKIPPED, byName.getValue("folder").outcome)
        assertTrue(provider.bytes.isEmpty())
        assertEquals(0, provider.folderDeletes)
    }

    @Test fun stageCreatedButNeverObservedIsNamed() {
        // The lookup after a failed create or stat fails, finds the stage, or finds nothing.
        for (lookup in listOf("unavailable", "found", "absent")) {
            val provider = Provider()
            if (lookup == "absent") provider.failCreate = true else provider.failStatAfterCreate = true
            provider.indexedLookup = lookup != "unavailable"
            FileSystems.register(provider)
            val source = Files.writeString(root.resolve("file"), "verified")
            val spec = JSONObject().put("sources", JSONArray().put(source.loc().toJson())).put("dest", dir.toJson())
                .put("move", true)
            val job = FakeJobContext()
            runBlocking { TransferJob.run(spec, job) }
            val result = job.results.single()
            assertEquals(lookup, ItemOutcome.FAILED, result.outcome)
            if (lookup == "absent") {
                assertTrue(provider.bytes.isEmpty())
                assertFalse(result.message!!, result.message!!.contains(".fx-stage-"))
            } else {
                // Never observed, so never proven ours: kept and named.
                val stage = provider.bytes.keys.single()
                assertTrue(stage.name.startsWith(".fx-stage-"))
                assertTrue(result.message!!, result.message!!.contains(stage.name))
            }
            assertEquals("verified", Files.readString(source))
            Files.delete(source)
        }
    }

    @Test fun deniedLookupOfADeletedSafSourceCountsAsGone() {
        val provider = Provider()
        val (spec, next) = interruptedSafCopy(provider)
        provider.bytes.remove(doc("b"))
        provider.forbiddenLookup = doc("b")
        runBlocking { TransferJob.run(spec, next) }
        assertEquals("Source no longer exists", next.results.single { it.name == "folder/b" }.message)
    }

    @Test fun copiedSafSourceDeletedBeforeRemovalIsReportedAsCopied() {
        val provider = Provider()
        val (spec, next) = interruptedSafCopy(provider, move = true)
        provider.bytes.remove(doc("a"))
        runBlocking { TransferJob.run(spec, next) }
        val copied = next.results.last { it.name == "folder/a" }
        assertEquals(ItemOutcome.FAILED, copied.outcome)
        assertEquals("Copied. Source no longer exists", copied.message)
        assertEquals("first", Files.readString(root.resolve("folder/a")))
        assertEquals("second", Files.readString(root.resolve("folder/b")))
        assertEquals(0, provider.folderDeletes)
    }

    @Test fun renamedOrReplacedSafSourcesStillPause() {
        for (variant in listOf("renamed", "replaced")) {
            val provider = Provider()
            val (spec, next) = interruptedSafCopy(provider)
            if (variant == "renamed") provider.names[doc("b")] = "renamed"
            else {
                provider.bytes.remove(doc("b"))
                provider.bytes[dir.copy(documentId = "folder/other").also { provider.names[it] = "b" }] = byteArrayOf(1)
            }
            val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, next) } }
            assertTrue(variant, failure.cause is dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint)
            assertFalse(Files.exists(root.resolve("folder/b")))
            root.resolve("folder").toFile().deleteRecursively()
        }
    }

    private data class MidReplace(val job: FakeJobContext, val target: Path, val spec: JSONObject)

    /** A child is mid-replace under a SAF folder that the user deletes while the job is paused. */
    private fun midReplaceUnderDeletedSafFolder(
        resumeFs: (JSONObject) -> TransferTestFs,
        pauses: Boolean = false,
    ): MidReplace {
        val provider = Provider()
        val sub = doc("sub")
        val replaced = sub.copy(documentId = "folder/sub/c")
        val untouched = sub.copy(documentId = "folder/sub/d")
        provider.folders.add(sub)
        provider.bytes[replaced] = "new".toByteArray()
        provider.bytes[untouched] = "more".toByteArray()
        FileSystems.register(provider)
        val target = Files.createDirectories(root.resolve("out/folder/sub")).resolve("c")
        Files.writeString(target, "old")
        val out = root.resolve("out")
        // Process death after the original moved to its backup, before publication finished.
        FileSystems.register(object : TransferTestFs(root) {
            override fun replaceRecoverably(
                staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
                verifyOriginal: dev.muntedcrocodile.filexplorer.fs.PublicationVerifier?,
                verifyPublished: dev.muntedcrocodile.filexplorer.fs.PublicationVerifier?,
                beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
            ): Location {
                Files.move(target, target.resolveSibling(backupName))
                throw CancellationException()
            }
        })
        val spec = JSONObject().put("sources", JSONArray().put(dir.toJson())).put("dest", out.loc().toJson())
            .put("move", true)
        val first = FakeJobContext { _, _ -> dev.muntedcrocodile.filexplorer.jobs.ConflictDecision(
            dev.muntedcrocodile.filexplorer.jobs.ConflictChoice.REPLACE) }
        assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, first) } }
        assertFalse(Files.exists(target))
        // The user deletes the source subfolder while the job is paused.
        provider.folders.remove(sub)
        provider.bytes.remove(replaced)
        provider.bytes.remove(untouched)
        FileSystems.register(resumeFs(first.state))
        val next = FakeJobContext(recovered = true, state = first.state) { _, _ -> error("Repeated conflict") }
        next.results.addAll(first.results)
        if (pauses) {
            val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, next) } }
            assertTrue(failure.cause is dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint)
        } else runBlocking { TransferJob.run(spec, next) }
        assertEquals(0, provider.folderDeletes)
        return MidReplace(next, target, spec)
    }

    @Test fun failedRecoveryOfAMissingSafSourceStillNamesTheBackupAndStage() {
        for (failure in listOf("lookup", "restore", "folder")) {
            val sub = root.resolve("out/folder/sub")
            // An unverifiable saved destination folder pauses the job instead of failing items.
            val (next, target) = midReplaceUnderDeletedSafFolder(pauses = failure == "folder", resumeFs = {
                object : TransferTestFs(root) {
                    override fun stat(location: Location): Entry {
                        val path = Path.of((location as Location.Local).path)
                        if (failure == "lookup" && path.fileName.toString().startsWith(".fx-backup-") ||
                            // After the live-folder check, while recovering the missing folder.
                            failure == "folder" && path == sub &&
                            Thread.currentThread().stackTrace.any { it.methodName.startsWith("recoverMissing") })
                            throw FsException(FsError.IO, "Provider process died")
                        return super.stat(location)
                    }
                    override fun restoreBackupExclusive(backup: Entry, name: String) {
                        if (failure == "restore") throw FsException(FsError.IO, "Provider process died")
                        super.restoreBackupExclusive(backup, name)
                    }
                }
            })
            val names = Files.list(sub).use { it.toList() }.map { it.fileName.toString() }
            val stage = names.single { it.startsWith(".fx-stage-") }
            val backup = names.single { it.startsWith(".fx-backup-") }
            assertFalse(Files.exists(target))
            assertEquals("old", Files.readString(sub.resolve(backup)))
            val byName = next.results.associateBy { it.name }
            if (failure == "folder") {
                assertFalse(byName.keys.any { it.startsWith("folder/sub") })
            } else {
                for (name in listOf("folder/sub", "folder/sub/c", "folder/sub/d"))
                    assertEquals("$failure $name", ItemOutcome.FAILED, byName.getValue(name).outcome)
                val message = byName.getValue("folder/sub/c").message!!
                assertTrue("$failure: $message", message.contains(stage) && message.contains(backup) &&
                    message.contains("Source no longer exists"))
                assertTrue("$failure: $message", message.endsWith(". Look in $sub.") && ".." !in message)
            }
            root.resolve("out").toFile().deleteRecursively()
        }
    }

    @Test fun missingSafFolderRestoresItsChildsBackupAndReportsEveryDescendant() {
        val (next, target) = midReplaceUnderDeletedSafFolder({ TransferTestFs(root) })
        assertEquals("old", Files.readString(target))
        val left = Files.list(target.parent).use { it.toList() }.map { it.fileName.toString() }.sorted()
        assertEquals(2, left.size)
        val stage = left.first()
        assertTrue(stage, stage.startsWith(".fx-stage-"))
        // The stage holds the only copy of the deleted source, so it is named instead of removed.
        assertEquals("new", Files.readString(target.resolveSibling(stage)))
        val byName = next.results.associateBy { it.name }
        for (name in listOf("folder/sub", "folder/sub/c", "folder/sub/d")) {
            assertEquals(name, ItemOutcome.FAILED, byName.getValue(name).outcome)
        }
        assertEquals("Restored c after interrupted publication. Source no longer exists. Check $stage.",
            byName.getValue("folder/sub/c").message)
        assertTrue(byName.getValue("folder/sub").message!!.startsWith("Source no longer exists"))
        assertEquals("Source no longer exists", byName.getValue("folder/sub/d").message)
    }

    /** The destination folder can't be confirmed between the saved restore intent and the restore. */
    private fun pausedBeforeRestoringAMissingSource(): MidReplace {
        val sub = root.resolve("out/folder/sub")
        var pauses = 0
        val paused = midReplaceUnderDeletedSafFolder(pauses = true, resumeFs = { state ->
            object : TransferTestFs(root) {
                override fun stat(location: Location): Entry {
                    val restoring = state.keys().asSequence().any {
                        it.startsWith("item") && state.getJSONObject(it).optString("phase") == "restoring"
                    }
                    if (restoring && pauses == 0 && location == sub.loc()) {
                        pauses++
                        throw FsException(FsError.IO, "Provider process died")
                    }
                    return super.stat(location)
                }
                override fun restoreBackupExclusive(backup: Entry, name: String) {
                    assertEquals("Restored without confirming the folder", 1, pauses)
                    super.restoreBackupExclusive(backup, name)
                }
            }
        })
        assertEquals(1, pauses)
        assertFalse(paused.job.results.any { it.name == "folder/sub/c" })
        assertFalse(Files.exists(paused.target))
        return paused
    }

    private fun hidden(dir: Path, prefix: String) = Files.list(dir).use { it.toList() }
        .map { it.fileName.toString() }.filter { it.startsWith(prefix) }

    @Test fun restorePausedBeforeItStartedIsRetriedForAMissingSource() {
        val (job, target, spec) = pausedBeforeRestoringAMissingSource()
        runBlocking { TransferJob.run(spec, job) }
        assertEquals("old", Files.readString(target))
        assertEquals(emptyList<String>(), hidden(target.parent, ".fx-backup-"))
        val stage = hidden(target.parent, ".fx-stage-").single()
        assertEquals("new", Files.readString(target.resolveSibling(stage)))
        assertEquals("Restored c after interrupted publication. Source no longer exists. Check $stage.",
            job.results.single { it.name == "folder/sub/c" }.message)
    }

    /** The first restore arrives while the job sends it again, or the server has copied but not deleted yet. */
    private fun lateRestoreForAMissingSource(copies: Boolean): Pair<String, String> {
        val (job, target, spec) = pausedBeforeRestoringAMissingSource()
        val backup = hidden(target.parent, ".fx-backup-").single()
        FileSystems.register(object : TransferTestFs(root) {
            override fun restoreBackupExclusive(backup: Entry, name: String) {
                if (copies) Files.copy(target.resolveSibling(backup.name), target) else super.restoreBackupExclusive(backup, name)
                throw FsException(FsError.NOT_FOUND, "Not found: ${backup.name}")
            }
        })
        runBlocking { TransferJob.run(spec, job) }
        assertEquals("old", Files.readString(target))
        return job.results.single { it.name == "folder/sub/c" }.message!! to backup
    }

    @Test fun aLateRestoreForAMissingSourceDoesNotNameTheBackup() {
        val (message, backup) = lateRestoreForAMissingSource(copies = false)
        assertTrue(message, message.startsWith("The original should be back under its own name. Check c. Source no longer exists."))
        assertFalse(message, message.contains(backup))
    }

    @Test fun aHalfDoneRestoreForAMissingSourceNamesBothFiles() {
        val (message, backup) = lateRestoreForAMissingSource(copies = true)
        assertTrue(message, message.startsWith("Restore unconfirmed. Check c.") && "The old file may be $backup, the new one .fx-stage-" in message)
    }

    @Test fun retriedRestoreStillRefusesAReplacedBackup() {
        val (job, target, spec) = pausedBeforeRestoringAMissingSource()
        val backup = target.resolveSibling(hidden(target.parent, ".fx-backup-").single())
        Files.move(backup, root.resolve("original"))
        Files.writeString(backup, "not the original")
        runBlocking { TransferJob.run(spec, job) }
        assertFalse(Files.exists(target))
        assertEquals("not the original", Files.readString(backup))
        assertTrue(job.results.single { it.name == "folder/sub/c" }.message!!.contains(backup.fileName.toString()))
    }

    @Test fun resumeAfterTheOriginalIsAlreadyBackLeavesItAlone() {
        val (job, target, spec) = pausedBeforeRestoringAMissingSource()
        val backup = hidden(target.parent, ".fx-backup-").single()
        Files.move(target.resolveSibling(backup), target)
        val inode = Files.getAttribute(target, "unix:ino")
        runBlocking { TransferJob.run(spec, job) }
        assertEquals("old", Files.readString(target))
        assertEquals(inode, Files.getAttribute(target, "unix:ino"))
        assertEquals("new", Files.readString(target.resolveSibling(hidden(target.parent, ".fx-stage-").single())))
        val result = job.results.single { it.name == "folder/sub/c" }
        assertEquals(ItemOutcome.FAILED, result.outcome)
        assertFalse(result.message, result.message!!.contains(backup))
    }

    @Test fun safSourceStillResolvingOutsideItsParentStillPauses() {
        val provider = Provider()
        val (spec, next) = interruptedSafCopy(provider)
        // The ID still resolves but its parent no longer lists it: not a plain absence.
        provider.excluded = doc("b")
        val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, next) } }
        assertTrue(failure.cause is dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint)
        assertFalse(Files.exists(root.resolve("folder/b")))
    }

    @Test fun sameGrantDoesNotAuthorizeDeletingAChildOutsideThePlannedParent() {
        val provider = Provider()
        val original = doc("child")
        val outside = dir.copy(documentId = "elsewhere/child")
        provider.bytes[original] = "original".toByteArray()
        provider.bytes[outside] = "unrelated".toByteArray()
        provider.excluded = outside
        FileSystems.register(provider)
        val spec = runBlocking { Operations.prepareDelete(listOf(provider.stat(dir))) }
        spec.getJSONArray("plan").getJSONObject(1).put("location", outside.toJson())
            .put("size", provider.bytes.getValue(outside).size)
        val failure = assertThrows(FsException::class.java) { runBlocking { DeleteJob.run(spec, FakeJobContext()) } }
        assertEquals(FsError.INVALID, failure.error)
        assertEquals(setOf(original, outside), provider.bytes.keys)
        assertEquals(0, provider.folderDeletes)
    }

    @Test fun aMoveThatCannotSafelyRemoveAnEmptyFolderSaysWhyItIsKept() {
        val provider = Provider()
        FileSystems.register(provider)
        FileSystems.register(TransferTestFs(root))
        val spec = JSONObject().put("sources", JSONArray().put(dir.toJson())).put("dest", root.loc().toJson())
            .put("move", true)
        val first = FakeJobContext()
        runBlocking { TransferJob.run(spec, first) }
        val result = first.results.single()
        assertEquals(ItemResult("folder", ItemOutcome.DONE,
            "Source folder kept. This storage cannot guarantee that only an empty folder will be deleted."), result)
        assertFalse(TransferJob.hasIncompleteItems(first.state))
        val next = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
        next.results.addAll(first.results)
        runBlocking { TransferJob.run(spec, next) }
        assertEquals(first.results, next.results)
        assertEquals(0, provider.folderDeletes)
        assertTrue(Files.isDirectory(root.resolve("folder")))
    }

    @Test fun copyMoveKeepsTheSafFolderEvenAfterDeletingItsVerifiedChild() {
        val provider = Provider()
        provider.bytes[doc("child")] = "verified".toByteArray()
        FileSystems.register(provider)
        FileSystems.register(TransferTestFs(root))
        val spec = JSONObject().put("sources", JSONArray().put(dir.toJson())).put("dest", root.loc().toJson())
            .put("move", true)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec, job) }
        assertEquals("verified", Files.readString(root.resolve("folder/child")))
        assertTrue(provider.bytes.isEmpty())
        assertEquals(0, provider.folderDeletes)
        assertEquals("retained", job.state.getJSONObject("item0").getString("phase"))
        assertEquals(ItemOutcome.DONE, job.results.last().outcome)
        assertTrue(job.results.last().message!!.contains("Source folder kept"))
        val next = FakeJobContext(recovered = true, state = job.state)
        next.results.addAll(job.results)
        runBlocking { TransferJob.run(spec, next) }
        assertEquals(0, provider.folderDeletes)
    }

    @Test fun safMissesAndBothPublicationPhasesShareOneListing() {
        val provider = Provider()
        FileSystems.register(provider)
        val sources = List(20) { Files.writeString(root.resolve("file$it"), "data").loc().toJson() }
        val spec = JSONObject().put("sources", JSONArray(sources)).put("dest", dir.toJson()).put("move", false)
        val job = FakeJobContext()
        runBlocking { TransferJob.run(spec, job) }
        assertEquals(20, job.results.count { it.outcome == ItemOutcome.DONE })
        assertEquals(20, provider.bytes.size)
        assertEquals(1, provider.listings)
    }

    @Test fun finishedSafCopiesAreStillLookedUpOnRestart() {
        for (renamed in listOf(false, true)) {
            val provider = Provider()
            FileSystems.register(provider)
            val sources = listOf("a", "b").map { Files.writeString(root.resolve(it), it).loc().toJson() }
            val spec = JSONObject().put("sources", JSONArray(sources)).put("dest", dir.toJson()).put("move", false)
            val first = FakeJobContext()
            val cut = object : JobContext by first {
                override fun commit(result: ItemResult, vararg paths: List<String>) {
                    first.commit(result, *paths)
                    throw CancellationException()
                }
            }
            assertThrows(CancellationException::class.java) { runBlocking { TransferJob.run(spec, cut) } }
            val receipt = first.state.getJSONObject("item0")
            assertEquals(setOf("name", "phase", "final"), receipt.keys().asSequence().toSet())
            assertEquals(setOf("location", "name", "type"), receipt.getJSONObject("final").keys().asSequence().toSet())
            val next = FakeJobContext(recovered = true, state = JSONObject(first.state.toString()))
            next.results.addAll(first.results)
            if (renamed) {
                provider.names[doc("a")] = "renamed"
                val failure = assertThrows(FsException::class.java) { runBlocking { TransferJob.run(spec, next) } }
                assertTrue(failure.cause is dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint)
                assertFalse(doc("b") in provider.bytes)
            } else {
                runBlocking { TransferJob.run(spec, next) }
                assertEquals(setOf(doc("a"), doc("b")), provider.bytes.keys)
                assertEquals(2, next.results.count { it.outcome == ItemOutcome.DONE })
            }
        }
    }

    @Test fun safConflictInvalidatesOnlyTheStaleParentIndex() {
        val provider = Provider()
        val fs = DocumentTransfer(provider)
        assertThrows(FsException::class.java) { fs.child(dir, "late") }
        provider.bytes[doc("late")] = "new".toByteArray()
        assertThrows(FsException::class.java) { fs.createFile(dir, "late") }
        assertEquals(doc("late"), fs.child(dir, "late"))
        assertEquals(2, provider.listings)
        assertEquals("new", provider.bytes.getValue(doc("late")).decodeToString())
    }

    @Test fun backendWithoutAnIdentityOrConditionalDeleteKeepsTheFile() {
        val path = Files.writeString(root.resolve("unguarded"), "original")
        // The shared host backend reports an inode and device. Drop them to model a backend without either.
        val expected = JavaIoFileSystem.stat(path.loc()).copy(inode = null, device = null)
        val error = assertThrows(FsException::class.java) { JavaIoFileSystem.deleteObserved(expected) }
        assertEquals(FsError.UNSUPPORTED, error.error)
        assertEquals("original", Files.readString(path))
    }

    @Test fun safPublicationCanStopDuringCopyAndReadback() {
        for (cut in listOf(3, 7)) {
            val provider = Provider()
            provider.bytes[doc("stage")] = "original".toByteArray()
            val fs = DocumentTransfer(provider)
            var calls = 0
            assertThrows(CancellationException::class.java) {
                fs.publishDocument(dir, doc("stage"), "target", check = {
                    if (++calls == cut) throw CancellationException()
                })
            }
            assertEquals(setOf(doc("stage"), doc("target")), provider.bytes.keys)
        }
    }

    private fun davFolder(tag: String? = null, modified: Long? = null) =
        Entry(Location.Remote("dav", "/folder"), "folder", EntryType.DIRECTORY, etag = tag, modified = modified)

    @Test fun webDavCollectionUsesTheJournalledNameAndConditionalExclusiveMove() = collectionDelete("\"current\"")
    @Test fun explicitWebDavCollectionDeleteWorksWithoutAnEtag() = collectionDelete(null)
    @Test fun explicitWebDavCollectionDeleteRefusesWeakValidators() = collectionDelete("W/\"weak\"")

    @Test fun missingSelfAndCappedWebDavListingsNeverAuthorizeCollectionDeletion() {
        val profile = Connection("dav", Protocol.WEBDAV, "Test", "example.invalid")
        val self = """<response><href>/folder/</href><propstat><prop><resourcetype><collection/></resourcetype>
            </prop><status>HTTP/1.1 200 OK</status></propstat></response>"""
        val hidden = webDavIsolationName("folder")
        val methods = mutableListOf<String>()
        var body = ""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            methods.add(request.method)
            Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).message("fixture")
                .code(207).body(body.toResponseBody()).build()
        }.build()
        WebDavSession(profile, client, WebDavSession.baseUrl(profile), HttpAuth("", "", profile.host, 443)).use { dav ->
            for (response in listOf("", self + "<!--" + "x".repeat(WebDavXml.MAX_BYTES) + "-->")) {
                body = """<multistatus xmlns="DAV:">$response</multistatus>"""
                assertFalse(dav.listing("/folder").complete)
                assertThrows(FsException::class.java) {
                    dav.deleteObserved("/folder", davFolder(), hidden)
                }
            }
        }
        assertEquals(List(4) { "PROPFIND" }, methods)
    }

    @Test fun weakCollectionVersionChangeStopsBeforeIsolation() {
        collectionDelete("W/\"current\"", expectedTag = "W/\"old\"")
        collectionDelete("W/\"current\"", expectedModified = 123)
    }

    private fun collectionDelete(tag: String?, expectedTag: String? = tag, expectedModified: Long? = null) {
        val hidden = webDavIsolationName("folder")
        val profile = Connection("dav", Protocol.WEBDAV, "Test", "example.invalid")
        val moves = mutableListOf<okhttp3.Request>()
        val methods = mutableListOf<String>()
        val validator = tag?.let { "<getetag>$it</getetag>" }.orEmpty()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            methods.add(request.method)
            val resource = """<multistatus xmlns="DAV:"><response><href>${request.url.encodedPath}</href><propstat><prop>
                <resourcetype><collection/></resourcetype>$validator</prop>
                <status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"""
            val code = when (request.method) {
                "PROPFIND" -> 207
                "MOVE" -> { moves.add(request); 201 }
                "DELETE" -> 204
                else -> error(request.method)
            }
            Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).message("fixture")
                .code(code).body((if (code == 207) resource else "").toResponseBody()).build()
        }.build()
        WebDavSession(profile, client, WebDavSession.baseUrl(profile), HttpAuth("", "", profile.host, 443)).use {
            if (expectedTag != tag || expectedModified != null) {
                assertThrows(FsException::class.java) {
                    it.deleteObserved("/folder", davFolder(expectedTag, expectedModified), hidden)
                }
                assertEquals(listOf("PROPFIND"), methods)
                return
            }
            if (tag?.startsWith("W/") == true) {
                // A weak validator cannot condition the recursive DELETE. Restore instead.
                val error = assertThrows(FsException::class.java) { it.deleteObserved("/folder", davFolder(tag), hidden) }
                assertEquals(FsError.UNSUPPORTED, error.error)
            } else {
                it.deleteObserved("/folder", davFolder(tag), hidden)
                it.restoreBackup("/$hidden", "/folder", EntryType.DIRECTORY)
            }
        }
        if (tag?.startsWith("W/") == true) {
            assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "MOVE"), methods)
            assertTrue(moves.last().header("Destination")!!.endsWith("/folder/"))
            assertTrue(moves.all { it.header("Overwrite") == "F" })
            return
        }
        assertEquals(2, moves.size)
        assertTrue(moves.first().header("Destination")!!.endsWith("/$hidden/"))
        assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "DELETE", "MOVE"), methods)
        assertEquals(tag?.takeUnless { it.startsWith("W/") }, moves.first().header("If-Match"))
        assertEquals("/$hidden/", moves.last().url.encodedPath)
        assertTrue(moves.last().header("Destination")!!.endsWith("/folder/"))
        assertTrue(moves.all { it.header("Overwrite") == "F" })
    }

    /** Apache's tag for a folder is weak for a second after its last child is deleted. */
    @Test fun aWebDavFolderTagMayOnlyChangeFromWeakToStrong() {
        val time = "<getlastmodified>Wed, 01 Jan 2025 00:00:00 GMT</getlastmodified>"
        val modified = 1_735_689_600_000L
        val late = """<response><href>/folder/late</href><propstat><prop><resourcetype/></prop>
            <status>HTTP/1.1 200 OK</status></propstat></response>"""
        val profile = Connection("dav", Protocol.WEBDAV, "Test", "example.invalid")
        // What is sent when the job saw the folder with one tag and time, and the server now has another.
        fun delete(seen: String?, now: String?, seenTime: Long? = modified, nowTime: String = time, child: String = ""): List<String> {
            val methods = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                methods.add(request.method)
                if (request.method == "DELETE") assertEquals(now, request.header("If-Match"))
                val tag = now?.let { "<getetag>$it</getetag>" }.orEmpty()
                val inside = child.takeIf { request.header("Depth") == "1" }.orEmpty()
                val listing = """<multistatus xmlns="DAV:"><response><href>${request.url.encodedPath}</href><propstat><prop>
                    <resourcetype><collection/></resourcetype>$tag$nowTime</prop>
                    <status>HTTP/1.1 200 OK</status></propstat></response>$inside</multistatus>"""
                val code = when (request.method) { "PROPFIND" -> 207; "MOVE" -> 201; else -> 204 }
                Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).message("fixture")
                    .code(code).body((if (code == 207) listing else "").toResponseBody()).build()
            }.build()
            WebDavSession(profile, client, WebDavSession.baseUrl(profile), HttpAuth("", "", profile.host, 443)).use { dav ->
                val failure = runCatching {
                    dav.deleteObserved("/folder", davFolder(seen, seenTime), webDavIsolationName("folder"))
                }.exceptionOrNull()
                assertTrue("$failure", failure == null || failure is FsException)
                assertEquals("DELETE" in methods, failure == null)
            }
            return methods
        }
        val deleted = listOf("PROPFIND", "MOVE", "PROPFIND", "DELETE")
        val refused = listOf("PROPFIND")
        assertEquals(deleted, delete("W/\"a\"", "\"a\""))
        assertEquals(deleted, delete("\"a\"", "\"a\""))
        assertEquals(refused, delete("W/\"a\"", "\"b\""))
        assertEquals(refused, delete("\"a\"", "\"b\""))
        assertEquals(refused, delete("W/\"a\"", null))
        assertEquals(refused, delete(null, "\"a\""))
        assertEquals(refused, delete("W/a", "a"))
        assertEquals(refused, delete("W/\"a\"", "\"a\"", seenTime = modified - 1_000))
        assertEquals(refused, delete("W/\"a\"", "\"a\"", seenTime = null, nowTime = ""))
        assertEquals(refused, delete("W/\"a\"", "\"a\"", child = late))
    }

    @Test fun webDavNeverReplacesTheVerifiedValidatorWithAFreshOne() {
        var tag = "\"new\""
        val deleted = mutableListOf<String?>()
        val profile = Connection("dav", Protocol.WEBDAV, "Test", "example.invalid")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val delete = request.method == "DELETE"
            if (delete) deleted.add(request.header("If-Match"))
            val resource = """<multistatus xmlns="DAV:"><response><href>/file</href><propstat><prop>
                <resourcetype/><getetag>$tag</getetag><getcontentlength>4</getcontentlength></prop>
                <status>HTTP/1.1 200 OK</status></propstat></response></multistatus>"""
            Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).message("fixture")
                .code(if (delete) 204 else 207).body((if (delete) "" else resource).toResponseBody()).build()
        }.build()
        WebDavSession(profile, client, WebDavSession.baseUrl(profile), HttpAuth("", "", profile.host, 443)).use {
            // The recorded observation, as RemoteFileSystem passes it.
            fun seen(etag: String) = Entry(Location.Remote("dav", "/file"), "file", EntryType.FILE, size = 4, etag = etag)
            assertThrows(FsException::class.java) { it.deleteObserved("/file", seen("\"verified\"")) }
            assertTrue(deleted.isEmpty())
            tag = "\"verified\""
            it.deleteObserved("/file", seen(tag))
            assertEquals(listOf(tag), deleted)
        }
    }
}
