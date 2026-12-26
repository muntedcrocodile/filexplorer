// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.fs.Entry
import org.json.JSONArray
import org.json.JSONObject

enum class SortKey(val label: String) { NAME("Name"), SIZE("Size"), MODIFIED("Modified"), TYPE("Type"), MODE("Mode"), OWNER("Owner"), GROUP("Group"), LINKS("Links"), EXTENSION("Ext") }
enum class Grouping(val label: String) { DIRECTORIES_FIRST("Directories first"), FILES_FIRST("Files first"), MIXED("Mixed") }

/** Optional metadata fields shown on each row (name and the exact location are always shown). */
enum class Field(val label: String) { MODE("Mode"), LINKS("Links"), OWNER("Owner"), GROUP("Group"), SIZE("Size"), MODIFIED("Modified"), TARGET("Link target") }

data class ViewSettings(
    val sizeFormat: SizeFormat = SizeFormat.DECIMAL,
    val utc: Boolean = false,
    val timeFormat: String = Strftime.DEFAULT,
    val sortKey: SortKey = SortKey.NAME,
    val ascending: Boolean = true,
    val grouping: Grouping = Grouping.DIRECTORIES_FIRST,
    val showHidden: Boolean = true,
    val fields: Set<Field> = Field.entries.toSet(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("sizeFormat", sizeFormat.name).put("utc", utc).put("timeFormat", timeFormat)
        .put("sortKey", sortKey.name).put("ascending", ascending).put("grouping", grouping.name)
        .put("showHidden", showHidden).put("fields", JSONArray(fields.map { it.name }))

    companion object {
        fun fromJson(o: JSONObject?): ViewSettings {
            if (o == null) return ViewSettings()
            val d = ViewSettings()
            return ViewSettings(
                sizeFormat = enumOr(o.optString("sizeFormat"), d.sizeFormat),
                utc = o.optBoolean("utc", d.utc),
                timeFormat = o.optString("timeFormat", d.timeFormat).takeIf { Strftime.validate(it) == null } ?: d.timeFormat,
                sortKey = enumOr(o.optString("sortKey"), d.sortKey),
                ascending = o.optBoolean("ascending", d.ascending),
                grouping = enumOr(o.optString("grouping"), d.grouping),
                showHidden = o.optBoolean("showHidden", d.showHidden),
                fields = o.optJSONArray("fields")?.let { a -> (0 until a.length()).mapNotNull { runCatching { Field.valueOf(a.getString(it)) }.getOrNull() }.toSet() } ?: d.fields,
            )
        }
    }
}

/** Explorer layout for one tab. Per tab only; the global default is always [LIST]. */
enum class ViewMode {
    LIST, GRID;

    /** What the path bar's toggle switches this mode to. */
    val toggled: ViewMode get() = if (this == GRID) LIST else GRID

    /** TalkBack label of the path bar's toggle while this mode is shown. */
    val toggleLabel: String get() = if (this == GRID) "Switch to list view" else "Switch to grid view"
}

/**
 * Per-tab overrides; null fields inherit the global defaults. [viewMode] is a tab-only override
 * (null = [ViewMode.LIST]); it is not part of [ViewSettings], defaults or presets.
 */
data class ViewOverrides(
    val sizeFormat: SizeFormat? = null,
    val utc: Boolean? = null,
    val timeFormat: String? = null,
    val sortKey: SortKey? = null,
    val ascending: Boolean? = null,
    val grouping: Grouping? = null,
    val showHidden: Boolean? = null,
    val fields: Set<Field>? = null,
    val viewMode: ViewMode? = null,
) {
    /** Nothing differs from the defaults. A list is the default view, also when it was chosen. */
    val isEmpty get() = copy(viewMode = null) == ViewOverrides() && effectiveViewMode == ViewMode.LIST

    val effectiveViewMode: ViewMode get() = viewMode ?: ViewMode.LIST

    fun resolve(d: ViewSettings) = ViewSettings(
        sizeFormat ?: d.sizeFormat, utc ?: d.utc, timeFormat ?: d.timeFormat, sortKey ?: d.sortKey,
        ascending ?: d.ascending, grouping ?: d.grouping, showHidden ?: d.showHidden, fields ?: d.fields,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        sizeFormat?.let { put("sizeFormat", it.name) }; utc?.let { put("utc", it) }; timeFormat?.let { put("timeFormat", it) }
        sortKey?.let { put("sortKey", it.name) }; ascending?.let { put("ascending", it) }; grouping?.let { put("grouping", it.name) }
        showHidden?.let { put("showHidden", it) }; fields?.let { f -> put("fields", JSONArray(f.map { it.name })) }
        viewMode?.let { put("viewMode", it.name) }
    }

    companion object {
        /** Overrides that turn [defaults] into [target] (fields equal to the default are inherited). Never sets [viewMode]. */
        fun diff(defaults: ViewSettings, target: ViewSettings) = ViewOverrides(
            target.sizeFormat.takeIf { it != defaults.sizeFormat }, target.utc.takeIf { it != defaults.utc },
            target.timeFormat.takeIf { it != defaults.timeFormat }, target.sortKey.takeIf { it != defaults.sortKey },
            target.ascending.takeIf { it != defaults.ascending }, target.grouping.takeIf { it != defaults.grouping },
            target.showHidden.takeIf { it != defaults.showHidden }, target.fields.takeIf { it != defaults.fields },
        )

        fun fromJson(o: JSONObject?): ViewOverrides {
            if (o == null) return ViewOverrides()
            return ViewOverrides(
                o.optString("sizeFormat").let { s -> SizeFormat.entries.firstOrNull { it.name == s } },
                if (o.has("utc")) o.getBoolean("utc") else null,
                o.optString("timeFormat").takeIf { it.isNotEmpty() && Strftime.validate(it) == null },
                o.optString("sortKey").let { s -> SortKey.entries.firstOrNull { it.name == s } },
                if (o.has("ascending")) o.getBoolean("ascending") else null,
                o.optString("grouping").let { s -> Grouping.entries.firstOrNull { it.name == s } },
                if (o.has("showHidden")) o.getBoolean("showHidden") else null,
                o.optJSONArray("fields")?.let { a -> (0 until a.length()).mapNotNull { runCatching { Field.valueOf(a.getString(it)) }.getOrNull() }.toSet() },
                o.optString("viewMode").let { s -> ViewMode.entries.firstOrNull { it.name == s } },
            )
        }
    }
}

private inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
    enumValues<E>().firstOrNull { it.name == name } ?: default

/** Sorting uses raw values (bytes, epoch millis), never the formatted strings. */
object Sorting {
    private val natural = Comparator<String> { a, b -> naturalCompare(a, b) }

    fun sort(entries: List<Entry>, s: ViewSettings): List<Entry> {
        val visible = if (s.showHidden) entries else entries.filter { !it.isHidden }
        val byKey: Comparator<Entry> = when (s.sortKey) {
            SortKey.NAME -> compareBy(natural) { it.name }
            SortKey.SIZE -> compareBy<Entry, Long?>(nullsFirst()) { it.size }
            SortKey.MODIFIED -> compareBy<Entry, Long?>(nullsFirst()) { it.modified }
            SortKey.TYPE -> compareBy { it.type.ordinal }
            SortKey.MODE -> compareBy<Entry, Int?>(nullsFirst()) { it.mode }
            SortKey.OWNER -> compareBy<Entry, String?>(nullsFirst()) { it.owner ?: it.uid?.toString() }
            SortKey.GROUP -> compareBy<Entry, String?>(nullsFirst()) { it.group ?: it.gid?.toString() }
            SortKey.LINKS -> compareBy<Entry, Long?>(nullsFirst()) { it.links }
            SortKey.EXTENSION -> compareBy<Entry, String>(natural) { it.name.substringAfterLast('.', "") }
        }
        val directed = (if (s.ascending) byKey else byKey.reversed()).thenComparing({ it.name }, natural)
        val grouped: Comparator<Entry> = when (s.grouping) {
            Grouping.DIRECTORIES_FIRST -> compareBy<Entry> { if (it.isDirectory) 0 else 1 }.then(directed)
            Grouping.FILES_FIRST -> compareBy<Entry> { if (it.isDirectory) 1 else 0 }.then(directed)
            Grouping.MIXED -> directed
        }
        return visible.sortedWith(grouped)
    }

    /** Case-insensitive natural order: "file2" < "file10". */
    fun naturalCompare(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]; val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
                // Compare numeric runs in place. Large listings should not allocate
                // substrings on each comparison, and a run can exceed Long.MAX_VALUE.
                while (i < ei && a[i] == '0') i++
                while (j < ej && b[j] == '0') j++
                val length = (ei - i) - (ej - j)
                if (length != 0) return length
                while (i < ei) {
                    val digit = a[i++].compareTo(b[j++])
                    if (digit != 0) return digit
                }
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        val rest = (a.length - i) - (b.length - j)
        return if (rest != 0) rest else a.compareTo(b)
    }
}
