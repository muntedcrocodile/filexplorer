// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb.SMB1NotSupportedException
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection as SmbConnection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Failure
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.THE_SERVER
import dev.muntedcrocodile.filexplorer.fs.validateName
import java.io.InputStream
import java.io.OutputStream
import java.util.EnumSet
import java.util.UUID
import java.util.concurrent.TimeUnit

/** SMB 3.x share access through smbj. Paths are share-relative ("/" = share root). */
class SmbSession private constructor(
    private val conn: Connection,
    private val client: SMBClient,
    private val sockets: RemoteSockets,
    private val connection: SmbConnection,
    private val session: Session,
    private val share: DiskShare,
) : ProtocolSession {

    companion object {
        private const val CHUNK = 1 shl 20

        fun open(conn: Connection, creds: RemoteCredentials): SmbSession {
            val sockets = RemoteSockets()
            val hook = RemoteCancellation.current?.onCancel(sockets::close)
            try { return creds.signIn(conn) { open(conn, it, sockets) } }
            catch (e: Throwable) { sockets.close(); throw e }
            finally { hook?.close() }
        }

        private fun open(conn: Connection, creds: RemoteCredentials, sockets: RemoteSockets): SmbSession {
            validateSmbName(conn.share)
            smbPath(conn.startPath)
            Ssh.ensureCrypto()
            val config = SmbConfig.builder()
                .withSecurityProvider(BCSecurityProvider())
                .withSocketFactory(sockets)
                .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)
                .withSigningRequired(conn.smbRequireSigning)
                .withEncryptData(true) // encrypt whenever the server supports it; "require" is enforced below
                .withTimeout(30, TimeUnit.SECONDS)
                .withSoTimeout(90, TimeUnit.SECONDS)
                .build()
            val client = SMBClient(config)
            val connection = try {
                client.connect(conn.host, conn.port)
            } catch (e: Exception) {
                runCatching { client.close() }
                throw connectError(conn, e)
            }
            try {
                if (conn.smbRequireEncryption && !connection.negotiatedProtocol.dialect.isSmb3x) {
                    throw FsException(FsError.UNSUPPORTED, "The server does not support encrypted SMB 3 connections")
                }
                var attempt = 0
                var authenticated: Session? = null
                while (authenticated == null) {
                    val pw = creds.password(conn, retry = attempt > 0)
                    try {
                        authenticated = connection.authenticate(AuthenticationContext(conn.username, pw.toCharArray(), conn.domain.ifBlank { null }))
                    } catch (e: SMBApiException) {
                        if (e.status == NtStatus.STATUS_ACCESS_DENIED) {
                            throw FsException(FsError.AUTH, "The server refused the sign-in for this account. It may require security settings this connection does not meet.", e)
                        }
                        if (e.status == NtStatus.STATUS_LOGON_FAILURE) {
                            RemoteCancellation.current?.check()
                            creds.rejected(conn, password = true)
                            if (++attempt >= 3) throw FsException(FsError.AUTH, "The server did not accept the user name or password.", e)
                        } else throw e
                    }
                }
                val session: Session = authenticated
                if (conn.smbRequireEncryption && !session.shouldEncryptData()) {
                    runCatching { session.close() }
                    throw FsException(FsError.UNSUPPORTED, "The server does not offer encryption, and this connection requires it.")
                }
                if (session.isGuest || session.isAnonymous) {
                    runCatching { session.close() }
                    throw FsException(FsError.AUTH, "The server signed you in as a guest instead of your account. Guest access is not used.")
                }
                creds.authenticated(conn)
                val share = try {
                    session.connectShare(conn.share)
                } catch (e: SMBApiException) {
                    if (e.status == NtStatus.STATUS_BAD_NETWORK_NAME) throw FsException(FsError.DISCONNECTED, "The share \"${conn.share}\" does not exist on ${conn.host}.", e)
                    throw e
                }
                if (share !is DiskShare) {
                    runCatching { share.close() }
                    throw FsException(FsError.UNSUPPORTED, "\"${conn.share}\" is not a file share.")
                }
                return SmbSession(conn, client, sockets, connection, session, share)
            } catch (e: Throwable) {
                runCatching { connection.close(true) }
                runCatching { client.close() }
                if (e is FsException) throw e
                if (e is SMBApiException) throw smbError("/", e, connected = false)
                throw Ssh.networkError(conn, e)
            }
        }

        /** A server without SMB 3 refuses the dialects smbj offers, or answers in SMB 1. */
        internal fun connectError(conn: Connection, e: Throwable): FsException {
            val tooOld = generateSequence(e) { it.cause }.take(16).any {
                it is SMB1NotSupportedException || (it is SMBApiException && it.status == NtStatus.STATUS_NOT_SUPPORTED &&
                    it.failedCommand == SMB2MessageCommandCode.SMB2_NEGOTIATE)
            }
            return if (tooOld) FsException(FsError.DISCONNECTED,
                "${conn.host} does not support a file sharing version FileXplorer can use (SMB 3 or newer).", e)
            else Ssh.networkError(conn, e)
        }

        fun smbError(path: String, e: Throwable, connected: Boolean = true): FsException {
            if (e is FsException) return e
            if (e !is SMBApiException) {
                if (Ssh.timedOut(e)) return FsException(Failure.TIMEOUT, path, e, THE_SERVER)
                return FsException(FsError.DISCONNECTED, "The connection to the file share was lost while working on $path.", e)
            }
            val failure = when (e.status) {
                NtStatus.STATUS_BAD_NETWORK_NAME -> null
                NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE ->
                    if (connected && e.failedCommand == SMB2MessageCommandCode.SMB2_CREATE) Failure.GONE else null
                NtStatus.STATUS_ACCESS_DENIED -> Failure.DENIED
                NtStatus.STATUS_OBJECT_NAME_COLLISION -> Failure.EXISTS
                NtStatus.STATUS_DIRECTORY_NOT_EMPTY -> Failure.NOT_EMPTY
                NtStatus.STATUS_NOT_A_DIRECTORY -> Failure.NOT_DIRECTORY
                NtStatus.STATUS_FILE_IS_A_DIRECTORY -> Failure.IS_DIRECTORY
                NtStatus.STATUS_LOGON_FAILURE -> Failure.SIGN_IN
                NtStatus.STATUS_SHARING_VIOLATION -> Failure.IN_USE
                NtStatus.STATUS_DISK_FULL -> Failure.FULL
                NtStatus.STATUS_NETWORK_SESSION_EXPIRED, NtStatus.STATUS_USER_SESSION_DELETED ->
                    return FsException(FsError.DISCONNECTED, "The server ended the session. Try again.", e)
                else -> Failure.REFUSED
            } ?: return FsException(FsError.DISCONNECTED, "The file share is unavailable. Check it on the server and try again.", e)
            return FsException(failure, path, e, THE_SERVER)
        }

        fun smbPath(path: String): String {
            val parts = path.split('/').filter { it.isNotEmpty() }
            parts.forEach(::validateSmbName)
            return parts.joinToString("\\")
        }
    }

    override val alive: Boolean get() = connection.isConnected && share.isConnected

    private inline fun <T> run(path: String, block: () -> T): T = try {
        block()
    } catch (e: FsException) {
        throw e
    } catch (e: Exception) {
        throw smbError(path, e, connected = alive)
    }

    override fun list(path: String): List<RemoteStat> = run(path) {
        // DiskShare.list would read the whole folder first, and may keep a copy for the session.
        val folder = share.openDirectory(smbPath(path),
            EnumSet.of(AccessMask.FILE_LIST_DIRECTORY, AccessMask.FILE_READ_ATTRIBUTES, AccessMask.FILE_READ_EA), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)
        try { smbListing(path, folder.iterator()) } finally { folder.closeSilently() }
    }

    override fun stat(path: String): RemoteStat = run(path) {
        val info = share.open(smbPath(path), EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT))
            .use { it.fileInformation }
        smbObservation(path, info)
    }

    private fun openFile(path: String, access: Set<AccessMask>, disposition: SMB2CreateDisposition): SmbFile =
        share.openFile(smbPath(path), access, null, SMB2ShareAccess.ALL, disposition,
            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT))

    private fun regularFile(path: String, writing: Boolean, create: Boolean, stage: RemoteStat? = null): Pair<SmbFile, Long> {
        val before = try { stat(path) } catch (e: FsException) {
            if (!create || e.error != FsError.NOT_FOUND) throw e
            null
        }
        if (before != null) requireSmbRegular(before.type)
        if (stage != null) before!!.requireStage(stage)
        val access = EnumSet.of(AccessMask.GENERIC_READ)
        if (writing) access.add(AccessMask.GENERIC_WRITE)
        val file = openFile(path, access, if (before == null) SMB2CreateDisposition.FILE_CREATE else SMB2CreateDisposition.FILE_OPEN)
        try {
            val info = file.fileInformation
            requireSmbRegular(smbType(info.basicInformation.fileAttributes, info.standardInformation.isDirectory))
            val size = info.standardInformation.endOfFile
            // The handle's observation carries the file index and raw FILETIMEs that stat reports.
            if (stage != null) requireSmbStage(path, info, stage)
            if (before != null && (before.size != size || before.modified != millis(info.basicInformation.lastWriteTime) ||
                    before.changed != millis(info.basicInformation.changeTime) ||
                    before.smbWriteTime != info.basicInformation.lastWriteTime?.windowsTimeStamp ||
                    before.smbChangeTime != info.basicInformation.changeTime?.windowsTimeStamp)) {
                throw FsException(FsError.IO, "SMB file changed during open")
            }
            if (writing && create && before != null) file.setLength(0)
            return file to size
        } catch (failure: Throwable) {
            runCatching { file.close() }.onFailure { failure.addSuppressed(it) }
            throw failure
        }
    }

    override fun openInput(path: String, offset: Long): InputStream = run(path) {
        val (f) = regularFile(path, writing = false, create = false)
        object : InputStream() {
            var pos = offset
            val one = ByteArray(1)
            override fun read(): Int = if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val n = try { f.read(b, pos, off, minOf(len, CHUNK)) } catch (e: Exception) { throw smbError(path, e) }
                if (n <= 0) return -1
                pos += n
                return n
            }
            override fun close() { runCatching { f.close() } }
        }
    }

    override fun openOutput(path: String, append: Boolean): OutputStream = run(path) {
        val (f, size) = regularFile(path, writing = true, create = !append)
        smbOutput(path, if (append) size else 0L, CHUNK, f::write, f::flush, f::close)
    }

    override fun openStage(expected: RemoteStat): OutputStream = run(expected.path) {
        val (file) = regularFile(expected.path, writing = true, create = false, stage = expected)
        smbOutput(expected.path, 0L, CHUNK, file::write, file::flush, file::close)
    }

    override fun mkdir(path: String) = run(path) {
        share.mkdir(smbPath(path))
    }

    override fun createFile(path: String) = run(path) {
        openFile(path, EnumSet.of(AccessMask.GENERIC_WRITE), SMB2CreateDisposition.FILE_CREATE).close()
    }

    override fun delete(path: String) = deleteObserved(path, null)

    internal fun deleteObserved(path: String, expected: Entry?) = run(path) {
        if (path == "/") throw FsException(FsError.INVALID, "The share's root folder cannot be deleted")
        deleteSmbEntry(
            open = { access, options ->
                val sharing = if (expected == null) SMB2ShareAccess.ALL else EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ)
                share.open(smbPath(path), access, null, sharing, SMB2CreateDisposition.FILE_OPEN, options)
            },
            type = { handle -> checkedSmbDeleteType(expected, smbObservation(path, handle.fileInformation)) },
            markDeleted = { it.deleteOnClose() },
        )
    }

    private fun renameEntry(from: String, to: String, replace: Boolean) {
        val destination = smbPath(to)
        val entry = share.open(smbPath(from), EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT))
        entry.use { it.rename(destination, replace) }
    }

    override fun validateComponent(name: String) = validateSmbName(name)

    override fun deleteBackup(path: String, expected: Entry) {
        deleteFileVersion(path, RemoteStat(path, expected.name, expected.type, size = expected.size,
            modified = expected.modified, changed = expected.changed, inode = expected.inode,
            smbWriteTime = expected.smbWriteTime, smbChangeTime = expected.smbChangeTime))
    }

    /**
     * SMB reports no validator, so [etag] adds nothing. The regular-file check still runs on
     * a handle that denies competing writers, renames and deletes until delete-on-close.
     */
    override fun deleteBackup(path: String, etag: String?) = deleteFileVersion(path, null)

    private fun deleteFileVersion(path: String, expected: RemoteStat?) = run(path) {
        deleteSmbBackup(path, expected,
            open = { access, sharing, options ->
                share.openFile(smbPath(path), access, null, sharing, SMB2CreateDisposition.FILE_OPEN, options)
            },
            stat = { smbObservation(path, it.fileInformation) },
            markDeleted = { it.deleteOnClose() },
        )
    }

    override fun rename(from: String, to: String) = run(from) {
        if (from == "/") throw FsException(FsError.INVALID, "The share's root folder cannot be renamed")
        renameEntry(from, to, replace = false)
    }

    override fun setModified(path: String, millis: Long): Boolean = run(path) {
        share.setFileInformation(smbPath(path), FileBasicInformation(
            FileBasicInformation.DONT_SET, FileBasicInformation.DONT_SET, FileTime.ofEpochMillis(millis), FileBasicInformation.DONT_SET, 0L,
        ))
        true
    }

    override fun replaceContents(path: String, write: (OutputStream) -> Unit): Boolean {
        val parent = RemotePaths.parent(path) ?: throw FsException(FsError.INVALID, "Cannot replace the root folder")
        val original = try { stat(path) } catch (e: FsException) {
            if (e.error != FsError.NOT_FOUND) throw e
            null
        }
        if (original != null) requireSmbRegular(original.type)
        val temp = RemotePaths.join(parent, ".fx-${UUID.randomUUID()}.tmp")
        createFile(temp)
        try {
            openOutput(temp, append = false).use(write)
            if (original != null && original != stat(path)) throw FsException(FsError.IO, "File changed during save")
        } catch (e: Throwable) {
            runCatching { deleteFileVersion(temp, stat(temp)) }.onFailure { e.addSuppressed(it) }
            throw e
        }
        run(path) { renameEntry(temp, path, replace = original != null) }
        return true
    }

    override fun capabilities() = smbCapabilities(connection.negotiatedProtocol.dialect.name.removePrefix("SMB_").replace('_', '.'))

    override fun abort() = sockets.close()

    override fun close() {
        runCatching { share.close() }
        runCatching { session.close() }
        runCatching { connection.close() }
        runCatching { client.close() }
        sockets.close()
    }
}

