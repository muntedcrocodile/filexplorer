// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.Location
import java.nio.ByteBuffer
import java.security.MessageDigest

// Which item a question was about, and which version of the existing file it showed. Both are hashes of a fixed
// length, because names, addresses and server validators can be long. A restarted job uses a saved answer for the
// item of the question only if the file is still that version (ADR-0014).
data class ConflictSeen(val item: String, val version: String) {
    override fun toString() = "$item:$version"

    companion object {
        private val FORMAT = Regex("[0-9a-f]{32}:[0-9a-f]{32}")

        fun parse(value: Any?): ConflictSeen? = (value as? String)?.takeIf(FORMAT::matches)?.split(':')?.let { (item, version) -> ConflictSeen(item, version) }

        fun of(existing: Entry, incomingName: String, incoming: Entry?) =
            ConflictSeen(hash(listOf(incomingName) + place(incoming?.location)), hash(version(existing)))

        // What Entry.matches compares. A folder that changed inside is still the same one.
        private fun version(e: Entry): List<Any?> {
            // A volume can have another device number after each mount.
            val volume = try { FileSystems.of(e.location).volume(e.location) } catch (_: Exception) { null }
            val identity = place(e.location) + listOf(e.name, e.type.name, volume ?: e.device, e.inode)
            return if (e.type == EntryType.DIRECTORY) identity
                else identity + listOf(e.size, e.modified, e.changed, e.smbWriteTime, e.smbChangeTime, e.etag, e.linkTarget, e.mode)
        }

        // Not the label of a connection, which the user can change.
        private fun place(at: Location?): List<Any?> = when (at) {
            null -> listOf(null)
            is Location.Local -> listOf("local", at.path)
            is Location.Document -> listOf("doc", at.treeUri, at.documentId)
            is Location.Archive -> listOf("archive", at.path) + place(at.container)
            is Location.Remote -> listOf("remote", at.connectionId, at.path)
        }

        private fun hash(parts: List<Any?>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            for (part in parts) {
                val bytes = part?.toString()?.toByteArray()
                digest.update(ByteBuffer.allocate(4).putInt(bytes?.size ?: -1).array())
                if (bytes != null) digest.update(bytes)
            }
            return digest.digest().take(16).joinToString("") { "%02x".format(it) }
        }
    }
}
