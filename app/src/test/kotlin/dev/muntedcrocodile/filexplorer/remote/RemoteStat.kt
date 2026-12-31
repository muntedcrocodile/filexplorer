// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType

/** What a session reports for a path on its own connection. */
typealias RemoteStat = Entry

fun RemoteStat(
    path: String, name: String, type: EntryType, size: Long? = null, modified: Long? = null, changed: Long? = null,
    mode: Int? = null, uid: Int? = null, gid: Int? = null, links: Long? = null, etag: String? = null, inode: Long? = null,
    smbWriteTime: Long? = null, smbChangeTime: Long? = null,
) = Entry(here(path), name, type, size, modified, mode, links, uid, gid, changed = changed, etag = etag, inode = inode,
    smbWriteTime = smbWriteTime, smbChangeTime = smbChangeTime)
