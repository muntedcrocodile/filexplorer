// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.ops.ChecksumJob
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import dev.muntedcrocodile.filexplorer.ops.Operations
import dev.muntedcrocodile.filexplorer.ui.DialogRequest
import dev.muntedcrocodile.filexplorer.ui.currentEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Jobs that read an opened archive get its copy and password from the tab that started them. */
class ArchiveAccessTest {
    private val root = TestEnv.init()
    private val out: Path = Files.createDirectory(root.resolve("out"))
    private val previousClock = PasswordCache.clock
    private val previousControl = ArchivePasswords.jobControl
    private val queues = ArrayList<Jobs>()
    private val both = arrayOf("one" to "first", "two" to "second")

    @After fun stop() {
        queues.forEach { it.stop() }
        ArchivePasswords.clearAll()
        ArchivePasswords.jobControl = previousControl
        PasswordCache.clock = previousClock
        ArchiveStaging.connectionExists = { true }
        ArchiveStaging.tabsAt(emptyMap())
    }

    // --- archives ---

    private fun zip(vararg members: Pair<String, String>, password: String? = null): ByteArray {
        val bytes = ByteArrayOutputStream()
        if (password == null) ZipOutputStream(bytes).use { zip ->
            for ((name, text) in members) {
                zip.putNextEntry(ZipEntry(name).apply { setLastModifiedTime(FileTime.fromMillis(1_700_000_000_000)) })
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        } else net.lingala.zip4j.io.outputstream.ZipOutputStream(bytes, password.toCharArray()).use { zip ->
            for ((name, text) in members) {
                zip.putNextEntry(ZipParameters().apply {
                    fileNameInZip = name
                    isEncryptFiles = true
                    encryptionMethod = EncryptionMethod.AES
                    lastModifiedFileTime = 1_700_000_000_000
                })
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun sevenZ(vararg members: Pair<String, String>, password: String): ByteArray {
        val file = Files.createTempFile(root, "made", ".7z")
        SevenZOutputFile(file.toFile(), password.toCharArray()).use { z ->
            for ((name, text) in members) {
                z.putArchiveEntry(SevenZArchiveEntry().apply { this.name = name })
                z.write(text.toByteArray())
                z.closeArchiveEntry()
            }
        }
        return Files.readAllBytes(file)
    }

    /** Encrypts the header too, as 7-Zip does with -mhe=on. The library can only read such files. */
    private fun hideNames(archive: ByteArray, password: String): ByteArray {
        val start = ByteBuffer.wrap(archive).order(ByteOrder.LITTLE_ENDIAN)
        val offset = start.getLong(12).toInt()
        val header = archive.copyOfRange(32 + offset, 32 + offset + start.getLong(20).toInt())
        fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()
        fun int(value: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
        fun number(value: Int): ByteArray {
            require(value < 0x4000)
            return if (value < 0x80) byteArrayOf(value.toByte()) else byteArrayOf((0x80 or (value shr 8)).toByte(), value.toByte())
        }
        val power = 8
        val digest = MessageDigest.getInstance("SHA-256")
        for (round in 0L until (1L shl power)) {
            digest.update(password.toByteArray(Charsets.UTF_16LE))
            digest.update(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(round).array())
        }
        val iv = ByteArray(16) { it.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(digest.digest(), "AES"), IvParameterSpec(iv))
        val hidden = cipher.doFinal(header.copyOf((header.size + 15) / 16 * 16))
        val next = byteArrayOf(0x17, 0x06) + number(offset) + byteArrayOf(1, 0x09) + number(hidden.size) + byteArrayOf(0) +
            byteArrayOf(0x07, 0x0B, 1, 0, 1, 0x24, 0x06, 0xF1.toByte(), 0x07, 0x01, 18, (0x40 or power).toByte(), 0x0F) + iv +
            byteArrayOf(0x0C) + number(header.size) + byteArrayOf(0x0A, 1) + int(crc(header)) + byteArrayOf(0, 0)
        val fields = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            .putLong((offset + hidden.size).toLong()).putLong(next.size.toLong()).putInt(crc(next)).array()
        return archive.copyOf(8) + int(crc(fields)) + fields + archive.copyOfRange(32, 32 + offset) + hidden + next
    }

    private fun save(name: String, bytes: ByteArray): Path = Files.write(root.resolve(name), bytes)

    private val downloads = AtomicInteger()

    /** Like SFTP, SMB, or WebDAV without strong ETags: each tab gets a copy of its own. */
    private fun server(file: Path): Location.Remote {
        val remote = Location.Remote(UUID.randomUUID().toString(), file.toString())
        FileSystems.register(object : FileSystem by FakeProviderFileSystem {
            override fun handles(location: Location) = location == remote
            override fun stat(location: Location) = FakeProviderFileSystem.stat(location).copy(inode = null, device = null)
            override fun openInput(location: Location, offset: Long) =
                FakeProviderFileSystem.openInput(location, offset).also { downloads.incrementAndGet() }
        })
        return remote
    }

    /** A file in a folder added with Android's picker: it has no path and no inode. */
    private fun document(file: Path): Location.Document {
        val document = Location.Document("content://provider/tree/" + UUID.randomUUID(), "root/" + file.fileName)
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location == document
            override fun stat(location: Location) = JavaIoFileSystem.stat(file.loc())
                .copy(location = document, inode = null, device = null, mode = null)
            override fun openInput(location: Location, offset: Long) =
                JavaIoFileSystem.openInput(file.loc(), offset).also { downloads.incrementAndGet() }
            override fun localPath(location: Location): String? = null
        })
        return document
    }

    /** Opens [container] in [tab], making the copies the user agrees to on the way. */
    private suspend fun open(tab: String, container: Location, password: String? = null) = ArchivePasswords.withTab(tab) {
        if (container !is Location.Local) ArchiveStaging.stage(ArchiveStaging.needed(archiveRootOf(container))!!)
        if (password != null) ArchivePasswords.set(container, password.toCharArray(), tab)
    }

    private fun members(container: Location, vararg names: String = arrayOf("one", "two")) =
        names.map { Location.Archive(container, it) }

    private suspend fun entries(tab: String, container: Location): List<Entry> =
        ArchivePasswords.withTab(tab) { ArchiveFileSystem.list(archiveRootOf(container)).entries }

    private fun saved() = Files.list(out).use { files -> files.map { it.fileName.toString() }.sorted().toList() }

    private fun assertBothCopied() {
        assertEquals(listOf("one", "two"), saved())
        assertEquals("first", Files.readString(out.resolve("one")))
        assertEquals("second", Files.readString(out.resolve("two")))
    }

    // --- the job queue ---

    /** [afterFirst] runs once, when a run has its first result. */
    private inner class Jobs(private val afterFirst: (suspend () -> Unit)? = null) {
        private val starts = Channel<ForegroundSession>(Channel.UNLIMITED)
        private val owner: ExecutorService = Executors.newSingleThreadExecutor()
        private var reached = false
        private var session: ForegroundSession? = null
        private fun watched(kind: JobKind) = if (afterFirst == null) kind else object : JobKind by kind {
            override suspend fun run(spec: JSONObject, ctx: JobContext) = kind.run(spec, object : JobContext by ctx {
                override suspend fun checkpoint() {
                    ctx.checkpoint()
                    if (!reached && ctx.previousResults.isNotEmpty()) {
                        reached = true
                        afterFirst.invoke()
                    }
                }
            })
        }
        val queue = JobQueue({ JobJournal(root.resolve("jobs").toFile()) },
            listOf(TransferJob, ChecksumJob, CreateJob, ExtractJob).associate { it.kind to watched(it) },
            object : JobForeground {
                override fun start(session: ForegroundSession) { starts.trySend(session) }
                override fun stop(session: ForegroundSession) = Unit
            }, { error("No Android context") }, owner) { true }

        init {
            queues.add(this)
            queue.start()
            ArchiveStaging.resumableJobs = { queue.jobs.value.filterNot { it.status.finished }.mapTo(HashSet()) { it.id } }
            ArchivePasswords.jobControl = ArchivePasswords.JobControl(queue::pause, queue::resume)
        }

        suspend fun letRun() { session = starts.receive().also { it.promoted() } }

        suspend fun start(tab: String?, kind: String, sources: List<Location>, spec: JSONObject) =
            ArchiveAccess.start(tab, sources, spec) { id -> queue.submit(kind, "Job", spec, id) }

        suspend fun copy(tab: String?, sources: List<Location>) = start(tab, TransferJob.kind, sources, copySpec(sources))

        suspend fun await(id: String, test: (JobSnapshot) -> Boolean) =
            queue.jobs.first { all -> all.any { it.id == id && test(it) } }.single { it.id == id }

        suspend fun ended(id: String) = await(id) { it.status.finished }

        suspend fun assertCompleted(id: String) = ended(id).let {
            assertEquals("${it.error} ${it.results}", JobStatus.COMPLETED, it.status)
        }

        /** Android stops the service, and then the process. */
        suspend fun die(id: String) {
            session!!.unavailable("Timed out")
            await(id) { it.status == JobStatus.PAUSED }
            stop()
            ArchivePasswords.clearAll()
            ArchiveStaging.init(root.resolve("staging").toFile())
        }

        fun stop() {
            owner.shutdown()
            assertTrue(owner.awaitTermination(30, TimeUnit.SECONDS))
        }
    }

    private fun copySpec(sources: List<Location>) = JSONObject().put("sources", JSONArray(sources.map { it.toJson() }))
        .put("dest", out.loc().toJson()).put("move", false)

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(15_000) { block() } }

    private suspend fun prompt() = ArchivePasswords.prompts.first { it.isNotEmpty() }.single()

    /** Runs a job up to its first result, ends the process, and returns the queue of the next one. */
    private suspend fun restarted(start: suspend Jobs.() -> String): Pair<Jobs, String> {
        val first = CompletableDeferred<Unit>()
        val before = Jobs { first.complete(Unit); awaitCancellation() }
        val id = before.start()
        before.letRun()
        first.await()
        before.die(id)
        return Jobs() to id
    }

    private suspend fun jobPassword(id: String, container: Location) =
        ArchivePasswords.withJob(id) { ArchivePasswords.get(container)?.let(::String) }

    private fun assertNoPasswordIn(folder: Path, password: String) = Files.walk(folder).use { files ->
        files.filter { Files.isRegularFile(it) }.forEach {
            assertFalse("$it", String(Files.readAllBytes(it), Charsets.ISO_8859_1).contains(password))
        }
    }

    // --- copying out of an archive ---

    /** As the check before a paste does it, with the password and copy of [tab]. */
    private suspend fun checkDestination(tab: String, items: List<Entry>) =
        ArchivePasswords.withTab(tab) { Operations.checkDestination(items, out.loc()) }

    @Test fun copiesFromAServerArchiveWithoutASecondDownload() = test {
        val archive = server(save("many.zip", zip(*both)))
        open("a", archive)
        checkDestination("a", entries("a", archive))
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
        assertEquals(1, downloads.get())
    }

    @Test fun copiesFoldersFromAServerArchive() = test {
        val archive = server(save("many.zip", zip("folder/one" to "first", "folder/two" to "second")))
        open("a", archive)
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive, "folder"))
        jobs.letRun()
        jobs.assertCompleted(id)
        assertEquals("second", Files.readString(out.resolve("folder/two")))
    }

