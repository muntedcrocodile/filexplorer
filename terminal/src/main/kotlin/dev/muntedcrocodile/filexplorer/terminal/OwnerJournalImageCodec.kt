// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import java.io.*
import java.security.MessageDigest

/** Existing v1 metadata bytes. Decoding never supplies a live owner or disposition authority. */
internal object OwnerJournalImageCodec {
    const val MAX_BYTES = 4 * 1024 * 1024
    const val MAX_RECORDS = 128
    private const val MAGIC = 0x46584f57
    fun encode(next: Map<String, OwnerJournal.Record>): ByteArray {

        val owned = linkedMapOf<String, OwnerJournal.Record>()
        val fields = ArrayList<List<ByteArray>>()
        val iterator = next.entries.iterator()
        var boundedSize = 44L
        while (iterator.hasNext()) {
            if (owned.size >= MAX_RECORDS) throw IOException("Owner journal record bound")
            val entry = iterator.next(); val r = entry.value
            if (entry.key != r.key || owned.put(r.key, r) != null) throw IOException("Owner journal identity mismatch")
            val row = listOf(r.key, r.kind, r.session, r.payload, r.stage, r.receipt).map { strictUtf8(it, 16384) }
            boundedSize += row.sumOf { 4L + it.size } + 1
            if (boundedSize > MAX_BYTES) throw IOException("Journal byte capacity; no eviction")
            fields.add(row)
        }
        val size = 12L + fields.sumOf { row -> row.sumOf { 4L + it.size } + 1 }
        if (size > MAX_BYTES - 32) throw IOException("Journal byte capacity; no eviction")
        val bytes = ByteArrayOutputStream(size.toInt())
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC); out.writeInt(1); out.writeInt(owned.size)
            for ((index, record) in owned.values.withIndex()) {
                for (value in fields[index]) { out.writeInt(value.size); out.write(value) }
                out.writeBoolean(record.consumed)
            }
        }
        val data = bytes.toByteArray(); val checksum = MessageDigest.getInstance("SHA-256").digest(data)
        return data + checksum
    }
    fun decode(data: ByteArray): Map<String, OwnerJournal.Record> {
        if (data.size !in 44..MAX_BYTES) throw IOException("Owner journal byte bound")
        val payload = data.copyOfRange(0, data.size - 32)
        val expected = data.copyOfRange(data.size - 32, data.size)
        if (!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(payload), expected))
            throw IOException("Owner journal checksum mismatch; state retained")
        val result = linkedMapOf<String, OwnerJournal.Record>()
        DataInputStream(ByteArrayInputStream(payload)).use { input ->
            if (input.readInt() != MAGIC || input.readInt() != 1) throw IOException("Unsupported owner journal")
            val count = input.readInt(); if (count !in 0..128) throw IOException("Owner journal record bound")
            repeat(count) {
                val values = List(6) {
                    val n = input.readInt(); if (n !in 0..16384 || n > input.available()) throw IOException("Owner journal field bound")
                    val raw = ByteArray(n).also { input.readFully(it) }
                    val text = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(raw)).toString()
                    strictUtf8(text, 16384); text
                }
                val record = OwnerJournal.Record(values[0], values[1], values[2], values[3], values[4], values[5], input.readUnsignedByte().also { if (it !in 0..1) throw IOException("Invalid journal consumed marker") } == 1)
                if (result.put(record.key, record) != null) throw IOException("Duplicate journal identity")
            }
            if (input.available() != 0) throw IOException("Trailing owner journal data")
        }
        return java.util.Collections.unmodifiableMap(result)
    }
}
