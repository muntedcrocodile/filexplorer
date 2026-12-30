// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobRecord
import dev.muntedcrocodile.filexplorer.jobs.JobSnapshot
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.X5455_ExtendedTimestamp
import org.apache.commons.compress.archivers.zip.X7875_NewUnix
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Archives with many files or large contents, and what still has to stop. */
class ArchiveManyFilesTest {
    private lateinit var root: Path

    @Before fun setup() { root = TestEnv.init() }
    @After fun cleanup() { root.toFile().deleteRecursively() }

    @Test(timeout = 600_000) fun tenThousandFilesInAZip() = opensAndExtracts("many.zip")
    @Test(timeout = 600_000) fun tenThousandFilesInAnEncryptedZip() = opensAndExtracts("secret.zip", "pass")
    @Test(timeout = 600_000) fun tenThousandFilesInA7z() = opensAndExtracts("many.7z")
    @Test(timeout = 600_000) fun tenThousandFilesInATar() = opensAndExtracts("many.tar.gz")

    private fun opensAndExtracts(name: String, password: String? = null) {
        val archive = root.resolve(name)
        write(archive.toFile(), COUNT)
        val opened = ArchiveFileSystem.open(archive.loc(), password?.toCharArray(), null).use { it.index }
        assertEquals(COUNT, opened.memberCount)
        assertFalse(opened.truncated)
        assertEquals((0 until COUNT).map(::path).toSet(), opened.nodes.values.filter { !it.isDir }.map { it.path }.toSet())
        // Room to spare: twice as many would still fit.
        assertTrue("${opened.weight}", opened.weight < ArchiveBudget.INDEX_BYTES / 2)
        if (password == null) assertEquals(100, ArchiveFileSystem.list(Location.Archive(archive.loc(), "photos/2024/holiday-007")).entries.size)

        val out = Files.createDirectory(root.resolve("out"))
        val ref = password?.let { ArchivePasswords.remember(it.toCharArray()) }
        val job = Recorded(FakeJobContext())
        runBlocking { ExtractJob.run(ExtractJob.spec(archive.loc(), null, out.loc(), null, ref), job) }
        assertEquals("$COUNT extracted", job.results.single().message!!.substringBefore(" ("))
        val found = out.toFile().walk().filter { it.isFile }.associate { it.relativeTo(out.toFile()).path to crc(it.readBytes()) }
        assertEquals((0 until COUNT).associate { path(it) to crc(content(it)) }, found)
    }

    /** Saves as the job queue does, and can check that nothing changed was left out. */
    private class Recorded(private val job: FakeJobContext, private val compare: Boolean = false) : JobContext by job {
        val record = JobRecord(JobSnapshot("id", "kind", "Job", JobStatus.RUNNING))
        val results get() = job.results
        var scoped = 0
        override fun saveState() = saveState(*emptyArray())
        override fun saveState(vararg paths: List<String>) = save(paths, null)
        override fun commit(result: ItemResult) = commit(result, *emptyArray())
        override fun commit(result: ItemResult, vararg paths: List<String>) {
            job.result(result)
            save(paths, result)
        }
        private fun save(paths: Array<out List<String>>, result: ItemResult?) {
            record.stage(state, paths, result)
            if (paths.isNotEmpty()) scoped++
            if (compare) assertTrue("Not saved: $paths", plain(state) == plain(record.state))
        }
    }

