package it.mato.livebus

import kotlinx.coroutines.Job
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Handles checking for and installing APK releases and downloadable timetable updates. */
internal class AppUpdateController(
    private val activity: AppCompatActivity,
    private val snackbar: (CharSequence, Int) -> Snackbar,
    private val showLingering: (() -> Snackbar) -> (() -> Unit),
    /** Whether nothing is open that rebuilding the screen would disturb. */
    private val isIdle: () -> Boolean
) {
    private val appUpdates by lazy { AppUpdates(activity) }
    private val dataUpdates by lazy { DataUpdates(activity) }
    private var updateCheck: Job? = null
    private var download: Job? = null

    /**
     * Now and then, looks for a newer release and offers it; [asked] looks right away and says when
     * there is none. Debug builds are never released, so they only look when asked.
     */
    fun checkForUpdate(asked: Boolean = false) {
        if (!asked && (BuildConfig.DEBUG || !appUpdates.dueForCheck())) return
        if (updateCheck?.isActive == true) return
        updateCheck = activity.lifecycleScope.launch {
            val release = try {
                appUpdates.newerRelease(BuildConfig.VERSION_NAME)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(MainActivity.TAG, "Update check failed", error)
                if (asked) snackbar(activity.getText(R.string.update_check_failed), Snackbar.LENGTH_LONG).show()
                return@launch
            }
            when {
                release != null -> showLingering {
                    snackbar(activity.getString(R.string.update_available, release.version), Snackbar.LENGTH_INDEFINITE)
                        .setAction(R.string.update_action) { downloadUpdate(release) }
                }
                asked -> snackbar(
                    activity.getString(R.string.update_up_to_date, BuildConfig.VERSION_NAME), Snackbar.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Now and then, fetches newer bus, train and metro timetables published for the app; [asked] fetches
     * right away and says when there is nothing new. With the map at rest the new ones are taken up at
     * once; otherwise that waits for the rider to tap Reload, since it rebuilds the screen. [stale] looks
     * whatever the hour, for live buses that no longer fit the timetable, and [onNothing] hears when that
     * brought nothing newer. It does not when the look itself failed: nothing is known then.
     */
    fun checkForData(asked: Boolean = false, stale: Boolean = false, onNothing: () -> Unit = {}) {
        if (!asked && (BuildConfig.DEBUG || (!stale && !dataUpdates.dueForCheck()))) {
            onNothing()
            return
        }
        activity.lifecycleScope.launch {
            val updated = try {
                dataUpdates.update()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(MainActivity.TAG, "Timetable check failed", error)
                if (asked) snackbar(activity.getText(R.string.data_check_failed), Snackbar.LENGTH_LONG).show()
                return@launch
            }
            when {
                updated.isNotEmpty() && !asked && isIdle() -> reloadTimetables(asked = false)
                updated.isNotEmpty() -> offerReload()
                asked -> snackbar(activity.getText(R.string.data_up_to_date), Snackbar.LENGTH_LONG).show()
                else -> onNothing()
            }
        }
    }

    private fun offerReload() = showLingering {
        snackbar(activity.getText(R.string.data_updated), Snackbar.LENGTH_INDEFINITE)
            .setAction(R.string.data_reload) { reloadTimetables(asked = true) }
    }

    /** Which timetables are in use: the ones built into the app, or downloaded ones and when they were built. */
    fun timetablesSummary(): String {
        val names = DataUpdates.FILES.map { it.name }
        val built = dataUpdates.generated()
        if (built == null || !DataFiles.usingDownloads(activity, names)) {
            return activity.getString(R.string.timetables_built_in)
        }
        val date = try {
            Instant.parse(built).atZone(ZoneId.of("Europe/Rome")).toLocalDate()
                .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
        } catch (_: DateTimeException) {
            return activity.getString(R.string.timetables_built_in)
        }
        return activity.getString(R.string.timetables_updated_on, date)
    }

    /** Back from allowing installs: carry on with the update the rider started. */
    fun resumePendingInstall() {
        if (activity.packageManager.canRequestPackageInstalls()) appUpdates.awaitingPermission?.let(::installUpdate)
    }

    /**
     * Reads the downloaded timetables in without stopping the app, then rebuilds the screen on them. That
     * takes seconds: unless the rider [asked] for it, one who has started something meanwhile is left to it.
     */
    private fun reloadTimetables(asked: Boolean) {
        activity.lifecycleScope.launch {
            try {
                withContext(Dispatchers.Default) { (activity.application as MatoApplication).reloadTimetables() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(MainActivity.TAG, "Timetable reload failed", error)
                snackbar(activity.getText(R.string.data_reload_failed), Snackbar.LENGTH_LONG).show()
                return@launch
            }
            if (download?.isActive == true || (!asked && !isIdle())) offerReload() else activity.recreate()
        }
    }

    private fun downloadUpdate(release: AppRelease) {
        if (download?.isActive == true) return
        var done = 0
        var progress: Snackbar? = null
        val finish = showLingering {
            snackbar(activity.getString(R.string.update_downloading, done), Snackbar.LENGTH_INDEFINITE)
                .also { progress = it }
        }
        download = activity.lifecycleScope.launch {
            try {
                val apk = appUpdates.download(release) { percent ->
                    done = percent
                    progress?.setText(activity.getString(R.string.update_downloading, percent))
                }
                finish()
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    installUpdate(apk)
                } else {
                    showLingering {
                        snackbar(activity.getString(R.string.update_available, release.version), Snackbar.LENGTH_INDEFINITE)
                            .setAction(R.string.update_action) { installUpdate(apk) }
                    }
                }
            } catch (cancelled: CancellationException) {
                finish()
                throw cancelled
            } catch (error: Exception) {
                Log.w(MainActivity.TAG, "Update download failed", error)
                finish()
                snackbar(activity.getText(R.string.update_failed), Snackbar.LENGTH_LONG)
                    .setAction(R.string.retry) { downloadUpdate(release) }.show()
            }
        }
    }

    /** Hands the APK to the system installer, first sending the rider to allow it if they never have. */
    private fun installUpdate(apk: File) {
        if (!activity.packageManager.canRequestPackageInstalls()) {
            appUpdates.awaitingPermission = apk
            snackbar(activity.getText(R.string.update_allow_install), Snackbar.LENGTH_LONG).show()
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")))
            } catch (error: Exception) {
                Log.w(MainActivity.TAG, "Could not open install permission settings", error)
                snackbar(activity.getText(R.string.update_failed), Snackbar.LENGTH_LONG).show()
            }
            return
        }
        appUpdates.awaitingPermission = null
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", apk)
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (error: Exception) {
            Log.w(MainActivity.TAG, "Could not launch package installer", error)
            snackbar(activity.getText(R.string.update_failed), Snackbar.LENGTH_LONG).show()
        }
    }
}
