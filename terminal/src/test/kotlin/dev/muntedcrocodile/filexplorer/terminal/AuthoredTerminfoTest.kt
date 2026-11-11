// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import android.content.ContextWrapper
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions

/** Exact source-built assets; host private-data deployment, no Android runtime claim. */
class AuthoredTerminfoTest {
    private class Fixture : AutoCloseable {
        val root = Files.createTempDirectory("fx-terminfo-")
        val context = object : ContextWrapper(null) { override fun getNoBackupFilesDir() = root.toFile() }
        val assets = Path.of(System.getProperty("filexplorer.host.fixture"), "assets")
        fun owner(assetRoot: Path = assets) = AuthoredTerminfo(context) { assetRoot }
        override fun close() { root.toFile().deleteRecursively() }
    }
    private fun refuses(block: () -> Unit) { try { block(); fail("Must refuse uncertain/tampered data") } catch (_: IOException) {} }
    private fun enabled() = assumeTrue(System.getProperty("filexplorer.host.owner") == "true" && (System.getProperty("filexplorer.host.fixture") ?: "").endsWith("interop-host"))
    @Test fun exactHashFormatGenerationPrivatePermissionsAndReopen() {
        enabled(); Fixture().use { f ->
            val generation = f.owner().prepare()
            assertTrue(generation.fileName.toString().matches(Regex("[a-f0-9]{64}-[a-f0-9]{64}-ti32v1")))
            assertEquals(generation, f.owner().prepare())
            for (path in listOf(generation, generation.parent, generation.resolve("x")))
                assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(path))
            for (path in listOf(generation.resolve("x/xterm-256color"), generation.resolve("manifest.txt"), generation.parent.resolve("index"), generation.parent.resolve("owner.lock")))
                assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path))
            assertArrayEquals(Files.readAllBytes(f.assets.resolve("filexplorer-shell/terminfo/x/xterm-256color")), Files.readAllBytes(generation.resolve("x/xterm-256color")))
        }
    }
    @Test fun committedCorruptionMissingDataOrOwnerStateNeverResets() {
        enabled()
        for (relative in listOf("x/xterm-256color", "manifest.txt", "../index", "../owner.lock")) Fixture().use { f ->
            val generation = f.owner().prepare(); Files.delete(generation.resolve(relative))
            refuses { f.owner().prepare() }; assertFalse(Files.exists(generation.resolve(relative)))
        }
        Fixture().use { f ->
            val owner = f.owner(); val data = owner.prepare().resolve("x/xterm-256color")
            Files.write(data, byteArrayOf(0)); refuses { owner.prepare() }; refuses { owner.prepare() }
            assertEquals(1, Files.size(data))
        }
    }
    @Test fun symlinkUnknownAndInterruptedStateAreHeld() {
        enabled()
        for (relative in listOf("x/xterm-256color", "manifest.txt", "x")) Fixture().use { f ->
            val generation = f.owner().prepare(); val path = generation.resolve(relative)
            val saved = path.resolveSibling(path.fileName.toString() + ".saved"); Files.move(path, saved); Files.createSymbolicLink(path, saved)
            refuses { f.owner().prepare() }; assertTrue(Files.isSymbolicLink(path))
        }
        for (name in listOf("index.next", "unknown.staging", "unowned")) Fixture().use { f ->
            val generation = f.owner().prepare(); val path = generation.parent.resolve(name); Files.write(path, byteArrayOf())
            refuses { f.owner().prepare() }; assertTrue(Files.exists(path))
        }
        Fixture().use { f ->
            Files.createSymbolicLink(f.root.resolve("terminal-terminfo"), f.root)
            refuses { f.owner().prepare() }
        }
    }
    @Test fun admittedCapacityChecksumAndPermissionFailuresNeverEvictOrRepair() {
        enabled()
        fun index(path: Path, records: String) {
            val body=("FXTIINDEX1\n"+records).toByteArray(Charsets.US_ASCII)
            Files.write(path,body+java.security.MessageDigest.getInstance("SHA-256").digest(body))
        }
        Fixture().use { f ->
            val dir=f.owner().prepare();val state=dir.parent.resolve("index")
            index(state,"${dir.fileName} ADMITTED\n");val before=Files.readAllBytes(state)
            refuses { f.owner().prepare() };assertArrayEquals(before,Files.readAllBytes(state))
        }
        Fixture().use { f ->
            val dir=f.owner().prepare();val state=dir.parent.resolve("index")
            index(state,(1..16).joinToString(""){"${it.toString(16).padStart(64,'0')}-${"0".repeat(64)}-ti32v1 COMMITTED\n"})
            val before=Files.readAllBytes(state);refuses { f.owner().prepare() };assertArrayEquals(before,Files.readAllBytes(state))
        }
        Fixture().use { f ->
            val dir=f.owner().prepare();Files.write(dir.parent.resolve("index"),byteArrayOf(0));refuses { f.owner().prepare() }
        }
        Fixture().use { f ->
            val dir=f.owner().prepare();Files.setPosixFilePermissions(dir.resolve("x/xterm-256color"),PosixFilePermissions.fromString("rw-r--r--"));refuses { f.owner().prepare() }
        }
    }
    @Test fun ncursesPathDelimitersRefusedBeforePrivateAdmission() {
        enabled(); Fixture().use { f ->
            for (name in listOf("line\nbreak","tab\tbreak","colon:break")) {
                val path=f.root.resolve(name);Files.createDirectory(path)
                val context=object:ContextWrapper(null){override fun getNoBackupFilesDir()=path.toFile()}
                refuses { AuthoredTerminfo(context){f.assets}.prepare() }
                assertFalse(Files.exists(path.resolve("terminal-terminfo")))
            }
        }
    }
    @Test fun assetTamperRefusedBeforeAdmissionNoSystemFallback() {
        enabled(); Fixture().use { f ->
            val assets = f.root.resolve("fixture-assets")
            Files.walk(f.assets).use { paths -> paths.forEach { path ->
                val dest = assets.resolve(f.assets.relativize(path)); if (Files.isDirectory(path)) Files.createDirectories(dest) else Files.copy(path, dest)
            } }
            Files.write(assets.resolve("filexplorer-shell/terminfo/x/xterm-256color"), byteArrayOf(0))
            refuses { f.owner(assets).prepare() }; assertFalse(Files.exists(f.root.resolve("terminal-terminfo")))
        }
    }
}