    @Test fun everySaveHoldsTheWholeState() {
        val tar = root.resolve("mixed.tar")
        TarFixtures.write(tar) {
            it.file("a/one", byteArrayOf(1))
            it.file("a/b/two", byteArrayOf(2))
            it.symlink("a/link", "one")
            it.file("../unsafe", byteArrayOf(3))
            it.file("a/one", byteArrayOf(4))
        }
        val zip = root.resolve("dirs.zip")
        ZipArchiveOutputStream(zip.toFile()).use { z ->
            for (name in listOf("d/", "d/e/", "d/e/file")) { z.putArchiveEntry(ZipArchiveEntry(name)); z.closeArchiveEntry() }
        }
        val hard = root.resolve("hard.tar")
        TarArchiveOutputStream(Files.newOutputStream(hard)).use { t ->
            t.putArchiveEntry(TarArchiveEntry("x/first").apply { size = 1 }); t.write(1); t.closeArchiveEntry()
            t.putArchiveEntry(TarArchiveEntry("x/second", '1'.code.toByte()).apply { linkName = "x/first" }); t.closeArchiveEntry()
        }
        for (archive in listOf(tar, zip, hard)) {
            val out = Files.createDirectory(root.resolve("out-" + archive.fileName))
            val job = Recorded(FakeJobContext(), compare = true)
            runBlocking { ExtractJob.run(ExtractJob.spec(archive.loc(), null, out.loc(), null, null), job) }
            assertTrue("${job.scoped}", job.scoped > 5)
            assertEquals(plain(job.state), plain(job.record.state))
        }
    }

    @Test fun aMapChangedInAnotherWayIsStillSaved() {
        val job = Recorded(FakeJobContext(), compare = true)
        val saves = ChangedSaves(job, setOf("map"))
        saves.put("map", "a", 1)
        saves.saveState()
        job.state.getJSONObject("map").put("b", 2)
        job.state.put("pending", true)
        saves.saveState()
        job.state.remove("pending")
        saves.saveState()
        assertEquals(1, job.scoped)
        job.state.remove("map")
        saves.saveState()
    }

    /** The limits mean something only while no structure takes more memory than was charged for it. */
    @Test fun chargesCoverWhatIsReallyKept() {
        val paths = mapOf<String, (Int) -> String>(
            "short" to { "f$it" }, "usual" to ::path,
            "long" to { "project/" + "component-directory/".repeat(8) + "module-${it / 50}/source-file-$it.kt" },
            "deep" to { "d$it/a/b/c/d/e/f/g" },
            "other letters" to { "фотографии/отпуск-${it / 100}/снимок-моря-$it.jpg" },
        )
        for ((kind, path) in paths) for (name in listOf("a.zip", "secret.zip", "a.7z", "a.tar")) {
            val file = root.resolve(name).toFile()
            write(file, 3000, path)
            val format = ArchiveFormat.detect(file, name)
            var budget = ArchiveBudget()
            var before = heap()
            val reader = ArchiveReader.open(file, format, file.toPath().loc(), "pass".toCharArray(), budget)
            if (name == "secret.zip") runBlocking { reader.forEach { m, open -> if (m.ordinal == 0) open().use { it.read() } } }
            val tables = heap() - before
            assertTrue("$kind $name tables: $tables of ${budget.metadata}", tables <= budget.metadata + SLACK)
            val members = reader.members(Int.MAX_VALUE)
            reader.close()
            budget = ArchiveBudget()
            before = heap()
            val held = ArchiveReader.open(file, format, file.toPath().loc(), "pass".toCharArray(), budget).use { it.members(Int.MAX_VALUE) }
            val index = ArchiveIndex.build(format, held, false, 0, budget)
            val kept = heap() - before
            assertEquals(members.members, index.members)
            assertTrue("$kind $name index: $kept of ${index.weight}", kept <= index.weight + SLACK)
        }
    }

    @Test fun chargesCoverTheRecordsOfAnExtraction() {
        val count = 2000
        val tar = root.resolve("a.tar")
        write(tar.toFile(), count)
        val out = Files.createDirectory(root.resolve("out"))
        val job = Recorded(FakeJobContext())
        val before = heap()
        runBlocking { ExtractJob.run(ExtractJob.spec(tar.loc(), null, out.loc(), null, null), job) }
        ArchiveFileSystem.invalidate(tar.loc())
        val kept = heap() - before
        assertTrue("$kept for ${job.state.getJSONObject("receipts").length()} files", kept <= count * ExtractJob.Records.EACH)
    }

