// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.muntedcrocodile.filexplorer.fs.DocumentFileSystem
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.LocalFileSystem
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.thumbs.ThumbnailStartup
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.Page
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class FileXplorerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        FileSystems.register(LocalFileSystem)
        FileSystems.register(DocumentFileSystem(contentResolver))
        Features.registerAll(this)
        JobManager.start(this)
        dev.muntedcrocodile.filexplorer.archive.Archives.removeUnusedCopies()
        ThumbnailStartup.start(this)
        registerActivityLifecycleCallbacks(JobNotificationPermission())
        dev.muntedcrocodile.filexplorer.jobs.JobNotifications.start(this)
        dev.muntedcrocodile.filexplorer.terminal.ShellWarmUp.start(this)
    }

    companion object {
        lateinit var instance: FileXplorerApp
            private set
    }
}

/** Register before STARTED, and check the shared permission gate when Jobs becomes visible. */
private class JobNotificationPermission : Application.ActivityLifecycleCallbacks {
    private var checked = false

    private fun guidance() = AppState.show("Notifications are off. Follow progress in Jobs or enable notifications in Android's settings.")

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        if (activity !is MainActivity) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val launcher = activity.activityResultRegistry.register(
            "file-job-notifications", activity, ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (!granted) guidance()
        }
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                snapshotFlow { AppState.page == Page.JOBS && AppState.overlays.isEmpty() }.collectLatest { visible ->
                    if (visible && !checked && activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                        NotificationPermission.request(activity, alreadyAsked = {
                            checked = true
                            guidance()
                        }) {
                            // Leave `checked` unset: a later visit lets the shared helper retry a failed flag save,
                            // while its dispatch guard suppresses a second prompt.
                            launcher.launch(permission)
                        }
                    }
                }
            }
        }
    }

    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
