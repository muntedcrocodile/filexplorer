package dev.muntedcrocodile.filexplorer.runtime

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.StorageAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Nonvisual platform access port. No permission/Activity/grant action happens at construction. */
class PlatformAccess(context: Context) {
    private val app = context.applicationContext
    private val access = StorageAccess(app)
    suspend fun allFilesPermissionDeclared(): Boolean = withContext(Dispatchers.IO) {
        app.packageManager.getPackageInfo(app.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(android.content.pm.PackageManager.GET_PERMISSIONS.toLong()))
            .requestedPermissions?.contains("android.permission.MANAGE_EXTERNAL_STORAGE") == true
    }
    suspend fun allFilesSignal(): Boolean = withContext(Dispatchers.IO) { access.hasAllFilesAccessSignal() }
    suspend fun persistedGrants(): List<StorageAccess.PersistedGrant> = withContext(Dispatchers.IO) { access.persistedGrants() }
    fun allFilesSettingsIntent(): Intent = access.allFilesSettings()
    fun treePickerIntent(initialExactUri: String? = null): Intent = access.treePicker(initialExactUri?.let(Uri::parse))
    /** Explicit later picker callback only, with its ACTUALLY returned flags/URI. */
    suspend fun acceptPickerResult(exactUri: String, actualReturnedFlags: Int): Outcome<Location.Document> = withContext(Dispatchers.IO) {
        access.persistPickerResult(Uri.parse(exactUri), actualReturnedFlags)
    }
    suspend fun revokeGrant(exactGrantUri: String): Outcome<Unit> = withContext(Dispatchers.IO) { access.release(exactGrantUri) }
}