    private fun heap(): Long {
        repeat(4) { System.gc(); Thread.sleep(20) }
        return Runtime.getRuntime().run { totalMemory() - freeMemory() }
    }

    /** A new process, because only that can have a heap of another size. */
    @Test(timeout = 600_000) fun hostileArchivesStopInASmallHeap() {
        HostileArchives.create(root.toFile())
        val run = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-Xmx128m", "-cp",
            System.getProperty("java.class.path"), HostileArchives::class.java.name, root.toString())
            .redirectErrorStream(true).redirectOutput(root.resolve("log").toFile()).start()
        try {
            val ended = run.waitFor(5, TimeUnit.MINUTES)
            assertTrue(Files.readString(root.resolve("log")), ended)
        } finally { run.destroyForcibly() }
        val log = Files.readString(root.resolve("log"))
        assertEquals(log, 0, run.exitValue())
        println(log)
    }

    @Test fun moreThanEightGiBOpensAndTheLimitCanBeRaised() {
        for (archive in listOf(largeTar(), largeZip())) {
            val info = ArchiveFileSystem.info(archive.loc())
            assertTrue("${info.totalSize}", info.totalSize > 8L shl 30)
            assertEquals("small", ArchiveFileSystem.openInput(Location.Archive(archive.loc(), "small")).use { String(it.readBytes()) })
            assertTrue(overLimit(info.totalSize, ExtractJob.DEFAULT_MAX_BYTES)!!.contains("Raise the limit"))
            assertNull(overLimit(info.totalSize, 20L shl 30))

            val out = Files.createDirectory(root.resolve("out-" + archive.fileName))
            fun extract(maxBytes: Long) = runBlocking {
                ExtractJob.run(ExtractJob.spec(archive.loc(), listOf("small"), out.loc(), null, null, maxBytes), FakeJobContext())
            }
            val error = assertThrows(FsException::class.java) { extract(ExtractJob.DEFAULT_MAX_BYTES) }
            assertTrue(error.message, "Raise the limit" in error.message.orEmpty())
            assertTrue(out.toFile().list()!!.isEmpty())
            extract(20L shl 30)
            assertEquals("small", Files.readString(out.resolve("small")))
        }
    }

    /** 9 GiB of nothing, which takes no space on the disk. */
    private fun largeTar(): Path = root.resolve("large.tar").also { path ->
        fun header(name: String, size: Long) = ByteArray(512).also { TarArchiveEntry(name).apply { this.size = size }
            .writeEntryHeader(it, org.apache.commons.compress.archivers.zip.ZipEncodingHelper.getZipEncoding("UTF-8"), true) }
        RandomAccessFile(path.toFile(), "rw").use {
            it.write(header("large", 9L shl 30))
            it.seek(512 + (9L shl 30))
            it.write(header("small", 5)); it.write("small".toByteArray())
            it.setLength(it.filePointer + 507 + 1024)
        }
    }

    /** Three stored members of 3 GiB that share their bytes, so that the file needs no ZIP64 fields. */
    private fun largeZip(): Path = root.resolve("large.zip").also { path ->
        val size = 3 shl 30 // as an unsigned number
        val small = "small".toByteArray()
        val central = java.io.ByteArrayOutputStream()
        RandomAccessFile(path.toFile(), "rw").use { file ->
            for ((name, data) in listOf("one" to null, "two" to null, "three" to null, "small" to small)) {
                val length = data?.size ?: size
                val sum = data?.let { crc(it).toInt() } ?: 0
                val at = file.filePointer.toInt()
                val common = ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN)
                    .putShort(20).putShort(0).putShort(0).putInt(0x5a210000).putInt(sum).putInt(length).putInt(length)
                    .putShort(name.length.toShort()).putShort(0).array()
                file.write(byteArrayOf(80, 75, 3, 4) + common + name.toByteArray() + (data ?: byteArrayOf()))
                central.write(byteArrayOf(80, 75, 1, 2, 20, 0) + common)
                central.write(ByteBuffer.allocate(14).order(ByteOrder.LITTLE_ENDIAN).putInt(10, at).array())
                central.write(name.toByteArray())
            }
            val start = 0xC0001000L
            file.seek(start)
            file.write(central.toByteArray())
            file.write(ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN).putInt(0x06054b50).putInt(0)
                .putShort(4).putShort(4).putInt(central.size()).putInt(start.toInt()).putShort(0).array())
        }
    }

    @Test fun decoderTimeGrowsOnlyWithOutput() {
        var now = 0L
        val work = ArchiveBudget.Work()
        val budget = ArchiveBudget(work = work, nanoTime = { now })
        val stream = budget.stream(object : java.io.InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = len.also { now += 5_000_000 }
        })
        // 64 KiB in 5 ms is fast enough for as long as it lasts.
        val buffer = ByteArray(64 * 1024)
        repeat(100_000) { stream.read(buffer) }
        assertEquals(500_000_000_000L, work.activeNanos)
        val slow = ArchiveBudget(nanoTime = { now }).stream(object : java.io.InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = 1.also { now += 1_000_000_000 }
        })
        val error = assertThrows(FsException::class.java) { repeat(302) { slow.read(buffer) } }
        assertTrue(error.message, "decoder time" in error.message.orEmpty())
    }

    @Test fun recordsThatDoNotFitAreRefusedBeforeWritingAndOtherJobsWait() {
        val tar = root.resolve("a.tar")
        TarFixtures.write(tar) { t -> repeat(20) { t.file("file$it", byteArrayOf(1)) } }
        val out = Files.createDirectory(root.resolve("out"))
        val spec = ExtractJob.spec(tar.loc(), null, out.loc(), null, null)
        val usual = ExtractJob.records
        try {
            ExtractJob.records = ExtractJob.Records(50_000)
            val error = assertThrows(FsException::class.java) { runBlocking { ExtractJob.run(spec, FakeJobContext()) } }
            assertEquals(FsError.INVALID, error.error)
            assertTrue(error.message, "extract it in parts" in error.message.orEmpty())
            assertTrue(out.toFile().list()!!.isEmpty())
            val part = ExtractJob.spec(tar.loc(), listOf("file1", "file2"), out.loc(), null, null)
            runBlocking { ExtractJob.run(part, FakeJobContext()) }
            assertEquals(2, out.toFile().list()!!.size)

            val shared = ExtractJob.Records(200_000)
            ExtractJob.records = shared
            assertTrue(shared.take(150_000))
            val job = FakeJobContext()
            runBlocking {
                val waiting = async(Dispatchers.IO) { ExtractJob.run(ExtractJob.spec(tar.loc(), null, out.loc(), "new", null),
                    object : JobContext by job { override suspend fun waitFor(millis: Long) { job.waitFor(millis); delay(5) } }) }
                while (job.waits.isEmpty()) delay(5)
                assertFalse(Files.exists(out.resolve("new")))
                shared.giveBack(150_000)
                waiting.await()
            }
            assertEquals(20, out.resolve("new").toFile().list()!!.size)
            assertTrue("The memory is given back", shared.take(200_000))
        } finally { ExtractJob.records = usual }
    }

    @Test fun createSaysWhenTheAppCannotOpenTheResult() {
        for (format in listOf(ArchiveFormat.ZIP, ArchiveFormat.TAR)) {
            assertTrue(ArchiveBudget.canOpen(format, (0 until COUNT).asSequence().map(::path)))
            assertFalse(ArchiveBudget.canOpen(format, (0 until 150_000).asSequence().map(::path)))
        }
        assertFalse(ArchiveBudget.canOpen(ArchiveFormat.TAR, sequenceOf("d/".repeat(65) + "file")))
        // What it promises has to be true.
        var fits = COUNT
        while (ArchiveBudget.canOpen(ArchiveFormat.ZIP, (0 until fits + 2000).asSequence().map(::path))) fits += 2000
        val zip = root.resolve("largest.zip")
        write(zip.toFile(), fits)
        assertEquals(fits, ArchiveFileSystem.info(zip.loc()).memberCount)

        val source = Files.createDirectories(root.resolve("source/" + "d/".repeat(66)))
        Files.write(source.resolve("file"), byteArrayOf(1))
        val out = Files.createDirectory(root.resolve("made"))
        val job = FakeJobContext()
        runBlocking { CreateJob.run(CreateJob.spec(listOf(root.resolve("source").loc()), out.loc(), "a.zip", ArchiveFormat.ZIP, null), job) }
        assertTrue("${job.results}", "may be unable to open it again" in job.results.single().message!!)
    }

    internal companion object {
        const val COUNT = 10_000
        fun plain(json: Any?): Any? = when (json) {
            is JSONObject -> json.keys().asSequence().associateWith { plain(json.get(it)) }
            is JSONArray -> (0 until json.length()).map { plain(json.opt(it)) }
            is Number -> json.toString()
            else -> json
        }
        /** For the parts that do not grow with the number of entries, such as buffers and classes. */
        const val SLACK = 400_000L
        fun path(i: Int) = "photos/2024/holiday-%03d/IMG_20240801_%06d.jpg".format(i / 100, i)
        fun content(i: Int) = "contents of $i".toByteArray()
        fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value

        fun write(file: File, count: Int, path: (Int) -> String = ::path) {
            file.delete()
            val name = file.name
            when {
                name == "secret.zip" -> ZipOutputStream(file.outputStream().buffered(), "pass".toCharArray()).use { z ->
                    repeat(count) { i ->
                        z.putNextEntry(ZipParameters().apply {
                            fileNameInZip = path(i); isEncryptFiles = true; encryptionMethod = EncryptionMethod.ZIP_STANDARD
                        })
                        z.write(content(i)); z.closeEntry()
                    }
                }
                name.endsWith(".zip") -> ZipArchiveOutputStream(file).use { z ->
                    val time = java.util.Date(1_700_000_000_000)
                    repeat(count) { i ->
                        // The fields that Info-ZIP writes for every file.
                        z.putArchiveEntry(ZipArchiveEntry(path(i)).apply {
                            addExtraField(X5455_ExtendedTimestamp().apply { modifyJavaTime = time; accessJavaTime = time })
                            addExtraField(X7875_NewUnix())
                        })
                        z.write(content(i)); z.closeArchiveEntry()
                    }
                }
                name.endsWith(".7z") -> SevenZOutputFile(file).use { z ->
                    z.setContentCompression(SevenZMethod.DEFLATE) // LZMA2 would set up its large buffers for every file
                    repeat(count) { i ->
                        z.putArchiveEntry(SevenZArchiveEntry().apply { this.name = path(i); setLastModifiedDate(java.util.Date(1_700_000_000_000)) })
                        z.write(content(i)); z.closeArchiveEntry()
                    }
                }
                else -> TarArchiveOutputStream(file.outputStream().buffered().let { if (name.endsWith(".gz")) GZIPOutputStream(it) else it }, "UTF-8").use { t ->
                    t.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    t.setAddPaxHeadersForNonAsciiNames(true)
                    repeat(count) { i ->
                        t.putArchiveEntry(TarArchiveEntry(path(i)).apply { size = content(i).size.toLong(); userName = "user"; groupName = "group" })
                        t.write(content(i)); t.closeArchiveEntry()
                    }
                }
            }
        }
    }
}

