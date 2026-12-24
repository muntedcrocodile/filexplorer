// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.sftp.FileAttributes

/** Single SFTP requests. Each throws what sshj throws, so a refusal and a lost reply stay distinct. */
internal interface SftpRequests {
    /** Null only when the server says nothing has this name. */
    fun lstat(path: String): FileAttributes?
    /** OPEN with CREAT and EXCL, then close. */
    fun create(path: String)
    /** Standard RENAME, never the overwriting POSIX extension. */
    fun rename(from: String, to: String)
    /** hardlink@openssh.com. */
    fun link(existing: String, path: String)
    fun remove(path: String)
}

/** Gives files their names on one SFTP connection without replacing what already has the name. */
internal class SftpNames(private val server: SftpRequests, private val linksOffered: Boolean) {
    /** Whether the server itself guaranteed that the last published name was free. */
    var guaranteed = true
        private set

    /** Fails before anything is written if a new name such as [path] cannot be claimed safely. */
    fun requireSafe(path: String) {}

    /** Installs a job-owned file under a public name. */
    fun publish(from: String, to: String) = rename(from, to)

    /** Moves the user's file to a private random name. */
    fun setAside(from: String, to: String) = rename(from, to)

    fun rename(from: String, to: String) =
        sftpRenameExclusive(to, { server.lstat(to) != null }) { server.rename(from, to) }
}
