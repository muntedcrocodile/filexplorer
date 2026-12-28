// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoneFileTest {
    /** The offset, summer time and name that a reader of the file finds for a time. */
    private fun read(file: ByteArray, at: Long): Triple<Int, Boolean, String> {
        val b = ByteBuffer.wrap(file)
        assertEquals("TZif2", String(file, 0, 5))
        val start = 44 + 7
        assertEquals("TZif2", String(file, start, 5))
        val (changes, kinds, letters) = List(3) { b.getInt(start + 32 + 4 * it) }
        val times = start + 44
        val types = times + 9 * changes
        assertEquals('\n', file[types + 6 * kinds + letters].toInt().toChar())
        val last = (0 until changes).lastOrNull { b.getLong(times + 8 * it) <= at }
        val type = types + 6 * (if (last == null) 0 else file[times + 8 * changes + last].toInt())
        val name = types + 6 * kinds + file[type + 5]
        val end = (name until file.size).first { file[it].toInt() == 0 }
        return Triple(b.getInt(type), file[type + 4].toInt() == 1, String(file, name, end - name))
    }

    @Test fun theFileSaysWhatJavaSaysForEveryZone() {
        for (id in TimeZone.getAvailableIDs() + "GMT+05:30") {
            val zone = TimeZone.getTimeZone(id)
            val rules = zone.toZoneId().rules
            val file = ZoneFile.bytes(zone, Locale.ENGLISH)
            for (day in -25_000L..47_000L step 97) {
                val at = Instant.ofEpochSecond(day * 86_400 + 43_200)
                val offset = read(file, at.epochSecond).first
                assertEquals("$id at $at", rules.getOffset(at).totalSeconds, offset)
            }
        }
    }

    @Test fun namesAreKnownOnesOrNumbers() {
        val summer = Instant.parse("2026-07-01T12:00:00Z").epochSecond
        assertEquals(Triple(7200, true, "CEST"), read(ZoneFile.bytes(TimeZone.getTimeZone("Europe/Berlin"), Locale.ENGLISH), summer))
        assertEquals(Triple(19_800, false, "+0530"), read(ZoneFile.bytes(TimeZone.getTimeZone("GMT+05:30"), Locale.ENGLISH), summer))
        assertEquals(Triple(0, false, "UTC"), read(ZoneFile.bytes(TimeZone.getTimeZone("UTC"), Locale.ENGLISH), summer))
    }

    @Test fun theFileIsMadeAgainOnlyIfSomethingChanged() {
        val folder = Files.createTempDirectory("zone").toFile()
        try {
            val file = File(folder, "localtime")
            var made = 0
            fun update(key: String) = ZoneFile.update(file, key) { made++; key.toByteArray() }
            repeat(3) { update("Sydney") }
            assertEquals(1, made)
            update("Berlin")
            assertEquals("Berlin", file.readText())
            file.writeText("broken in Linux")
            update("Berlin")
            assertEquals("Berlin", file.readText())
            file.delete()
            update("Berlin")
            assertTrue(file.isFile)
            assertEquals(4, made)
        } finally {
            folder.deleteRecursively()
        }
    }
}
