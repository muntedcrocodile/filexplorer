// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location

/** Small helpers for writing into any backend through the FileSystem interface. */
internal object DestinationOps {
    /** The entry named [name] in [dir] (not following links), or null when there is none. */
    fun existing(fs: FileSystem, dir: Location, name: String): Entry? = try {
        fs.stat(fs.child(dir, name))
    } catch (e: FsException) {
        if (e.error == FsError.NOT_FOUND) null else throw e
    }

    /** "name (1).ext", "name (2).ext", ... — the first name not present in [dir]. */
    fun freeName(fs: FileSystem, dir: Location, name: String): String {
        val (base, ext) = splitExtension(name)
        for (i in 1..9999) {
            val candidate = "$base ($i)$ext"
            if (existing(fs, dir, candidate) == null) return candidate
        }
        throw FsException(FsError.EXISTS, "No free name for $name")
    }

    /** Splits "photos.tar.gz" into "photos" + ".tar.gz" and "notes.txt" into "notes" + ".txt"; dotfiles keep their name. */
    fun splitExtension(name: String): Pair<String, String> {
        ArchiveFormat.byName(name)?.let { val base = ArchiveFormat.baseName(name); return base to name.substring(base.length) }
        val dot = name.lastIndexOf('.')
        return if (dot <= 0 || dot == name.length - 1) name to "" else name.substring(0, dot) to name.substring(dot)
    }
}
