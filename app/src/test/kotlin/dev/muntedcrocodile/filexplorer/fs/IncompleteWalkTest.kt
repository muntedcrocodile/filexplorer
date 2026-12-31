// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import dev.muntedcrocodile.filexplorer.archive.FakeJobContext
import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.ops.TransferJob
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IncompleteWalkTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun moveRejectsAnIncompleteSubfolderBeforeTransferringItsVisibleChildren() {
        val source = temp.newFolder("source").toPath().loc()
        val partial = temp.newFolder("source", "partial").toPath().loc()
        val visible = temp.newFile("source/partial/visible")
        val dest = temp.newFolder("dest")
        val root = temp.root.absolutePath + "/"
        FileSystems.register(object : FileSystem by JavaIoFileSystem {
            override fun handles(location: Location) = location is Location.Local && location.path.startsWith(root)
            override fun list(dir: Location) = JavaIoFileSystem.list(dir).copy(complete = dir != partial, note = "Still loading")
        })
        val spec = JSONObject().put("sources", JSONArray(listOf(source.toJson())))
            .put("dest", dest.toPath().loc().toJson()).put("move", true)
        val failure = assertThrows(FsException::class.java) {
            runBlocking { TransferJob.run(spec, FakeJobContext()) }
        }
        assertEquals("Incomplete listing. Kept partial. Still loading", failure.message)
        assertTrue(visible.isFile)
        assertTrue(dest.listFiles()!!.isEmpty())
    }
}
