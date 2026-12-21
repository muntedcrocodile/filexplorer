// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/** What the original file looked like when editing started; used to spot changes made elsewhere. */
data class Baseline(val size: Long, val modified: Long?, val sha256: String, val entry: Entry? = null) {
    fun toJson(): JSONObject = JSONObject().put("size", size).put("sha256", sha256).apply {
        modified?.let { put("modified", it) }
        entry?.let { e ->
            put("entry", JSONObject().put("location", e.location.toJson()).put("name", e.name)
                .put("type", e.type.name).put("size", e.size).put("modified", e.modified)
                .put("mode", e.mode).put("links", e.links).put("uid", e.uid).put("gid", e.gid)
                .put("link", e.linkTarget).put("inode", e.inode).put("device", e.device)
                .put("changed", e.changed).put("etag", e.etag))
        }
    }

    companion object {
        private fun JSONObject.long(key: String) = if (has(key)) getLong(key) else null

        fun fromJson(o: JSONObject): Baseline {
            val entry = o.optJSONObject("entry")?.run {
                Entry(Location.fromJson(getJSONObject("location")), getString("name"), EntryType.valueOf(getString("type")),
                    size = long("size"), modified = long("modified"), mode = long("mode")?.toInt(),
                    links = long("links"), uid = long("uid")?.toInt(), gid = long("gid")?.toInt(),
                    linkTarget = if (has("link")) getString("link") else null,
                    inode = long("inode"), device = long("device"), changed = long("changed"),
                    etag = if (has("etag")) getString("etag") else null)
            }
            return Baseline(o.getLong("size"), o.long("modified"), o.getString("sha256"), entry)
        }
    }
}

/** Unsaved editor text kept outside the original file so it survives crashes and closed apps. */
data class Draft(
    val key: String,
    val location: Location,
    val fileName: String,
    val address: String,
    /** The original file as it was when editing started; null for a file that did not exist. */
    val baseline: Baseline?,
    val encoding: TextEncoding,
    /** Line ending used for new lines. */
    val newline: NewlineStyle,
    val savedAt: Long,
    val textLength: Int,
    val textSha256: String,
    val generation: String? = null,
)

/** A length-prefixed JSON header and UTF-8 payload share one atomic publication.
 * The old sidecar is only consulted for legacy, unframed UTF-8 drafts. */
