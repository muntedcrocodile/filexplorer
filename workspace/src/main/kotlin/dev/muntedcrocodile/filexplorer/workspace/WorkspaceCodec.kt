package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.core.*
import java.io.*
import java.security.MessageDigest
import java.time.Instant

/** Exact UTF-16 code units, including opaque backend spellings; no URI/path normalization. */
internal object WorkspaceCodec {
    const val MAX_BYTES = 32 * 1024 * 1024L
    fun validate(record: WorkspaceRecord) {
        require(record.tabs.size <= 256 && record.tabs.map { it.id }.distinct().size == record.tabs.size)
        val ids = record.tabs.map { it.id }.toSet()
        require(record.active == null || record.active in ids)
        require((ids.isEmpty()) == (record.active == null))
        require(record.active == null || record.active in record.visible)
        require(record.visible.size <= 2 && record.visible.distinct().size == record.visible.size && record.visible.all { it in ids })
        require(record.bookmarks.size <= 100_000 && record.bookmarks.map { it.id }.distinct().size == record.bookmarks.size)
        require(record.presets.size <= 4096 && record.presets.map { it.name }.distinct().size == record.presets.size)
        record.tabs.forEach {
            require(it.history.size in 1..100_000 && it.history.last() == it.current)
            require(it.selection.size <= 100_000 && it.selection.map { s -> s.location }.distinct().size == it.selection.size)
        }
    }
    fun encode(record: WorkspaceRecord): ByteArray {
        validate(record)
        val payload = object : ByteArrayOutputStream() {
            override fun write(b: Int) { require(count.toLong() + 1 + 32 <= MAX_BYTES); super.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { require(count.toLong() + len + 32 <= MAX_BYTES); super.write(b, off, len) }
        }.also { buffer -> Writer(DataOutputStream(buffer)).run {
            n(1)
            list(record.tabs) { t -> s(t.id.value); location(t.current); list(t.history, ::location); list(t.selection) { location(it.location); evidence(it.expected) }; overrides(t.overrides) }
            opt(record.active) { s(it.value) }; list(record.visible) { s(it.value) }
            list(record.bookmarks) { s(it.id); s(it.name); location(it.location) }
            settings(record.defaults); list(record.presets) { s(it.name); settings(it.settings) }
        } }.toByteArray()
        require(payload.size + 32 <= MAX_BYTES)
        return digest(payload) + payload
    }
    fun decode(bytes: ByteArray): WorkspaceRecord {
        require(bytes.size in 36..MAX_BYTES.toInt())
        val payload = bytes.copyOfRange(32, bytes.size)
        require(MessageDigest.isEqual(bytes.copyOfRange(0, 32), digest(payload)))
        return Reader(DataInputStream(ByteArrayInputStream(payload))).run {
            require(n() == 1)
            val tabs = list(256) { SavedTab(TabId(s()), location(), list(100_000, ::location), list(100_000) { SourceObject(location(), evidence()) }, overrides()) }
            val active = opt { TabId(s()) }; val visible = list(2) { TabId(s()) }
            val bookmarks = list(100_000) { Bookmark(s(), s(), location()) }
            val defaults = settings(); val presets = list(4096) { ViewPreset(s(), settings()) }
            require(input.available() == 0)
            WorkspaceRecord(tabs, active, visible, bookmarks, defaults, presets).also(::validate)
        }
    }
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private class Writer(val out: DataOutputStream) {
        fun n(v: Int) = out.writeInt(v)
        fun l(v: Long) = out.writeLong(v)
        fun b(v: Boolean) = out.writeBoolean(v)
        fun s(v: String) { require(v.length <= 131_072); n(v.length); v.forEach { out.writeChar(it.code) } }
        fun <T> opt(v: T?, w: (T) -> Unit) { b(v != null); if (v != null) w(v) }
        fun <T> list(v: Collection<T>, w: (T) -> Unit) { n(v.size); v.forEach(w) }
        fun instant(v: Instant) { l(v.epochSecond); n(v.nano) }
        fun <T> metadata(v: Metadata<T>, w: (T) -> Unit) { when (v) {
            is Metadata.Reported -> { n(0); w(v.value) }
            is Metadata.Synthetic -> { n(1); w(v.value); s(v.explanation) }
            is Metadata.Unknown -> { n(2); s(v.reason.name) }
        } }
        fun evidence(v: ObjectEvidence) { opt(v.objectToken, ::s); opt(v.revisionToken, ::s); metadata(v.sizeBytes, ::l); metadata(v.modified, ::instant) }
        fun location(v: Location) = locationAt(v, 0)
        fun locationAt(v: Location, depth: Int) { require(depth < 16); when (v) {
            is Location.Local -> { n(0); s(v.navigationPath.value) }
            is Location.Document -> { n(1); s(v.documentUri); s(v.grantUri) }
            is Location.Remote -> { n(2); val e = v.endpoint; s(e.id.value); s(e.protocol.name); s(e.host); n(e.port); opt(e.share, ::s); s(v.path.value) }
            is Location.Archive -> { n(3); locationAt(v.container, depth + 1); s(v.memberPath) }
        } }
        fun fields(v: Set<ListingField>) = list(v) { s(it.name) }
        fun sort(v: SortOrder) { s(v.field.name); s(v.direction.name) }
        fun settings(v: ViewSettings) { fields(v.fields); s(v.sizeFormat.name); s(v.timezone.name); s(v.timestampFormat.pattern); s(v.grouping.name); sort(v.sort); b(v.showHidden) }
        fun overrides(v: ViewOverrides) { opt(v.fields, ::fields); opt(v.sizeFormat) { s(it.name) }; opt(v.timezone) { s(it.name) }; opt(v.timestampFormat) { s(it.pattern) }; opt(v.grouping) { s(it.name) }; opt(v.sort, ::sort); opt(v.showHidden, ::b) }
    }
    private class Reader(val input: DataInputStream) {
        fun n() = input.readInt()
        fun l() = input.readLong()
        fun b() = input.readBoolean()
        fun s(): String { val count = n(); require(count in 0..131_072 && count <= input.available() / 2); return CharArray(count) { input.readChar() }.concatToString() }
        fun <T> opt(r: () -> T): T? = if (b()) r() else null
        fun <T> list(max: Int, r: () -> T): List<T> { val count = n(); require(count in 0..max); return List(count) { r() } }
        fun instant() = Instant.ofEpochSecond(l(), n().toLong())
        fun <T> metadata(r: () -> T): Metadata<T> = when (n()) {
            0 -> Metadata.Reported(r()); 1 -> Metadata.Synthetic(r(), s()); 2 -> Metadata.Unknown(UnknownReason.valueOf(s())); else -> error("Invalid workspace metadata")
        }
        fun evidence() = ObjectEvidence(opt(::s), opt(::s), metadata(::l), metadata(::instant))
        fun location(): Location = locationAt(0)
        fun locationAt(depth: Int): Location { require(depth < 16); return when (n()) {
            0 -> Location.Local(AbsolutePath(s())); 1 -> Location.Document(s(), s())
            2 -> Location.Remote(RemoteEndpoint(EndpointId(s()), RemoteProtocol.valueOf(s()), s(), n(), opt(::s)), AbsolutePath(s()))
            3 -> Location.Archive(locationAt(depth + 1), s()); else -> error("Invalid workspace location")
        } }
        fun fields(): Set<ListingField> = list(ListingField.entries.size) { ListingField.valueOf(s()) }.also { require(it.distinct().size == it.size) }.toSet()
        fun sort() = SortOrder(ListingField.valueOf(s()), SortDirection.valueOf(s()))
        fun format(): StrftimeFormat = (StrftimeFormat.parse(s()) as? Outcome.Success)?.value ?: error("Invalid workspace format")
        fun settings() = ViewSettings(fields(), SizeFormat.valueOf(s()), TimezoneSetting.valueOf(s()), format(), Grouping.valueOf(s()), sort(), b())
        fun overrides() = ViewOverrides(opt(::fields), opt { SizeFormat.valueOf(s()) }, opt { TimezoneSetting.valueOf(s()) }, opt(::format), opt { Grouping.valueOf(s()) }, opt(::sort), opt(::b))
    }
}