    private fun copiesProtected(name: String, bytes: ByteArray, onServer: Boolean) = test {
        val file = save(name, bytes)
        val archive = if (onServer) server(file) else file.loc()
        open("a", archive, "s3cret")
        checkDestination("a", entries("a", archive))
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
        assertEquals(if (onServer) 1 else 0, downloads.get())
        assertNoPasswordIn(root.resolve("jobs"), "s3cret")
    }

    @Test fun copiesFromAProtectedZip() = copiesProtected("a.zip", zip(*both, password = "s3cret"), false)
    @Test fun copiesFromAProtectedServerZip() = copiesProtected("a.zip", zip(*both, password = "s3cret"), true)
    @Test fun copiesFromAProtected7z() = copiesProtected("a.7z", sevenZ(*both, password = "s3cret"), false)
    @Test fun copiesFromAProtectedServer7z() = copiesProtected("a.7z", sevenZ(*both, password = "s3cret"), true)

    @Test fun copiesFrom7zWithAnEncryptedHeader() = test {
        val archive = save("header-encrypted.7z", hideNames(sevenZ(*both, password = "s3cret"), "s3cret")).loc()
        assertNotNull("even the names need the password",
            ArchiveErrors.passwordNeeded(runCatching { entries("a", archive) }.exceptionOrNull()!!))
        open("a", archive, "s3cret")
        checkDestination("a", entries("a", archive))
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        ArchivePasswords.closeTab("a")
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
    }

