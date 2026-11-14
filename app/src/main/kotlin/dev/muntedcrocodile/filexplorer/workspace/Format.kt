// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.fs.EntryType
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.IsoFields
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.math.abs

enum class SizeFormat(val label: String) { DECIMAL("Decimal (kB, MB)"), BINARY("Binary (KiB, MiB)"), EXACT("Exact bytes") }

object Format {
    /** 1,500,000 -> "1.5 MB" (two significant figures by default). */
    fun size(bytes: Long?, format: SizeFormat): String {
        if (bytes == null) return "?"
        if (format == SizeFormat.EXACT) return "%,d".format(Locale.ROOT, bytes)
        val base = if (format == SizeFormat.DECIMAL) 1000.0 else 1024.0
        val units = if (format == SizeFormat.DECIMAL) listOf("B", "kB", "MB", "GB", "TB", "PB", "EB")
            else listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
        if (bytes < base) return "$bytes B"
        var value = bytes.toDouble()
        var i = 0
        while (value >= base && i < units.size - 1) { value /= base; i++ }
        // Two significant figures; rounding may carry into the next unit (999.6 kB -> 1.0 MB).
        var text = sig2(value)
        if (text.toDouble() >= base && i < units.size - 1) { value /= base; i++; text = sig2(value) }
        return "$text ${units[i]}"
    }

    private fun sig2(v: Double): String = when {
        v >= 100 -> "%.0f".format(Locale.ROOT, Math.round(v / 10.0) * 10.0)
        v >= 10 -> "%.0f".format(Locale.ROOT, v)
        else -> "%.1f".format(Locale.ROOT, v)
    }

    /** "drwxr-xr-x" style, including setuid/setgid/sticky. */
    fun mode(type: EntryType, mode: Int?): String {
        if (mode == null) return type.glyph + "?????????"
        val sb = StringBuilder().append(type.glyph)
        val bits = intArrayOf(0x100, 0x80, 0x40, 0x20, 0x10, 0x8, 0x4, 0x2, 0x1)
        val chars = "rwxrwxrwx"
        for (i in 0 until 9) sb.append(if (mode and bits[i] != 0) chars[i] else '-')
        fun special(index: Int, flag: Int, set: Char, setNoExec: Char) {
            if (mode and flag != 0) sb.setCharAt(index, if (sb[index] == 'x') set else setNoExec)
        }
        special(3, 0x800, 's', 'S')
        special(6, 0x400, 's', 'S')
        special(9, 0x200, 't', 'T')
        return sb.toString()
    }

    fun octal(mode: Int?) = mode?.let { "%04o".format(it and 0xfff) } ?: "?"
}

/**
 * strftime(3) subset with strict validation: unknown directives are errors rather than
 * being silently reinterpreted.
 */
object Strftime {
    const val DEFAULT = "%d/%m/%Y - %H:%M:%S"
    const val GENERATOR_URL = "https://strftime.org/"
    val presets = listOf(
        "Default" to DEFAULT,
        "ISO 8601" to "%Y-%m-%d %H:%M:%S",
        "ISO with zone" to "%Y-%m-%dT%H:%M:%S%z",
        "ls -l" to "%b %e %H:%M",
        "US" to "%m/%d/%Y %I:%M %p",
        "Compact" to "%y%m%d-%H%M",
    )
    private const val DIRECTIVES = "aAbBcCdDeFgGhHIjklmMnpRsStTuUVwWxXyYzZ%+"

    /** Returns null when valid, otherwise an error message. */
    fun validate(pattern: String): String? {
        if (pattern.isEmpty()) return "Format is empty"
        var i = 0
        while (i < pattern.length) {
            if (pattern[i] == '%') {
                if (i + 1 >= pattern.length) return "Format ends with a lone %"
                var c = pattern[i + 1]
                var skip = 2
                if (c == '-' || c == '_' || c == '0') {
                    if (i + 2 >= pattern.length) return "Incomplete directive at position ${i + 1}"
                    c = pattern[i + 2]; skip = 3
                }
                if (c !in DIRECTIVES) return "Unsupported directive %$c at position ${i + 1}"
                i += skip
            } else i++
        }
        return null
    }

