package dev.muntedcrocodile.filexplorer.core

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class ListingField { NAME, TYPE, MODE, LINK_COUNT, OWNER, GROUP, SIZE, MODIFIED, SYMLINK_TARGET, INODE, DEVICE, ALLOCATED_BLOCKS }
enum class SizeFormat { DECIMAL, BINARY, EXACT_BYTES }
enum class TimezoneSetting { LOCAL, UTC }
enum class Grouping { DIRECTORIES_FIRST, FILES_FIRST, MERGED }
enum class SortDirection { ASCENDING, DESCENDING }
data class SortOrder(val field: ListingField = ListingField.NAME, val direction: SortDirection = SortDirection.ASCENDING)
data class ViewSettings(
    val fields: Set<ListingField> = setOf(ListingField.NAME, ListingField.SIZE, ListingField.MODE, ListingField.LINK_COUNT, ListingField.OWNER, ListingField.GROUP, ListingField.MODIFIED),
    val sizeFormat: SizeFormat = SizeFormat.DECIMAL,
    val timezone: TimezoneSetting = TimezoneSetting.LOCAL,
    val timestampFormat: StrftimeFormat = StrftimeFormat.DEFAULT,
    val grouping: Grouping = Grouping.DIRECTORIES_FIRST,
    val sort: SortOrder = SortOrder(),
    val showHidden: Boolean = true,
)
/** Null means inherit this field; resetting a tab replaces overrides with ViewOverrides().
 * Applying a preset captures its complete settings, independent of later global changes.
 */
data class ViewOverrides(
    val fields: Set<ListingField>? = null,
    val sizeFormat: SizeFormat? = null,
    val timezone: TimezoneSetting? = null,
    val timestampFormat: StrftimeFormat? = null,
    val grouping: Grouping? = null,
    val sort: SortOrder? = null,
    val showHidden: Boolean? = null,
) {
    fun resolve(global: ViewSettings) = ViewSettings(
        fields ?: global.fields, sizeFormat ?: global.sizeFormat, timezone ?: global.timezone,
        timestampFormat ?: global.timestampFormat, grouping ?: global.grouping,
        sort ?: global.sort, showHidden ?: global.showHidden,
    )
    companion object {
        fun from(settings: ViewSettings) = ViewOverrides(
            settings.fields, settings.sizeFormat, settings.timezone, settings.timestampFormat,
            settings.grouping, settings.sort, settings.showHidden,
        )
    }
}
data class ViewPreset(val name: String, val settings: ViewSettings) {
    init { require(name.isNotBlank()) }
    fun applyToTab() = ViewOverrides.from(settings)
}

/** Strict documented subset, no silent Java-pattern reinterpretation, flags or epoch output.
 * Locale is English for textual names; timestamps remain raw Instants in storage.
 */
@ConsistentCopyVisibility
data class StrftimeFormat private constructor(val pattern: String) {
    fun format(instant: Instant, zone: ZoneId): String {
        val time = instant.atZone(zone)
        fun pattern(value: String) = DateTimeFormatter.ofPattern(value, Locale.ENGLISH).format(time)
        return buildString {
            var index = 0
            while (index < this@StrftimeFormat.pattern.length) {
                val char = this@StrftimeFormat.pattern[index++]
                if (char != '%') { append(char); continue }
                append(when (this@StrftimeFormat.pattern[index++]) {
                    '%' -> "%"
                    'd' -> pattern("dd")
                    'e' -> time.dayOfMonth.toString().padStart(2, ' ')
                    'm' -> pattern("MM")
                    'Y' -> pattern("uuuu")
                    'y' -> pattern("uu")
                    'H' -> pattern("HH")
                    'I' -> pattern("hh")
                    'M' -> pattern("mm")
                    'S' -> pattern("ss")
                    'p' -> pattern("a")
                    'a' -> pattern("EEE")
                    'A' -> pattern("EEEE")
                    'b' -> pattern("MMM")
                    'B' -> pattern("MMMM")
                    'j' -> time.dayOfYear.toString().padStart(3, '0')
                    'u' -> time.dayOfWeek.value.toString()
                    'w' -> (time.dayOfWeek.value % 7).toString()
                    'z' -> pattern("xx")
                    'Z' -> pattern("z")
                    'F' -> pattern("uuuu-MM-dd")
                    'T' -> pattern("HH:mm:ss")
                    'R' -> pattern("HH:mm")
                    else -> error("Only validated directives can reach formatting")
                })
            }
        }
    }
    companion object {
        val DEFAULT = StrftimeFormat("%d/%m/%Y - %H:%M:%S")
        const val GENERATOR_URL = "https://strftime.net/"
        const val SUPPORTED_DIRECTIVES = "%demYyHIMSpaAbBjuwzZFTR"
        fun parse(pattern: String): Outcome<StrftimeFormat> {
            if (pattern.isEmpty()) return invalid("Timestamp format must not be empty")
            var index = 0
            while (index < pattern.length) {
                if (pattern[index++] != '%') continue
                if (index == pattern.length) return invalid("Incomplete % directive at end of format")
                val code = pattern[index++]
                if (code !in SUPPORTED_DIRECTIVES) return invalid("Unsupported strftime directive: %$code")
            }
            return Outcome.Success(StrftimeFormat(pattern))
        }
        private fun invalid(message: String) = Outcome.Failed(Failure(FailureCode.INVALID_INPUT, message))
    }
}