internal fun smbCapabilities(dialect: String) = Capabilities(
    write = true, rename = true, setModified = true, atomicReplace = true, nativeMove = true,
    emptyOnlyDelete = true, publishNoReplace = true, recoverableReplace = true,
    note = "Windows file share (SMB $dialect): no Unix permissions, ownership or links; no terminal",
)

internal fun smbType(attributes: Long, directory: Boolean): EntryType = when {
    // FILE_ATTRIBUTE_DEVICE (0x40) has no smbj enum value.
    attributes and (FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value or 0x40L) != 0L -> EntryType.OTHER
    directory || attributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L -> EntryType.DIRECTORY
    else -> EntryType.FILE
}

internal fun requireSmbRegular(type: EntryType) {
    if (type != EntryType.FILE) {
        throw FsException(if (type == EntryType.DIRECTORY) FsError.IS_DIRECTORY else FsError.UNSUPPORTED,
            "SMB requires a regular file")
    }
}

private val reservedDevice = Regex("""CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|CLOCK\$|(?:COM|LPT)[1-9¹²³]""", RegexOption.IGNORE_CASE)

/** A Windows separator, stream suffix or device alias is never a single disk filename. */
internal fun validateSmbName(name: String) {
    validateName(name)
    if (name.length > 255 || name.any { it.isISOControl() || it in "\\:\"<>|?*" } || name.last() in ". " ||
        reservedDevice.matches(name.substringBefore('.').trimEnd(' '))) {
        throw FsException(FsError.INVALID, "Invalid Windows file name: $name")
    }
}

