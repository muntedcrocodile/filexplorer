// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/** Writes a time zone as the file /etc/localtime of a Linux system, in version 2 of the format in RFC 9636. */
internal object ZoneFile {
    private data class Kind(val offset: Int, val summer: Boolean, val name: String)

    private val NAME = Regex("[A-Za-z]{3,6}")

    /**
     * Writes [file] with what [make] returns, unless it is there already for the same [key]. Making it
     * takes about a tenth of a second on a phone, which each new shell would wait for.
     */
    @Synchronized
    fun update(file: File, key: String, make: () -> ByteArray) {
        val note = File(file.path + ".key")
        // With a checksum, because Linux can write to the file.
        fun line(content: ByteArray) = "$key ${content.contentHashCode()}"
        if (file.isFile && note.isFile && note.readText() == line(file.readBytes())) return
        val content = make()
        ShellFiles.writeAtomically(file, content)
        ShellFiles.writeAtomically(note, line(content).toByteArray())
    }

    /** [english] decides the names: Android has "AEDT" only in Australian English. */
    fun bytes(zone: TimeZone, english: Locale): ByteArray {
        val rules = zone.toZoneId().rules
        // Looking up a name is slow on Android, and a zone has hundreds of changes between a few kinds.
        val known = HashMap<Pair<Int, Boolean>, Kind>()
        fun kind(at: Instant): Kind {
            val offset = rules.getOffset(at).totalSeconds
            val summer = rules.isDaylightSavings(at)
            return known.getOrPut(offset to summer) { Kind(offset, summer, name(zone, offset, summer, english)) }
        }
        val changes = generateSequence(rules.nextTransition(FIRST)) { rules.nextTransition(it.instant) }
            .map { it.instant }.takeWhile { it <= LAST }.toList()
        // The first kind is also the one before the first change.
        val used = listOf(kind(FIRST)) + changes.map(::kind)
        val kinds = used.distinct()
        val names = kinds.map { it.name }.distinct()

        val bytes = ByteArrayOutputStream()
        with(DataOutputStream(bytes)) {
            fun header(vararg counts: Int) {
                write("TZif2".toByteArray())
                write(ByteArray(15))
                counts.forEach(::writeInt)
            }
            // The old part with times of 32 bits comes first. Nothing here reads it, so it only says UTC.
            header(0, 0, 0, 0, 1, 1)
            write(ByteArray(7))
            header(0, 0, 0, changes.size, kinds.size, names.sumOf { it.length + 1 })
            changes.forEach { writeLong(it.epochSecond) }
            used.drop(1).forEach { writeByte(kinds.indexOf(it)) }
            for (kind in kinds) {
                writeInt(kind.offset)
                writeByte(if (kind.summer) 1 else 0)
                writeByte(names.takeWhile { it != kind.name }.sumOf { it.length + 1 })
            }
            names.forEach { write("$it\u0000".toByteArray()) }
            // What holds after the last change, with the sign turned round.
            write("\n<${used.last().name}>${digits(-used.last().offset, ":")}\n".toByteArray())
        }
        return bytes.toByteArray()
    }

    /** "CET" where the zone has such a name today, else the offset, as in "+0530". */
    private fun name(zone: TimeZone, offset: Int, summer: Boolean, english: Locale): String {
        val today = (zone.rawOffset + if (summer) zone.dstSavings else 0) / 1000
        val name = zone.getDisplayName(summer, TimeZone.SHORT, english)
        if (offset == today && NAME.matches(name)) return name
        return digits(offset, "")
    }

    private fun digits(offset: Int, colon: String): String {
        val minutes = abs(offset) / 60
        return "%s%02d%s%02d".format(Locale.ROOT, if (offset < 0) "-" else "+", minutes / 60, colon, minutes % 60)
    }

    private val FIRST = Instant.parse("1900-01-01T00:00:00Z")
    private val LAST = Instant.parse("2100-01-01T00:00:00Z")
}