class DraftStore(
    private val dir: File,
    private val publish: (File, File) -> Boolean = File::renameTo,
) {
    fun keyFor(location: Location): String = TextCodec.sha256(location.toJson().toString().toByteArray()).take(32)

    fun save(location: Location, baseline: Baseline?, encoding: TextEncoding, newline: NewlineStyle, text: String, now: Long = System.currentTimeMillis()): Draft {
        establishRecoveryDirectory(dir)
        val key = keyFor(location)
        val bytes = when (val encoded = TextCodec.encode(text, TextEncoding.UTF8)) {
            is EncodeResult.Ok -> encoded.bytes
            is EncodeResult.Unrepresentable -> throw IOException("Invalid Unicode in draft")
        }
        val meta = JSONObject()
            .put("version", 2)
            .put("generation", UUID.randomUUID().toString())
            .put("location", location.toJson())
            .put("fileName", location.name)
            .put("address", location.display)
            .put("charset", encoding.charset)
            .put("bom", encoding.bom)
            .put("newline", newline.name)
            .put("savedAt", now)
            .put("textLength", text.length)
            .put("textSha256", TextCodec.sha256(bytes))
        baseline?.let { meta.put("baseline", it.toJson()) }
        val header = meta.toString().toByteArray()
        if (header.size > MAX_HEADER) throw IOException("Draft metadata too large")
        val tmp = File.createTempFile(key, ".tmp", dir)
        try {
            FileOutputStream(tmp).use { file ->
                val out = DataOutputStream(file)
                out.writeInt(MAGIC)
                out.writeInt(header.size)
                out.write(header)
                out.write(bytes)
                file.fd.sync()
            }
            synchronized(publicationLock) {
                if (!publish(tmp, File(dir, "$key.txt"))) throw IOException("Could not store draft")
                File(dir, "$key.json").delete()
                syncRecoveryDirectory(dir)
            }
        } finally {
            tmp.delete()
        }
        return parse(key, meta)
    }

    fun find(location: Location): Draft? = read(keyFor(location)) { draft, _ -> draft }

    fun list(): List<Draft> = (dir.listFiles { f -> f.name.endsWith(".txt") } ?: emptyArray())
        .mapNotNull { read(it.nameWithoutExtension) { draft, _ -> draft } }
        .sortedByDescending { it.savedAt }

    fun text(draft: Draft): String? = read(draft.key) { current, input ->
        if (current == draft) verifiedText(current, input) else null
    }

    /** Metadata and payload are read from one open generation, even across concurrent renames. */
    fun recover(key: String): Opened.Text? = read(key) { draft, input ->
        val text = verifiedText(draft, input) ?: return@read null
        Opened.Text(draft.location, text, draft.encoding, TextCodec.newlines(text),
            draft.baseline ?: Baseline(-1, null, ""), recovered = true, draftNewline = draft.newline)
    }

    private fun verifiedText(draft: Draft, input: DataInputStream): String? {
        val budget = EditBudget()
        if (draft.textLength !in 0..budget.maxChars) return null
        val bytes = Documents.readUpTo(input, 3L * draft.textLength + 1)
        if (bytes.size > 3L * draft.textLength) return null
        if (TextCodec.sha256(bytes) != draft.textSha256) return null
        return String(bytes, Charsets.UTF_8).takeIf { it.length == draft.textLength && budget.permits(it) }
    }

    fun delete(location: Location) = delete(keyFor(location))

    fun delete(key: String) = synchronized(publicationLock) {
        require(KEY.matches(key))
        File(dir, "$key.json").delete()
        File(dir, "$key.txt").delete()
        Unit
    }

    /** Check and unlink under the same lock used by every store publishing a generation. */
    internal fun retire(location: Location, generation: String) = synchronized(publicationLock) {
        val file = File(dir, "${keyFor(location)}.txt")
        if (!file.exists()) return@synchronized
        val current = find(location) ?: throw IOException("Could not identify the saved draft")
        if (current.generation == generation) {
            if (!file.delete()) throw IOException("Could not retire the saved draft")
            syncRecoveryDirectory(dir)
        }
    }

    internal fun discardIfCurrent(location: Location, confirmed: Draft?) = synchronized(publicationLock) {
        if (find(location) != confirmed) throw IOException("The draft changed. Reopen unsaved changes.")
        if (confirmed != null) {
            delete(confirmed.key)
            if (File(dir, "${confirmed.key}.txt").exists()) throw IOException("Could not discard the draft")
        }
    }

    /** A newer generation published while saving (by autosave) only replaces
     * the draft when it holds the same content. */
    class Changed : IOException("The recovery draft changed while saving. Save again.")

    /** Returns the verified generation now holding [draft]'s content. */
    internal fun requirePersisted(draft: Draft): Draft {
        if (draft.generation == null) throw IOException("Missing draft generation")
        return withRecord(draft.key) { current, input ->
            if (current.generation == null) throw IOException("Missing draft generation")
            if (current != draft && current.copy(generation = draft.generation, savedAt = draft.savedAt) != draft) throw Changed()
            val (_, hash) = TextCodec.sha256(input)
            if (hash != current.textSha256) throw IOException("Draft checksum mismatch")
            current
        }
    }

    /** Verify before creating the output. Seek the same descriptor back to the payload,
     * so publication of another generation cannot swap in unchecked bytes between passes. */
    internal fun exportSibling(draft: Draft, fs: FileSystem, parent: Location, name: String): Location =
        verifiedPayload(draft) { input, size ->
            fs.publishCopy(parent, name, size, draft.textSha256) { input.copyTo(it, 64 * 1024) }
        }

    private fun <T> verifiedPayload(draft: Draft, action: (FileInputStream, Long) -> T): T =
        withRecord(draft.key) { current, input ->
            if (current != draft) throw IOException("Draft changed. Reopen the recovery list.")
            val start = input.channel.position()
            val (size, hash) = TextCodec.sha256(input)
            if (hash != draft.textSha256) throw IOException("Draft checksum mismatch")
            input.channel.position(start)
            action(input, size)
        }

    private fun <T> read(key: String, block: (Draft, DataInputStream) -> T): T? = try {
        withRecord(key) { draft, stream -> block(draft, DataInputStream(stream)) }
    } catch (_: Exception) { null }

    private fun <T> withRecord(key: String, block: (Draft, FileInputStream) -> T): T {
        require(KEY.matches(key))
        return File(dir, "$key.txt").inputStream().use { stream ->
            val input = DataInputStream(stream)
            val framed = input.read() == 0xff
            stream.channel.position(0)
            val header = if (framed) {
                require(input.readInt() == MAGIC)
                val size = input.readInt()
                require(size in 1..MAX_HEADER)
                String(ByteArray(size).also(input::readFully), Charsets.UTF_8)
            } else {
                File(dir, "$key.json").readText()
            }
            val draft = parse(key, JSONObject(header))
            require(keyFor(draft.location) == key)
            block(draft, stream)
        }
    }

    private fun parse(key: String, o: JSONObject) = Draft(
        key = key,
        location = Location.fromJson(o.getJSONObject("location")),
        fileName = o.getString("fileName"),
        address = o.getString("address"),
        baseline = o.optJSONObject("baseline")?.let { Baseline.fromJson(it) },
        encoding = TextEncoding(o.getString("charset"), o.optBoolean("bom")),
        newline = runCatching { NewlineStyle.valueOf(o.getString("newline")) }.getOrDefault(NewlineStyle.LF),
        savedAt = o.getLong("savedAt"),
        textLength = o.getInt("textLength"),
        textSha256 = o.getString("textSha256"),
        generation = o.optString("generation").takeIf { it.isNotBlank() },
    )

    companion object {
        private val publicationLock = Any()
        private const val MAGIC = -0x00adb9be // Leading FF is never valid legacy UTF-8.
        private const val MAX_HEADER = 1024 * 1024
        private val KEY = Regex("[a-f0-9]{32}")
        fun of(context: android.content.Context) = DraftStore(File(context.filesDir, "drafts"))
    }
}