    @Test fun asksAfterARestartFor7zWithAnEncryptedHeader() = test {
        val archive = save("header-encrypted.7z", hideNames(sevenZ(*both, password = "s3cret"), "s3cret")).loc()
        open("a", archive, "s3cret")
        val (jobs, id) = restarted { copy("a", members(archive)) }
        jobs.queue.resume(id)
        jobs.letRun()
        prompt().submit("s3cret".toCharArray())
        jobs.assertCompleted(id)
        assertBothCopied()
    }

    @Test fun asksWhenTheTabNeverHadThePassword() = test {
        val archive = save("private.zip", zip(*both, password = "s3cret")).loc()
        // The names are not encrypted, so the tab lists them and the dialog has nothing to ask.
        checkDestination("a", entries("a", archive))
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        jobs.letRun()
        val asked = prompt()
        assertEquals(archive, asked.container)
        assertEquals(emptyList<String>(), saved())
        asked.submit("s3cret".toCharArray())
        jobs.assertCompleted(id)
        assertBothCopied()
    }

    @Test fun copiesFromAnArchiveInADocumentFolder() = test {
        val archive = document(save("photos.zip", zip(*both)))
        open("a", archive)
        checkDestination("a", entries("a", archive))
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
        assertEquals(1, downloads.get())
    }

