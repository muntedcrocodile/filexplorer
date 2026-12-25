// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** Runs the production JNI folder reader in its own JVM, which needs the library on its path. */
class NativeDirectoryTest {
    @get:Rule val temp = TemporaryFolder()

    private fun run(vararg command: String) {
        val log = File(temp.root, "probe.log")
        val builder = ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(log)
        // File.list() in the probe decodes names with the locale's charset.
        builder.environment()["LC_ALL"] = "C.UTF-8"
        val process = builder.start()
        try {
            assertTrue("Timeout: ${command.first()}", process.waitFor(60, TimeUnit.SECONDS))
            assertEquals(log.readText(), 0, process.exitValue())
        } finally {
            process.destroyForcibly()
        }
    }

    @Test fun namesMatchFileListAndErrorsAreReported() {
        val jdk = System.getProperty("java.home")
        val lib = temp.newFolder("lib").path
        run("cc", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror", "-I$jdk/include", "-I$jdk/include/linux",
            "../terminal/src/main/cpp/fsops.c", "src/test/cpp/readdir_fault.c", "-Wl,--wrap=readdir",
            "-o", "$lib/libfilexplorer_pty.so")
        val classpath = listOf(NativeDirectoryProbe::class.java, NativeDirectoryReader::class.java, Unit::class.java)
            .map { File(checkNotNull(it.protectionDomain).codeSource.location.toURI()).path }.distinct()
        run("$jdk/bin/java", "-Xcheck:jni", "-Djava.library.path=$lib", "-cp", classpath.joinToString(File.pathSeparator),
            NativeDirectoryProbe::class.java.name, temp.newFolder("folders").path)
    }
}

object NativeDirectoryProbe {
    private fun names(dir: File) = NativeDirectoryReader(dir.path).use { reader ->
        generateSequence { reader.next() }.toList()
    }

    private fun code(read: () -> Unit) = try { read(); 0 } catch (e: DirectoryReadException) { e.code }

    private fun openHandles(dir: File) =
        File("/proc/self/fd").listFiles().orEmpty().count { it.canonicalPath == dir.canonicalPath }

    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0])
        // Emoji and invalid bytes are left out: only Android's runtime decodes those as File.list() there does.
        val odd = File(root, "odd").apply { check(mkdir()) }
        for (name in listOf(" lead", "trail ", "two  spaces", "new\nline", "tab\t", "\u0001\u007f", "-rf", "a\\b", "*?",
            "..hidden", "é", "e\u0301", "日本語", "\u202Ertl", "x".repeat(255))) {
            check(File(odd, name).createNewFile()) { name }
        }
        repeat(2000) { check(File(odd, "f$it").createNewFile()) }
        val listed = odd.list()!!.toList()
        check(listed.size == 2015) { listed.size }
        check(names(odd) == listed) { "Names differ from File.list()" }
        check(openHandles(odd) == 0)

        val empty = File(root, "empty").apply { check(mkdir()) }
        check(names(empty).isEmpty())

        val broken = File(root, "broken").apply { check(mkdir()) }
        check(File(broken, "bad-sector").createNewFile())
        check(code { names(broken) } == 5) { "EIO expected" }
        check(openHandles(broken) == 0)

        check(code { names(File(root, "missing")) } == 2) { "ENOENT expected" }
        check(code { names(File(broken, "bad-sector")) } == 20) { "ENOTDIR expected" }
    }
}
