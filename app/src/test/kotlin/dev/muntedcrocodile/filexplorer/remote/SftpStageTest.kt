// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsException
import org.junit.Assert.*
import org.junit.Test

/** ADR-0013: a job writes only into the empty stage it created, not into a file that took its name. */
class SftpStageTest {
    private val conn = Connection("stage", Protocol.SFTP, "label", "server.invalid", username = "me")
    private val path = "/dest/stage"
    private val others: Map<String, () -> FakeSftpServer.Node> = mapOf(
        "contents" to { FakeSftpServer.Node("theirs".toByteArray()) },
        "time" to { FakeSftpServer.Node(time = 1_600_000_001) },
        "mode" to { FakeSftpServer.Node(mode = 384) },
        "owner" to { FakeSftpServer.Node().apply { uid = 7 } },
        "group" to { FakeSftpServer.Node().apply { gid = 7 } },
        "link" to { FakeSftpServer().link("/dest/other") },
    )

    private fun refused(name: String, other: FakeSftpServer.Node, swap: FakeSftpServer.(() -> Unit) -> Unit): FakeSftpServer {
        val server = FakeSftpServer()
        SftpSession(conn, server.client()).use { session ->
            session.createFile(path)
            val stage = session.stat(path)
            server.log.clear()
            server.swap { server.files[path] = other }
            assertThrows(name, FsException::class.java) { session.openStage(stage).use { it.write(1) } }
        }
        assertEquals(name, emptyList<String>(), server.log.filter { it.startsWith("write") })
        return server
    }

    @Test fun anotherFileAtTheStageNameIsNotEvenOpened() {
        for ((name, other) in others)
            assertEquals(name, emptyList<String>(), refused(name, other()) { swap -> swap() }.log)
    }

    @Test fun anotherFileThatArrivesBetweenTheLookAndTheOpenIsNotWritten() {
        for ((name, other) in others) refused(name, other()) { swap -> afterLstat = { if (it == path) swap() } }
    }

    @Test fun theStageItselfIsWrittenAlsoAfterItWasRead() {
        val server = FakeSftpServer()
        SftpSession(conn, server.client()).use { session ->
            session.createFile(path)
            val stage = session.stat(path)
            server.files.getValue(path).accessed = 9
            session.openStage(stage).use { it.write(1) }
        }
        assertArrayEquals(byteArrayOf(1), server.files.getValue(path).data)
    }
}