    @Test fun copiesFromAnUnprotectedPhoneArchive() = test {
        val archive = save("plain.zip", zip(*both)).loc()
        checkDestination("a", entries("a", archive))
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
    }

    @Test fun copiesFromAProtectedArchiveInsideAProtectedServerArchive() = test {
        val inner = zip(*both, password = "inner")
        val bytes = ByteArrayOutputStream()
        net.lingala.zip4j.io.outputstream.ZipOutputStream(bytes, "outer".toCharArray()).use { zip ->
            zip.putNextEntry(ZipParameters().apply {
                fileNameInZip = "inner.zip"; isEncryptFiles = true; encryptionMethod = EncryptionMethod.AES
            })
            zip.write(inner)
            zip.closeEntry()
        }
        val outer = server(save("outer.zip", bytes.toByteArray()))
        val nested = Location.Archive(outer, "inner.zip")
        open("a", outer, "outer")
        open("a", nested, "inner")
        checkDestination("a", entries("a", nested))
        val jobs = Jobs()
        val id = jobs.copy("a", members(nested))
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
        assertEquals(1, downloads.get())
    }

    // --- the tab goes away ---

    @Test fun finishesAfterTheTabClosesAndItsPasswordExpires() = test {
        val archive = server(save("a.zip", zip(*both, password = "s3cret")))
        open("a", archive, "s3cret")
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        ArchivePasswords.closeTab("a")
        val now = previousClock()
        PasswordCache.clock = { now + 3_600_000 }
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
    }

    @Test fun keepsItsCopyWhenTheTabCopiesTheArchiveAgain() = test {
        val archive = server(save("a.zip", zip(*both)))
        open("a", archive)
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        open("a", archive)
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
        assertEquals(2, downloads.get())
        ArchivePasswords.withTab("a") { ArchiveStaging.resolve(archive).close() }
    }

    // --- the app restarts ---

    @Test fun asksForThePasswordAfterARestart() = test {
        val archive = server(save("a.zip", zip(*both, password = "s3cret")))
        open("a", archive, "s3cret")
        val (jobs, id) = restarted { copy("a", members(archive)) }
        assertEquals(listOf("one"), saved())
        jobs.queue.resume(id)
        jobs.letRun()
        prompt().let {
            assertEquals(archive, it.container)
            assertFalse(it.wrong)
            it.submit("wrong".toCharArray())
        }
        val again = ArchivePasswords.prompts.first { it.singleOrNull()?.wrong == true }.single()
        assertEquals("nothing is written without the password", listOf("one"), saved())
        again.submit("s3cret".toCharArray())
        jobs.assertCompleted(id)
        assertBothCopied()
        assertEquals(1, downloads.get())
        assertNull("released", jobPassword(id, archive))
    }

