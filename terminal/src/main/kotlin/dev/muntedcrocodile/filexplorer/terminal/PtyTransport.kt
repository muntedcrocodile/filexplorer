package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.TerminalSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** Ordered raw transport seam for later SSH PTY channels. No command/exec API.
 * One reader, serialized writes; close must wake readers and reap local children. */
interface PtyTransport {
    suspend fun read(buffer: ByteArray): Int
    suspend fun write(bytes: ByteArray)
    suspend fun resize(size: TerminalSize)
    suspend fun awaitExit(): Int
    suspend fun close()
}

internal object NativePty {
    init { System.loadLibrary("filexplorer_pty") }
    @JvmStatic external fun spawn(cwd: ByteArray, home: ByteArray, tmp: ByteArray, rows: Int, columns: Int, width: Int, height: Int): IntArray
    @JvmStatic external fun read(fd: Int, buffer: ByteArray): Int
    @JvmStatic external fun write(fd: Int, bytes: ByteArray, offset: Int, length: Int): Int
    @JvmStatic external fun resize(fd: Int, rows: Int, columns: Int, width: Int, height: Int)
    @JvmStatic external fun waitNoHang(pid: Int): Int
    @JvmStatic external fun hangup(fd: Int, pid: Int, force: Boolean)
    @JvmStatic external fun close(fd: Int)
}

internal fun TerminalSize.validated(): TerminalSize = apply {
    require(columns in 1..65535 && rows in 1..65535 && pixelWidth in 0..65535 && pixelHeight in 0..65535)
}

internal class LocalPtyTransport private constructor(private val fd: Int, val pid: Int) : PtyTransport {
    private val gate = Any() // fd lifetime and waitpid/signalling serialized, preventing fd/pid reuse races
    private val writer = Mutex()
    private val closer = Mutex()
    private var closed = false
    private var exit: Int? = null

    override suspend fun read(buffer: ByteArray): Int = withContext(Dispatchers.IO) {
        require(buffer.isNotEmpty())
        while (true) {
            val n = synchronized(gate) { if (closed) -1 else NativePty.read(fd, buffer) }
            if (n != 0) return@withContext n
            // Give queued writers a chance between bounded native poll calls.
            delay(1)
        }
        @Suppress("UNREACHABLE_CODE") -1
    }
    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        writer.withLock {
            var offset = 0
            while (offset < bytes.size) {
                val n = synchronized(gate) {
                    if (closed || exit != null) throw IOException("Terminal exited")
                    NativePty.write(fd, bytes, offset, bytes.size - offset)
                }
                offset += n
                if (n == 0) delay(2)
            }
        }
    }
    override suspend fun resize(size: TerminalSize) = withContext(Dispatchers.IO) {
        size.validated()
        synchronized(gate) {
            if (closed) throw IOException("Terminal closed")
            NativePty.resize(fd, size.rows, size.columns, size.pixelWidth, size.pixelHeight)
        }
    }
    private fun pollExit(): Int? = synchronized(gate) {
        if (exit == null) NativePty.waitNoHang(pid).takeIf { it != Int.MIN_VALUE }?.let { exit = it }
        exit
    }
    override suspend fun awaitExit(): Int = withContext(Dispatchers.IO) {
        while (true) { pollExit()?.let { return@withContext it }; delay(25) }
        @Suppress("UNREACHABLE_CODE") 0
    }
    override suspend fun close() = withContext(Dispatchers.IO) {
        closer.withLock {
            synchronized(gate) {
                if (closed) return@withLock
                if (pollExit() == null) NativePty.hangup(fd, pid, false)
            }
            repeat(20) { if (pollExit() == null) delay(25) }
            synchronized(gate) {
                if (pollExit() == null) NativePty.hangup(fd, pid, true)
                NativePty.close(fd)
                closed = true
            }
            awaitExit()
        }
    }
    companion object {
        suspend fun open(cwd: String, home: String, tmp: String, size: TerminalSize): LocalPtyTransport = withContext(Dispatchers.IO) {
            size.validated()
            val p = NativePty.spawn(cwd.toByteArray(Charsets.UTF_8), home.toByteArray(Charsets.UTF_8), tmp.toByteArray(Charsets.UTF_8),
                size.rows, size.columns, size.pixelWidth, size.pixelHeight)
            LocalPtyTransport(p[0], p[1])
        }
    }
}