data class TimestampFormatEdit(val settings: ViewSettings, val error: String?)
fun ViewSettings.editTimestampFormat(pattern: String): TimestampFormatEdit = when (val parsed = StrftimeFormat.parse(pattern)) {
    is Outcome.Success -> TimestampFormatEdit(copy(timestampFormat = parsed.value), null)
    is Outcome.Failed -> TimestampFormatEdit(this, parsed.failure.message)
}
fun ViewSettings.formatTimestamp(instant: Instant, localZone: ZoneId): String =
    timestampFormat.format(instant, if (timezone == TimezoneSetting.UTC) ZoneOffset.UTC else localZone)

fun formatSize(bytes: Long, format: SizeFormat): String {
    require(bytes >= 0)
    if (format == SizeFormat.EXACT_BYTES) return "$bytes B"
    val base = if (format == SizeFormat.DECIMAL) 1000 else 1024
    val units = if (format == SizeFormat.DECIMAL) listOf("B", "kB", "MB", "GB", "TB", "PB", "EB")
        else listOf("B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
    if (bytes < base) return "$bytes B"
    val divisor = BigDecimal(base)
    var value = BigDecimal(bytes)
    var unit = 0
    while (value >= divisor && unit < units.lastIndex) { value = value.divide(divisor); unit++ }
    value = value.round(MathContext(2, RoundingMode.HALF_UP))
    if (value >= divisor && unit < units.lastIndex) { value = value.divide(divisor); unit++ }
    val scale = (2 - value.precision() + value.scale()).coerceAtLeast(0)
    return "${value.setScale(scale, RoundingMode.HALF_UP).toPlainString()} ${units[unit]}"
}

/** Observable listing behavior: parent first, hidden included by default, raw field sorting,
 * unknowns last in either direction, stable raw-name tiebreaks. Group order never reverses
 * when a column's direction changes. The exact address is outside configurable columns.
 */
object ListingView {
    fun rows(entries: List<DirectoryEntry>, parent: ParentNavigation, settings: ViewSettings): List<ListingRow> {
        val visible = entries.filter { settings.showHidden || !it.rawName.startsWith('.') }
        return listOf(ListingRow.Parent(parent)) + visible.sortedWith(comparator(settings)).map { ListingRow.Item(it) }
    }
    private fun comparator(settings: ViewSettings) = Comparator<DirectoryEntry> { a, b ->
        fun group(entry: DirectoryEntry): Int {
            val directory = entry.metadata.type.valueOrNull() == EntryType.DIRECTORY
            return when (settings.grouping) {
                Grouping.MERGED -> 0
                Grouping.DIRECTORIES_FIRST -> if (directory) 0 else 1
                Grouping.FILES_FIRST -> if (directory) 1 else 0
            }
        }
        val grouped = group(a).compareTo(group(b))
        if (grouped != 0) grouped else {
            val compared = compareField(a, b, settings.sort)
            if (compared != 0) compared else a.rawName.compareTo(b.rawName)
        }
    }
    private fun <T : Comparable<T>> compare(a: T?, b: T?, direction: SortDirection): Int = when {
        a == null && b == null -> 0
        a == null -> 1
        b == null -> -1
        direction == SortDirection.DESCENDING -> b.compareTo(a)
        else -> a.compareTo(b)
    }
    private fun compareField(a: DirectoryEntry, b: DirectoryEntry, order: SortOrder): Int {
        val x = a.metadata; val y = b.metadata; val d = order.direction
        fun principal(a: Metadata<Principal>, b: Metadata<Principal>): Int {
            val left = a.valueOrNull(); val right = b.valueOrNull()
            if (left == null || right == null) return when {
                left == null && right == null -> 0
                left == null -> 1
                else -> -1
            }
            return if (left.name != null || right.name != null) compare(left.name, right.name, d)
                else compare(left.numericId, right.numericId, d)
        }
        return when (order.field) {
            ListingField.NAME -> compare(a.rawName, b.rawName, d)
            ListingField.TYPE -> compare(x.type.valueOrNull(), y.type.valueOrNull(), d)
            ListingField.MODE -> compare(x.mode.valueOrNull()?.bits, y.mode.valueOrNull()?.bits, d)
            ListingField.LINK_COUNT -> compare(x.linkCount.valueOrNull(), y.linkCount.valueOrNull(), d)
            ListingField.OWNER -> principal(x.owner, y.owner)
            ListingField.GROUP -> principal(x.group, y.group)
            ListingField.SIZE -> compare(x.sizeBytes.valueOrNull(), y.sizeBytes.valueOrNull(), d)
            ListingField.MODIFIED -> compare(x.modified.valueOrNull(), y.modified.valueOrNull(), d)
            ListingField.SYMLINK_TARGET -> compare(x.symlinkTarget.valueOrNull(), y.symlinkTarget.valueOrNull(), d)
            ListingField.INODE -> compare(x.inode.valueOrNull(), y.inode.valueOrNull(), d)
            ListingField.DEVICE -> compare(x.device.valueOrNull(), y.device.valueOrNull(), d)
            ListingField.ALLOCATED_BLOCKS -> {
                fun bytes(value: Metadata<BlockCount>) = value.valueOrNull()?.let {
                    java.math.BigInteger.valueOf(it.count) * java.math.BigInteger.valueOf(it.unitBytes)
                }
                compare(bytes(x.allocatedBlocks), bytes(y.allocatedBlocks), d)
            }
        }
    }
}
