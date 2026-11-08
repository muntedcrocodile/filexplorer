package dev.muntedcrocodile.filexplorer.jobs

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.*

/** Android private SQLite persistence. Platform execution is covered by instrumentation, not JVM stubs. */
class SQLiteJobJournal(file: File) : JobJournal {
    private val channel: FileChannel
    private val lock: java.nio.channels.FileLock
    private val database: SQLiteDatabase
    init {
        require(file.parentFile?.isDirectory == true) { "SQLite journal needs an existing private parent directory" }
        channel = FileChannel.open(File(file.path + ".owner").toPath(), CREATE, WRITE)
        try {
            lock = channel.tryLock() ?: error("Job journal already owned")
            try {
                database = SQLiteDatabase.openOrCreateDatabase(file, null)
                try {
                    database.execSQL("PRAGMA synchronous=EXTRA")
                    database.rawQuery("PRAGMA synchronous", null).use {
                        check(it.moveToFirst() && it.getInt(0) == 3) { "Required SQLite synchronization unavailable" }
                    }
                    // Chunk rows avoid Android CursorWindow's per-row blob limit.
                    database.execSQL("CREATE TABLE IF NOT EXISTS journal_chunks (seq INTEGER PRIMARY KEY, payload BLOB NOT NULL)")
                } catch (e: Exception) { database.close(); throw e }
            } catch (e: Exception) { lock.release(); throw e }
        } catch (e: Exception) { channel.close(); throw e }
    }
    override fun load(): ByteArray? = database.rawQuery("SELECT seq, payload FROM journal_chunks ORDER BY seq", null).use {
        val result = java.io.ByteArrayOutputStream()
        var count = 0
        while (it.moveToNext()) {
            require(it.getInt(0) == count++) { "Missing journal chunk" }
            val chunk = it.getBlob(1)
            require(chunk.size <= 256 * 1024 && result.size() + chunk.size <= 64 * 1024 * 1024)
            result.write(chunk)
        }
        if (count == 0) null else result.toByteArray()
    }
    override fun save(bytes: ByteArray) {
        database.beginTransaction()
        try {
            require(bytes.size in 1..64 * 1024 * 1024)
            database.delete("journal_chunks", null, null)
            var offset = 0
            var sequence = 0
            while (offset < bytes.size) {
                val end = minOf(offset + 256 * 1024, bytes.size)
                val values = ContentValues().apply { put("seq", sequence++); put("payload", bytes.copyOfRange(offset, end)) }
                check(database.insertOrThrow("journal_chunks", null, values) != -1L)
                offset = end
            }
            database.setTransactionSuccessful()
        } finally { database.endTransaction() }
    }
    override fun close() { try { database.close() } finally { lock.release(); channel.close() } }
}
