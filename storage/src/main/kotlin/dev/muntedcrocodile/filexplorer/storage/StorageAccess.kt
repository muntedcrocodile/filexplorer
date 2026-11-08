package dev.muntedcrocodile.filexplorer.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import dev.muntedcrocodile.filexplorer.core.*

/** Integration helpers only: Activity owns requesting access and explaining its scope. */
class StorageAccess(private val context: Context) {
    data class PersistedGrant(val exactUri: String, val read: Boolean, val write: Boolean)
    fun persistedGrants(): List<PersistedGrant> = context.contentResolver.persistedUriPermissions.map {
        PersistedGrant(it.uri.toString(), it.isReadPermission, it.isWritePermission)
    }
    fun treePicker(initial: Uri? = null): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
        initial?.let { putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
    }
    /** Use the flags actually returned by the picker, not the originally requested flags. */
    suspend fun persistPickerResult(uri: Uri, returnedFlags: Int): Outcome<Location.Document> = guarded {
        if (returnedFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0)
            unsupported("Provider did not offer a persistable grant")
        val access = returnedFlags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        if (access == 0) fail(FailureCode.INVALID_INPUT, "Picker returned no access grant")
        context.contentResolver.takePersistableUriPermission(uri, access)
        val document = if (DocumentsContract.isTreeUri(uri))
            DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) else uri
        Location.Document(document.toString(), uri.toString())
    }
    suspend fun release(exactGrantUri: String): Outcome<Unit> = guarded {
        val uri = Uri.parse(exactGrantUri)
        val grant = context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }
            ?: fail(FailureCode.REVOKED_GRANT, "Persisted grant is no longer present")
        val flags = (if (grant.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (grant.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        context.contentResolver.releasePersistableUriPermission(uri, flags)
    }
    /** This signal never establishes exhaustive visibility or bypasses Storage Scopes. */
    fun hasAllFilesAccessSignal(): Boolean = Environment.isExternalStorageManager()
    fun allFilesSettings(): Intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:${context.packageName}"))
}