/** Runs with a heap of 128 MB, which is as small as phones for this app get. Prints what happened. */
internal object HostileArchives {
    fun create(dir: File) {
        fun zip(name: String, count: Int, path: (Int) -> String, extra: ByteArray? = null) = File(dir, name).also { file ->
            ZipArchiveOutputStream(file).use { z ->
                repeat(count) { i ->
                    z.putArchiveEntry(ZipArchiveEntry(path(i)).apply { if (extra != null) setExtra(extra) })
                    z.closeArchiveEntry()
                }
            }
        }
        fun tar(name: String, count: Int, path: (Int) -> String, link: ((Int) -> String)? = null) = File(dir, name).also { file ->
            GZIPOutputStream(file.outputStream()).buffered().use { out ->
                // Written directly, because Commons takes about 30 ms for each very long name.
                fun record(name: String, type: Char, size: Int) = out.write(ByteArray(512).also {
                    TarArchiveEntry(name, type.code.toByte()).apply { this.size = size.toLong() }.writeEntryHeader(it) })
                fun long(type: Char, text: String) {
                    val bytes = text.toByteArray()
                    record("././@LongLink", type, bytes.size)
                    out.write(bytes.copyOf((bytes.size + 511) / 512 * 512))
                }
                repeat(count) { i ->
                    path(i).let { if (it.length > 99) long('L', it) }
                    link?.let { long('K', it(i)) }
                    record(path(i).take(99).trimEnd('/'), if (link == null) '0' else '2', 0)
                }
                out.write(ByteArray(1024))
            }
        }
        val long = "x".repeat(200)
        val many = 190_000
        // 300 empty extra fields with different numbers
        val fields = ByteBuffer.allocate(1200).order(ByteOrder.LITTLE_ENDIAN).apply { repeat(300) { putShort((0x4000 + it).toShort()); putShort(0) } }.array()
        val archives = listOf(
            zip("entries.zip", many, { "f$it" }) to "index memory",
            zip("paths.zip", 9_000, { "$it/" + "$long/".repeat(15) }) to "index memory",
            zip("fields.zip", 1_000, { "f$it" }, fields) to "index memory",
            tar("entries.tgz", many, { "f$it" }) to "index memory",
            tar("count.tgz", 200_001, { "" + it % 10 }) to "limit",
            tar("paths.tgz", 9_000, { "$it/" + "$long/".repeat(15) }) to "index memory",
            tar("deep.tgz", 30_000, { "d$it/" + "a/".repeat(60) + "f" }) to "index memory",
            tar("links.tgz", 20_000, { "f$it" }, { long.repeat(18) + it }) to "index memory",
            File(dir, "paths.7z").also { file ->
                SevenZOutputFile(file).use { z ->
                    z.setContentCompression(SevenZMethod.COPY)
                    // Commons takes minutes to write very many. The header holds two bytes for each character.
                    repeat(1_500) { i -> z.putArchiveEntry(SevenZArchiveEntry().apply { name = "$i/" + "$long/".repeat(19) }); z.write(1); z.closeArchiveEntry() }
                }
            } to "index memory",
        )
        zip("good.zip", 10_000, { "photos/2024/holiday-${it / 100}/IMG_20240801_$it.jpg" })
        File(dir, "expected").writeText(archives.joinToString("\n") { (file, message) -> "${file.name}=$message" })
    }

    @JvmStatic fun main(args: Array<String>) {
        TestEnv.init()
        val dir = File(args[0])
        for (line in File(dir, "expected").readLines()) {
            val (name, expected) = line.split('=')
            val started = System.nanoTime()
            val message = try {
                "opened with ${ArchiveFileSystem.open(File(dir, name).toPath().loc()).use { it.index }.memberCount} items"
            } catch (e: FsException) { e.message.orEmpty() }
            println("$name: $message, ${(System.nanoTime() - started) / 1_000_000} ms")
            check(expected in message) { "$name: $message" }
        }
        // The limit still leaves an ordinary archive of 10,000 files enough room here.
        check(ArchiveFileSystem.info(File(dir, "good.zip").toPath().loc()).memberCount == 10_000)
        println("limit ${ArchiveBudget.INDEX_BYTES}")
    }
}
