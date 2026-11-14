// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.fs.Location
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** What the original file looked like when editing started; used to spot changes made elsewhere. */
data class Baseline(val size: Long, val modified: Long?, val sha256: String) {
    fun toJson(): JSONObject = JSONObject().put("size", size).put("sha256", sha256).apply { modified?.let { put("modified", it) } }

    companion object {
        fun fromJson(o: JSONObject) = Baseline(o.getLong("size"), if (o.has("modified")) o.getLong("modified") else null, o.getString("sha256"))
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
)

/**
 * Drafts live in `filesDir/drafts` as `<key>.json` (metadata) plus `<key>.txt` (UTF-8 text).
 * Each file is written to a temporary sibling and renamed, text first, so a crash never leaves
 * metadata pointing at half-written text.
 */
class DraftStore(private val dir: File) {

    fun keyFor(location: Location): String = TextCodec.sha256(location.toJson().toString().toByteArray()).take(32)

    fun save(location: Location, baseline: Baseline?, encoding: TextEncoding, newline: NewlineStyle, text: String, now: Long = System.currentTimeMillis()): Draft {
        dir.mkdirs()
        val key = keyFor(location)
        val bytes = text.toByteArray(Charsets.UTF_8)
        writeAtomically(File(dir, "$key.txt"), bytes)
        val meta = JSONObject()
            .put("version", 1)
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
        writeAtomically(File(dir, "$key.json"), meta.toString().toByteArray(Charsets.UTF_8))
        return parse(key, meta)
    }

    fun find(location: Location): Draft? = read(keyFor(location))

    fun list(): List<Draft> = (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
        .mapNotNull { read(it.name.removeSuffix(".json")) }
        .sortedByDescending { it.savedAt }

    /** The draft's text, or null when it is missing or damaged. */
    fun text(draft: Draft): String? {
        val bytes = runCatching { File(dir, "${draft.key}.txt").readBytes() }.getOrNull() ?: return null
        val meta = runCatching { JSONObject(File(dir, "${draft.key}.json").readText()) }.getOrNull() ?: return null
        if (meta.optString("textSha256") != TextCodec.sha256(bytes)) return null
        return String(bytes, Charsets.UTF_8)
    }

    fun delete(location: Location) = delete(keyFor(location))

    fun delete(key: String) {
        File(dir, "$key.json").delete()
        File(dir, "$key.txt").delete()
    }

    private fun read(key: String): Draft? = runCatching {
        parse(key, JSONObject(File(dir, "$key.json").readText()))
    }.getOrNull()

    private fun parse(key: String, o: JSONObject) = Draft(
        key = key,
        location = Location.fromJson(o.getJSONObject("location")),
        fileName = o.getString("fileName"),
        address = o.getString("address"),
        baseline = o.optJSONObject("baseline")?.let { Baseline.fromJson(it) },
        encoding = TextEncoding(o.getString("charset"), o.optBoolean("bom")),
        newline = runCatching { NewlineStyle.valueOf(o.getString("newline")) }.getOrDefault(NewlineStyle.LF),
        savedAt = o.getLong("savedAt"),
        textLength = o.optInt("textLength"),
    )

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
        if (!tmp.renameTo(target)) { tmp.delete(); throw java.io.IOException("Could not store draft") }
    }

    companion object {
        fun of(context: android.content.Context) = DraftStore(File(context.filesDir, "drafts"))
    }
}