private fun smbIndex(value: Long) = value.takeUnless { it == 0L || it == -1L }

private fun millis(t: FileTime?): Long? = t?.takeIf { it.windowsTimeStamp > 0 }?.toEpochMillis()

internal fun smbListing(path: String, found: Iterator<FileIdBothDirectoryInformation>): List<RemoteStat> {
    val collected = ListingCollector(path)
    for (info in found) {
        if (info.fileName == "." || info.fileName == "..") {
            collected.skip()
            continue
        }
        validateSmbName(info.fileName)
        val dir = info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
        collected.add(RemoteStat(
            path = RemotePaths.join(path, info.fileName), name = info.fileName,
            type = smbType(info.fileAttributes, dir), inode = smbIndex(info.fileId),
            size = if (dir) null else info.endOfFile,
            smbWriteTime = info.lastWriteTime?.windowsTimeStamp, smbChangeTime = info.changeTime?.windowsTimeStamp,
            modified = millis(info.lastWriteTime), accessed = millis(info.lastAccessTime), changed = millis(info.changeTime),
        ))
    }
    return collected.entries
}

/** What stat reports for an open handle, including the file index and raw FILETIMEs. */
internal fun smbObservation(path: String, info: FileAllInformation): RemoteStat {
    val dir = info.standardInformation.isDirectory
    return RemoteStat(
        path = path, name = if (path == "/") "/" else RemotePaths.name(path),
        type = smbType(info.basicInformation.fileAttributes, dir),
        inode = smbIndex(info.internalInformation.indexNumber),
        size = if (dir) null else info.standardInformation.endOfFile,
        smbWriteTime = info.basicInformation.lastWriteTime?.windowsTimeStamp,
        smbChangeTime = info.basicInformation.changeTime?.windowsTimeStamp,
        modified = millis(info.basicInformation.lastWriteTime), accessed = millis(info.basicInformation.lastAccessTime),
        changed = millis(info.basicInformation.changeTime), links = info.standardInformation.numberOfLinks,
    )
}