    fun format(epochMillis: Long?, pattern: String, utc: Boolean): String {
        if (epochMillis == null) return "?"
        val zone: ZoneId = if (utc) ZoneOffset.UTC else ZoneId.systemDefault()
        val t = ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), zone)
        val sb = StringBuilder()
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (ch != '%' || i + 1 >= pattern.length) { sb.append(ch); i++; continue }
            var c = pattern[i + 1]
            var pad: Char? = null // null = default, '-' = none, '_' = space, '0' = zero
            var skip = 2
            if ((c == '-' || c == '_' || c == '0') && i + 2 < pattern.length) { pad = c; c = pattern[i + 2]; skip = 3 }
            fun num(v: Int, width: Int, defaultPad: Char = '0'): String {
                val p = when (pad) { '-' -> null; '_' -> ' '; '0' -> '0'; else -> defaultPad }
                val s = abs(v).toString()
                val padded = if (p == null || s.length >= width) s else p.toString().repeat(width - s.length) + s
                return if (v < 0) "-$padded" else padded
            }
            val en = Locale.ENGLISH
            sb.append(when (c) {
                'a' -> t.dayOfWeek.getDisplayName(TextStyle.SHORT, en)
                'A' -> t.dayOfWeek.getDisplayName(TextStyle.FULL, en)
                'b', 'h' -> t.month.getDisplayName(TextStyle.SHORT, en)
                'B' -> t.month.getDisplayName(TextStyle.FULL, en)
                'c' -> format(epochMillis, "%a %b %e %H:%M:%S %Y", utc)
                'C' -> num(t.year / 100, 2)
                'd' -> num(t.dayOfMonth, 2)
                'D' -> format(epochMillis, "%m/%d/%y", utc)
                'e' -> num(t.dayOfMonth, 2, ' ')
                'F' -> format(epochMillis, "%Y-%m-%d", utc)
                'g' -> num(t.get(IsoFields.WEEK_BASED_YEAR) % 100, 2)
                'G' -> num(t.get(IsoFields.WEEK_BASED_YEAR), 4)
                'H' -> num(t.hour, 2)
                'I' -> num((t.hour + 11) % 12 + 1, 2)
                'j' -> num(t.dayOfYear, 3)
                'k' -> num(t.hour, 2, ' ')
                'l' -> num((t.hour + 11) % 12 + 1, 2, ' ')
                'm' -> num(t.monthValue, 2)
                'M' -> num(t.minute, 2)
                'n' -> "\n"
                'p' -> if (t.hour < 12) "AM" else "PM"
                'R' -> format(epochMillis, "%H:%M", utc)
                's' -> (epochMillis / 1000).toString()
                'S' -> num(t.second, 2)
                't' -> "\t"
                'T' -> format(epochMillis, "%H:%M:%S", utc)
                'u' -> t.dayOfWeek.value.toString()
                'U' -> num(t.get(WeekFields.of(java.time.DayOfWeek.SUNDAY, 7).weekOfYear()), 2)
                'V' -> num(t.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), 2)
                'w' -> (t.dayOfWeek.value % 7).toString()
                'W' -> num(t.get(WeekFields.of(java.time.DayOfWeek.MONDAY, 7).weekOfYear()), 2)
                'x' -> format(epochMillis, "%m/%d/%y", utc)
                'X' -> format(epochMillis, "%H:%M:%S", utc)
                'y' -> num(t.year % 100, 2)
                'Y' -> t.year.toString()
                'z' -> t.offset.totalSeconds.let { s -> (if (s < 0) "-" else "+") + "%02d%02d".format(abs(s) / 3600, abs(s) % 3600 / 60) }
                'Z' -> t.zone.getDisplayName(TextStyle.SHORT, en)
                '+' -> format(epochMillis, "%a %b %e %H:%M:%S %Z %Y", utc)
                '%' -> "%"
                else -> "%$c"
            })
            i += skip
        }
        return sb.toString()
    }
}
