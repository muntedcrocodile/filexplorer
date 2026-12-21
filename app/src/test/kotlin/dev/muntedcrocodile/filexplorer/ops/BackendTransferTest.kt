// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ops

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
import dev.muntedcrocodile.filexplorer.remote.TrustedHostKey
import dev.muntedcrocodile.filexplorer.remote.checkedSmbDeleteType
import dev.muntedcrocodile.filexplorer.remote.deleteSmbEntry
import dev.muntedcrocodile.filexplorer.remote.WebDavSession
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

    @Test fun smbHandleMustMatchIndexAndVersionBeforeDisposition() {
        val expected = Entry(Location.Remote("share", "/file"), "file", EntryType.FILE,
            size = 5, modified = 10, changed = 20, inode = 30, links = 1)
        val same = RemoteStat("/file", "file", EntryType.FILE, size = 5, modified = 10,
            changed = 20, inode = 30, links = 1)
        for (actual in listOf(same, same.copy(inode = null), same.copy(inode = 31), same.copy(modified = 11),
                same.copy(changed = 21), same.copy(size = 4), same.copy(type = EntryType.DIRECTORY))) {
            var closed = false
            var deleted = false
            val failure = runCatching {
                deleteSmbEntry(open = { _, _ -> AutoCloseable { closed = true } },
                    type = { checkedSmbDeleteType(expected, actual) },
                    markDeleted = { assertFalse(closed); deleted = true })
            }.exceptionOrNull()
            assertTrue(closed)
            assertEquals(actual == same, deleted)
            if (actual != same) assertEquals(FsError.INVALID, (failure as FsException).error)
        }
        assertThrows(FsException::class.java) { checkedSmbDeleteType(expected.copy(inode = null), same.copy(inode = null)) }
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
        var folderDeletes = 0
        var excluded: Location? = null
        val bytes = mutableMapOf<Location, ByteArray>()
        override fun handles(location: Location) = location is Location.Document && location.treeUri == dir.treeUri
        override fun parent(location: Location) = if (location == dir) null else dir
        override fun list(dir: Location): Listing {
            listings++
            return Listing(bytes.keys.filter { it != excluded }.map { stat(it) })
        }
        override fun child(dir: Location, name: String): Location = error("Unindexed provider lookup")
        override fun stat(location: Location): Entry {
            if (location == dir) return Entry(dir, "folder", EntryType.DIRECTORY)
            val data = bytes[location] ?: throw FsException(FsError.NOT_FOUND, "missing")
            return Entry(location, location.name, EntryType.FILE, data.size.toLong(), synthetic = setOf("deletable"))
        }
        override fun capabilities(location: Location) = Capabilities(write = true, publishNoReplace = true, publishByCopy = true)
        override fun createFile(dir: Location, name: String): Location {
            val location = doc(name)
            if (location in bytes) throw FsException(FsError.EXISTS, "conflict")
            bytes[location] = byteArrayOf()
            return location
        }
        override fun openInput(location: Location, offset: Long) = bytes.getValue(location).inputStream()
        override fun openOutput(location: Location) = object : ByteArrayOutputStream() {
            override fun close() { bytes[location] = toByteArray() }
        }
        override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit) =
            super<FileSystem>.writeWithReceipt(location, write)
        override fun delete(location: Location) {
            if (location == dir) folderDeletes++
            bytes.remove(location)
        }
        override fun deleteObserved(expected: Entry) = super<FileSystem>.deleteObserved(expected)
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
        val expected = JavaIoFileSystem.stat(path.loc())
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

    @Test fun webDavCollectionUsesTheJournalledNameAndConditionalExclusiveMove() = collectionDelete("\"current\"")
    @Test fun explicitWebDavCollectionDeleteWorksWithoutAnEtag() = collectionDelete(null)
    @Test fun explicitWebDavCollectionDeleteOmitsWeakValidators() = collectionDelete("W/\"weak\"")

    private fun collectionDelete(tag: String?) {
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
            it.deleteObserved("/folder", EntryType.DIRECTORY, tag, hidden)
            it.restoreBackup("/$hidden", "/folder", EntryType.DIRECTORY)
        }
        assertEquals(2, moves.size)
        assertTrue(moves.first().header("Destination")!!.endsWith("/$hidden/"))
        assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "DELETE", "MOVE"), methods)
        assertEquals(tag?.takeUnless { it.startsWith("W/") }, moves.first().header("If-Match"))
        assertEquals("/$hidden/", moves.last().url.encodedPath)
        assertTrue(moves.last().header("Destination")!!.endsWith("/folder/"))
        assertTrue(moves.all { it.header("Overwrite") == "F" })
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
            assertThrows(FsException::class.java) { it.deleteObserved("/file", EntryType.FILE, "\"verified\"") }
            assertTrue(deleted.isEmpty())
            tag = "\"verified\""
            it.deleteObserved("/file", EntryType.FILE, tag)
            assertEquals(listOf(tag), deleted)
        }
    }
}