/** The opened stage handle must still be the empty stage recorded by [RemoteFileSystem.stageIdentity]. */
internal fun requireSmbStage(path: String, info: FileAllInformation, stage: RemoteStat) =
    smbObservation(path, info).requireStage(stage)

/** Compare the observation with the opened handle before setting delete disposition.
 * Access time can change from the job's own reads. */
internal fun checkedSmbDeleteType(expected: Entry?, actual: RemoteStat): EntryType {
    if (expected != null && (expected.inode == null || expected.inode != actual.inode ||
            expected.name != actual.name || expected.type != actual.type || expected.size != actual.size ||
            expected.smbWriteTime != actual.smbWriteTime || expected.smbChangeTime != actual.smbChangeTime ||
            expected.modified != actual.modified || expected.changed != actual.changed || expected.links != actual.links ||
            (actual.type == EntryType.FILE && (actual.size == null || actual.modified == null)))) {
        throw FsException(FsError.INVALID, "Cannot confirm the SMB version of ${expected.name}. Source kept.")
    }
    return actual.type
}

/**
 * Deny competing writes and renames from the final version check through delete-on-close.
 * A null [expected] skips only the version comparison, for callers that recorded no version.
 */
internal fun <T : AutoCloseable> deleteSmbBackup(
    path: String,
    expected: RemoteStat?,
    open: (Set<AccessMask>, Set<SMB2ShareAccess>, Set<SMB2CreateOptions>) -> T,
    stat: (T) -> RemoteStat,
    markDeleted: (T) -> Unit,
) {
    expected?.let { requireSmbRegular(it.type) }
    open(EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES),
        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
        EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)).use { handle ->
        val actual = stat(handle)
        requireSmbRegular(actual.type)
        if (expected != null && (expected.size == null || expected.modified == null || expected.size != actual.size ||
            expected.modified != actual.modified || expected.changed != actual.changed ||
            expected.inode != actual.inode ||
            // Compare raw FILETIME ticks when recorded. Milliseconds can hide a rewrite.
            (expected.smbWriteTime != null && expected.smbWriteTime != actual.smbWriteTime) ||
            (expected.smbChangeTime != null && expected.smbChangeTime != actual.smbChangeTime))) {
            throw FsException(FsError.IO, "SMB backup changed or could not be verified: $path")
        }
        markDeleted(handle)
    }
}