    @Test fun cancellingThePasswordPromptCancelsTheJob() = test {
        val archive = save("a.zip", zip(*both, password = "s3cret")).loc()
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive)) // the tab only listed the names
        jobs.letRun()
        prompt().cancel()
        assertEquals(JobStatus.CANCELLED, jobs.ended(id).status)
        assertEquals(emptyList<String>(), saved())
    }

    @Test fun pausedCopyKeepsTheArchiveCopyAcrossClearAndARestart() = test {
        val file = save("a.zip", zip(*both))
        val archive = server(file)
        open("a", archive)
        val (jobs, id) = restarted { copy("a", members(archive)) }
        ArchiveStaging.clear()
        assertEquals(Files.size(file), ArchiveStaging.usedBytes())
        assertNotNull("the tab has to ask again", runCatching {
            ArchivePasswords.withTab("a") { ArchiveStaging.resolve(archive).close() }
        }.exceptionOrNull())
        jobs.queue.resume(id)
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
        assertEquals(1, downloads.get())
        ArchiveStaging.clear()
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun pausedCopyKeepsASharedArchiveCopyAcrossClear() = test {
        val file = save("a.zip", zip(*both))
        val archive = Location.Remote("conn", file.toString()) // has an inode, so everyone shares the copy
        open("a", archive)
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        ArchiveStaging.clear()
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
    }

    @Test fun jobSavedByAnEarlierVersionStillResumes() = test {
        val archive = save("a.zip", zip(*both)).loc()
        val (jobs, id) = restarted { queue.submit(TransferJob.kind, "Copy", copySpec(members(archive))) }
        jobs.queue.resume(id)
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
    }

    // --- copies that must not stay ---

    /** An archive in an encrypted one on the phone, opened in tab "a". The only copy is the decrypted one. */
    private suspend fun openNested(): Location.Archive {
        val inner = zip(*both)
        val bytes = ByteArrayOutputStream()
        net.lingala.zip4j.io.outputstream.ZipOutputStream(bytes, "outer".toCharArray()).use { zip ->
            zip.putNextEntry(ZipParameters().apply {
                fileNameInZip = "inner.zip"; isEncryptFiles = true; encryptionMethod = EncryptionMethod.AES
            })
            zip.write(inner)
            zip.closeEntry()
        }
        val outer = save("outer.zip", bytes.toByteArray()).loc()
        val nested = Location.Archive(outer, "inner.zip")
        tabs("a" to archiveRootOf(outer))
        open("a", outer, "outer")
        open("a", nested)
        return nested
    }

    private fun tabs(vararg at: Pair<String, Location>) = ArchiveStaging.tabsAt(mapOf(*at))
    private fun copies() = root.resolve("staging").toFile().list().orEmpty().size
    private fun restartStaging() = ArchiveStaging.init(root.resolve("staging").toFile())

    @Test fun aDecryptedCopyGoesWhenTheLastTabLeavesIt() = test {
        val nested = openNested()
        entries("a", nested)
        assertEquals("kept until the tab gets there", 1, copies())
        tabs("a" to archiveRootOf(nested), "b" to Location.Archive(nested, "folder"))
        tabs("a" to nested.container, "b" to Location.Archive(nested, "folder"))
        assertEquals("another tab is still in it", 1, copies())
        val reader = ArchiveStaging.resolve(nested)
        tabs("a" to nested.container)
        assertEquals("a file is still being read", 1, copies())
        reader.close()
        assertEquals(0, copies())
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun aDecryptedCopyGoesWhenItsTabCloses() = test {
        openNested()
        tabs()
        assertEquals(0, copies())
    }

    @Test fun aDecryptedCopyGoesWhenItsDialogIsCancelled() = test {
        openNested()
        ArchiveStaging.doneCopying("b")
        delay(100)
        assertEquals(1, copies())
        ArchiveStaging.doneCopying("a")
        while (copies() > 0) delay(5)
    }

    @Test fun aCopyFromAnArchiveWithoutEncryptionStays() = test {
        val archive = server(save("a.zip", zip(*both)))
        open("a", archive)
        tabs("a" to archiveRootOf(archive))
        tabs()
        restartStaging()
        val shared = Location.Remote("conn", save("b.zip", zip(*both)).toString())
        open("a", shared)
        tabs()
        restartStaging()
        assertEquals(1, copies())
    }

    @Test fun decryptedCopiesAreGoneAfterARestart() = test {
        val nested = openNested()
        tabs("a" to archiveRootOf(nested))
        val copy = root.resolve("staging").toFile().listFiles()!!.single()
        val data = java.io.File(copy, "data").readBytes()
        val meta = JSONObject(java.io.File(copy, "meta").readText())
        restartStaging()
        assertEquals(0, copies())

        // The app ended while it deleted one, and an earlier version left another.
        root.resolve("staging/generation-half").toFile().apply { mkdirs() }.resolve("data").writeBytes(data)
        val old = root.resolve("staging/generation-old").toFile().apply { mkdirs() }
        old.resolve("data").writeBytes(data)
        old.resolve("meta").writeText(meta.apply { remove("decrypted") }.toString())
        restartStaging()
        assertEquals(0, copies())
    }

    @Test fun aPausedJobKeepsItsDecryptedCopyAcrossARestartUntilItEnds() = test {
        val nested = openNested()
        val (jobs, id) = restarted { copy("a", members(nested)) }
        tabs()
        assertEquals(1, copies())
        jobs.queue.resume(id)
        jobs.letRun()
        jobs.assertCompleted(id) // without the password of the outer archive, so from the copy
        assertBothCopied()
        while (copies() > 0) delay(5)
    }

    @Test fun aDecryptedCopyOfAJobThatEndedJustBeforeTheAppGoesAtTheNextStart() = test {
        val nested = openNested()
        val gone = UUID.randomUUID().toString()
        ArchiveStaging.claim(nested, gone) // the app ended before it could take the claim back
        ArchiveStaging.resumableJobs = { null }
        restartStaging()
        tabs()
        assertEquals("nobody knows the jobs yet", 1, copies())
        ArchiveStaging.resumableJobs = { emptySet() }
        tabs()
        assertEquals(0, copies())
    }

    @Test fun notedItemsKeepTheirDecryptedCopyUntilTheyAreDropped() = test {
        val nested = openNested()
        val note = ArchiveAccess.NOTE + "1"
        ArchiveAccess.hold("a", note, members(nested))
        tabs()
        assertEquals(1, copies())
        ArchiveAccess.release(note)
        assertEquals(0, copies())
    }

    @Test fun copiesGoWithTheirConnection() = test {
        val first = server(save("a.zip", zip(*both)))
        val other = server(save("b.zip", zip(*both)))
        open("a", first)
        open("a", other)
        tabs("a" to archiveRootOf(first))
        assertEquals(2, copies())
        ArchiveStaging.connectionExists = { it != first.connectionId }
        tabs("a" to archiveRootOf(first))
        assertEquals("also while a tab still shows it", 1, copies())
        ArchivePasswords.withTab("a") { ArchiveStaging.resolve(other).close() }

        // The app ended between deleting the connection and deleting the copies.
        val shared = Location.Remote("conn", save("c.zip", zip(*both)).toString())
        open("a", shared)
        restartStaging()
        assertEquals(1, copies())
        ArchiveStaging.connectionExists = { false }
        tabs()
        assertEquals(0, copies())
    }

    @Test fun noCopyStaysWhenTheConnectionIsDeletedJustBeforeItIsReady() = test {
        val archive = server(save("a.zip", zip(*both)))
        ArchivePasswords.withTab("a") {
            val request = ArchiveStaging.needed(archiveRootOf(archive))!!
            val failure = runCatching {
                // The server still answers, and nothing looks for deleted connections after this.
                ArchiveStaging.stage(request) { _, _ -> ArchiveStaging.connectionExists = { false } }
            }.exceptionOrNull()
            assertEquals("The connection was deleted.", (failure as FsException).userMessage)
        }
        assertEquals(0, copies())
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    @Test fun lookingForUnusedCopiesBeforeTheJobQueueStartsAlwaysFails() {
        assertThrows(UninitializedPropertyAccessException::class.java) { Archives.removeUnusedCopies() }
    }

    @Test fun theDialogSaysHowLongTheCopyStays() = test {
        val nested = openNested()
        ArchivePasswords.withTab("a") {
            assertTrue(ArchiveStaging.decrypted(nested))
            assertFalse(ArchiveStaging.decrypted(nested.container))
            tabs()
            val request = ArchiveStaging.needed(Location.Archive(nested, ""))!!
            assertEquals("The copy is removed when you leave this archive.", copyNote(request, true))
            assertEquals("The copy is cached while the original is unchanged.", copyNote(request, false))
            assertNull(copyNote(request, null))
        }
    }

    @Test fun aPausedJobKeepsItsCopyWhenTheConnectionIsDeleted() = test {
        val archive = server(save("a.zip", zip(*both)))
        open("a", archive)
        val (jobs, id) = restarted { copy("a", members(archive)) }
        ArchiveStaging.connectionExists = { false }
        tabs()
        assertEquals(1, copies())
        jobs.queue.resume(id)
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
        while (copies() > 0) delay(5)
    }

    @Test fun clearingStagingNeverFollowsALink() = test {
        val precious = Files.createDirectory(root.resolve("precious"))
        Files.writeString(precious.resolve("file"), "keep")
        val staging = root.resolve("staging")
        Files.createDirectories(staging.resolve("part-x"))
        Files.createSymbolicLink(staging.resolve("part-x/link"), precious)
        Files.createSymbolicLink(staging.resolve("linked"), precious)
        restartStaging()
        assertEquals(0, copies())
        Files.delete(staging)
        Files.createSymbolicLink(staging, precious)
        restartStaging()
        assertEquals("keep", Files.readString(precious.resolve("file")))
    }

    // --- the archive goes away ---

    private fun assertStopped(job: JobSnapshot, reason: String) {
        assertTrue("$job", job.status == JobStatus.FAILED || job.status == JobStatus.COMPLETED_WITH_ISSUES)
        val said = listOfNotNull(job.error) + job.results.filter { it.outcome == ItemOutcome.FAILED }.mapNotNull { it.message }
        assertTrue("$said", said.isNotEmpty() && said.all { it.contains(reason) && it.contains("a.zip") })
    }

    @Test fun saysThatTheCopyIsGone() = test {
        val archive = server(save("a.zip", zip(*both)))
        open("a", archive)
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        root.resolve("staging").toFile().deleteRecursively() // Android may empty the cache at any time
        jobs.letRun()
        assertStopped(jobs.ended(id), "gone")
        assertEquals(emptyList<String>(), saved())
        assertEquals("nothing is downloaded without asking", 1, downloads.get())
    }

    @Test fun saysThatTheServerFileChanged() = test {
        val file = save("a.zip", zip(*both))
        val archive = server(file)
        open("a", archive)
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        Files.write(file, zip("one" to "FIRST", "two" to "SECOND", "three" to "THIRD"))
        open("a", archive) // The tab agrees to the new version. The job was started for the old one.
        jobs.letRun()
        assertStopped(jobs.ended(id), "changed")
        assertEquals(emptyList<String>(), saved())
    }

    private fun neverMixes(file: Path, archive: Location, reopen: suspend () -> Unit) = test {
        reopen()
        val jobs = Jobs {
            // Same names, sizes and times, so only the archive itself shows the difference.
            val next = Files.write(root.resolve("next"), zip("one" to "FIRST", "two" to "SECOND"))
            Files.setLastModifiedTime(next, FileTime.fromMillis(1_600_000_000_000))
            Files.move(next, file, REPLACE_EXISTING)
            reopen()
        }
        val id = jobs.copy("a", members(archive))
        jobs.letRun()
        assertStopped(jobs.ended(id), "changed")
        assertEquals(listOf("one"), saved())
        assertEquals("first", Files.readString(out.resolve("one")))
    }

    @Test fun neverMixesTwoVersionsOfAPhoneArchive() =
        save("a.zip", zip(*both)).let { neverMixes(it, it.loc()) {} }

    @Test fun neverMixesTwoVersionsOfASharedCopy() = save("a.zip", zip(*both)).let { file ->
        val archive = Location.Remote("conn", file.toString())
        neverMixes(file, archive) { open("a", archive) }
    }

    // --- nobody else ---

    @Test fun anotherTabOrJobGetsNothing() = test {
        val archive = server(save("a.zip", zip(*both, password = "s3cret")))
        open("a", archive, "s3cret")
        val chosen = entries("a", archive)
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        assertEquals("s3cret", jobPassword(id, archive))
        ArchivePasswords.withJob(id) { ArchiveStaging.resolve(archive).close() }

        assertNotNull(runCatching { checkDestination("b", chosen) }.exceptionOrNull())
        for (tab in listOf("b", null)) {
            assertTrue(runCatching { jobs.copy(tab, members(archive)) }.exceptionOrNull() is FsException)
        }
        assertEquals(listOf(id), jobs.queue.jobs.value.map { it.id })
        assertNull(jobPassword("other", archive))
        assertNotNull(runCatching { ArchivePasswords.withJob("other") { ArchiveStaging.resolve(archive).close() } }.exceptionOrNull())
        assertEquals(1, downloads.get())
    }

    @Test fun getsOnlyThePasswordsOfTheArchivesItReads() = test {
        val archive = save("a.zip", zip(*both, password = "s3cret")).loc()
        val unrelated = save("b.zip", zip(*both, password = "hidden")).loc()
        open("a", archive, "s3cret")
        open("a", unrelated, "hidden")
        val id = Jobs().copy("a", members(archive))
        assertEquals("s3cret", jobPassword(id, archive))
        assertNull(jobPassword(id, unrelated))
    }

    @Test fun cancelledOrRefusedJobGivesEverythingBack() = test {
        val file = save("a.zip", zip(*both, password = "s3cret"))
        val archive = server(file)
        open("a", archive, "s3cret")
        val jobs = Jobs()
        val id = jobs.copy("a", members(archive))
        assertEquals("s3cret", jobPassword(id, archive))
        jobs.queue.cancel(id)
        assertEquals(JobStatus.CANCELLED, jobs.ended(id).status)
        var refused = ""
        assertTrue(runCatching {
            ArchiveAccess.start("a", members(archive), JSONObject()) { refused = it; throw IOException("full") }
        }.exceptionOrNull() is IOException)
        for (ended in listOf(id, refused)) {
            assertNull(jobPassword(ended, archive))
            assertNotNull(runCatching { ArchivePasswords.withJob(ended) { ArchiveStaging.resolve(archive).close() } }.exceptionOrNull())
        }
        // The tab still has its own, until it is cleared.
        ArchivePasswords.withTab("a") { ArchiveStaging.resolve(archive).close() }
        assertEquals(Files.size(file), ArchiveStaging.usedBytes())
        ArchiveStaging.clear()
        assertEquals(0L, ArchiveStaging.usedBytes())
    }

    // --- the other places that read members ---

    @Test fun checksumsAndCompressReadAProtectedServerArchive() = test {
        val archive = server(save("a.zip", zip(*both, password = "s3cret")))
        open("a", archive, "s3cret")
        val sources = members(archive)
        val jobs = Jobs()
        val sum = jobs.start("a", ChecksumJob.kind, sources,
            JSONObject().put("targets", JSONArray(sources.map { it.toJson() })).put("algorithm", "SHA-256"))
        val made = jobs.start("a", CreateJob.kind, sources, CreateJob.spec(sources, out.loc(), "new.zip", ArchiveFormat.ZIP, null))
        ArchivePasswords.closeTab("a")
        jobs.letRun()
        val hash = MessageDigest.getInstance("SHA-256").digest("first".toByteArray()).joinToString("") { "%02x".format(it) }
        assertEquals("SHA-256 $hash", jobs.ended(sum).results.first().message)
        jobs.assertCompleted(sum)
        jobs.assertCompleted(made)
        val copy = Location.Archive(out.resolve("new.zip").loc(), "two")
        assertEquals("second", ArchiveFileSystem.openInput(copy).use { String(it.readBytes()) })
        assertEquals(1, downloads.get())
    }

    @Test fun compressAndChecksumsAskForAMissingPassword() = test {
        val archive = save("a.zip", zip(*both, password = "s3cret")).loc()
        val sources = members(archive)
        for ((kind, spec) in listOf(
            CreateJob.kind to CreateJob.spec(sources, out.loc(), "new.zip", ArchiveFormat.ZIP, null),
            ChecksumJob.kind to JSONObject().put("targets", JSONArray(sources.map { it.toJson() })).put("algorithm", "SHA-256"),
        )) {
            val jobs = Jobs()
            val id = jobs.start("a", kind, sources, spec)
            jobs.letRun()
            val asked = prompt()
            assertFalse(Files.exists(out.resolve("new.zip")) && kind == CreateJob.kind)
            asked.submit("s3cret".toCharArray())
            jobs.assertCompleted(id)
            jobs.stop()
        }
        assertEquals(listOf("new.zip"), saved())
    }

    @Test fun detailsUseTheTabsCopy() = test {
        val archive = server(save("a.zip", zip(*both)))
        open("a", archive)
        val entry = entries("a", archive).single { it.name == "two" }
        assertEquals(entry, currentEntry(DialogRequest.Details(entry, "a")))
        assertNotNull(runCatching { currentEntry(DialogRequest.Details(entry, "b")) }.exceptionOrNull())
        assertEquals(EntryType.FILE, entry.type)
    }

    @Test fun extractsAnArchiveInsideAnOpenedServerArchive() = test {
        val outer = server(save("outer.zip", ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { it.putNextEntry(ZipEntry("inner.zip")); it.write(zip(*both)); it.closeEntry() }
        }.toByteArray()))
        val inner = Location.Archive(outer, "inner.zip")
        open("a", outer)
        open("a", inner)
        assertNull("nothing more to agree to", ArchivePasswords.withTab("a") { ArchiveStaging.needed(archiveRootOf(inner)) })
        val jobs = Jobs()
        val spec = ExtractJob.spec(archiveRootOf(inner), null, out.loc(), null, null)
        val id = ExtractJob.submit(archiveRootOf(inner), spec, "a") { jobs.queue.submit(ExtractJob.kind, "Extract", spec, it) }
        jobs.letRun()
        jobs.assertCompleted(id)
        assertBothCopied()
        assertEquals(1, downloads.get())
    }
}