internal fun <T : AutoCloseable> deleteSmbEntry(
    open: (Set<AccessMask>, Set<SMB2CreateOptions>) -> T,
    type: (T) -> EntryType,
    markDeleted: (T) -> Unit,
) {
    open(EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES),
        EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)).use { handle ->
        when (type(handle)) {
            EntryType.FILE, EntryType.DIRECTORY -> markDeleted(handle)
            else -> throw FsException(FsError.UNSUPPORTED, "Cannot delete an SMB reparse point or device")
        }
    }
}

internal fun smbOutput(
    path: String, start: Long, chunk: Int,
    send: (ByteArray, Long, Int, Int) -> Long,
    flushRemote: () -> Unit,
    closeRemote: () -> Unit,
): OutputStream = object : OutputStream() {
    private var pos = start
    private val buffer = ByteArray(chunk)
    private var fill = 0
    private var closed = false
    private var failed = false

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (closed || failed) throw FsException(FsError.IO, "SMB output unavailable: $path")
        var offset = off
        var left = len
        while (left > 0) {
            val n = minOf(left, buffer.size - fill)
            System.arraycopy(b, offset, buffer, fill, n)
            fill += n
            offset += n
            left -= n
            if (fill == buffer.size) drain()
        }
    }

    private fun drain() {
        if (fill == 0) return
        if (failed) throw FsException(FsError.IO, "Unconfirmed SMB write: $path")
        try {
            val written = send(buffer, pos, 0, fill)
            if (written != fill.toLong()) throw FsException(FsError.IO, "Incomplete SMB write: $path")
            pos += written
            fill = 0
        } catch (e: Exception) {
            failed = true // Never resend an ambiguous write during close.
            throw SmbSession.smbError(path, e)
        }
    }

    private fun flushConfirmed() {
        if (failed) throw FsException(FsError.IO, "Unconfirmed SMB write: $path")
        drain()
        try {
            flushRemote()
        } catch (e: Exception) {
            failed = true
            throw SmbSession.smbError(path, e)
        }
    }

    override fun flush() {
        if (closed) throw FsException(FsError.IO, "SMB output closed: $path")
        flushConfirmed()
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            AutoCloseable { closeRemote() }.use { flushConfirmed() }
        } catch (e: Exception) {
            throw SmbSession.smbError(path, e)
        }
    }
}
