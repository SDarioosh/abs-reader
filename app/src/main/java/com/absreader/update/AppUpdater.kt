package com.absreader.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.absreader.BuildConfig
import com.absreader.data.prefs.SettingsRepository
import com.absreader.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val update: AvailableUpdate) : UpdateState
    /** Android needs the user to let this app install apps before it can update itself. */
    data class NeedsPermission(val update: AvailableUpdate) : UpdateState
    data class Downloading(val update: AvailableUpdate, val read: Long, val total: Long) : UpdateState
    /** Handed to Android's installer, which may ask the user to confirm. */
    data class Installing(val update: AvailableUpdate) : UpdateState
    data class Failed(val message: String, val update: AvailableUpdate? = null) : UpdateState
}

/**
 * Checks GitHub releases for a newer version and installs it with Android's package installer.
 * Android always verifies that the new APK is signed with the same key as the installed app.
 */
@Singleton
class AppUpdater @Inject constructor(
    @ApplicationContext private val context: Context,
    http: HttpClient,
    private val settings: SettingsRepository,
    @ApplicationScope private val scope: CoroutineScope,
) {
    private val checker = UpdateChecker(http, BuildConfig.UPDATE_REPO, BuildConfig.VERSION_NAME, BuildConfig.FLAVOR)

    /** False in builds without an update repository (forks can set UPDATE_REPO). */
    val supported: Boolean = BuildConfig.UPDATE_REPO.isNotBlank()

    /** Debug builds have their own package name: an update installs the release app beside them. */
    val isDebugBuild: Boolean = BuildConfig.DEBUG

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _dialogVisible = MutableStateFlow(false)
    /** Whether the update dialog should show; set by a check that finds a release, or by the user. */
    val dialogVisible: StateFlow<Boolean> = _dialogVisible.asStateFlow()

    private var job: Job? = null

    /** At app start: check at most twice a day, in release builds, unless turned off. */
    fun checkInBackground() {
        if (!supported) return
        scope.launch(Dispatchers.IO) {
            // An APK left from an update that has since been installed (or abandoned).
            File(context.cacheDir, "updates").deleteRecursively()
            if (isDebugBuild) return@launch
            if (!settings.autoCheckUpdates.first()) return@launch
            val last = settings.lastUpdateCheck.first()
            if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return@launch
            val update = runCheck() ?: return@launch
            if (settings.skippedUpdateVersion.first() != update.version) _dialogVisible.value = true
        }
    }

    /** From Settings: always checks, and shows the result. */
    fun checkNow() {
        if (!supported || job?.isActive == true) return
        job = scope.launch { if (runCheck() != null) _dialogVisible.value = true }
    }

    private suspend fun runCheck(): AvailableUpdate? {
        val current = _state.value
        if (current is UpdateState.Downloading || current is UpdateState.Installing) return null
        _state.value = UpdateState.Checking
        return try {
            val update = checker.check()
            settings.setLastUpdateCheck(System.currentTimeMillis())
            _state.value = update?.let { UpdateState.Available(it) } ?: UpdateState.UpToDate
            update
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(e.message ?: "Couldn't check for updates.")
            null
        }
    }

    fun showDialog() {
        _dialogVisible.value = true
    }

    fun dismissDialog() {
        _dialogVisible.value = false
    }

    fun skip(update: AvailableUpdate) {
        _dialogVisible.value = false
        scope.launch { settings.setSkippedUpdateVersion(update.version) }
    }

    /** Downloads and installs [update], or asks for the install permission first. */
    fun install(update: AvailableUpdate) {
        if (job?.isActive == true) return
        if (!context.packageManager.canRequestPackageInstalls()) {
            _state.value = UpdateState.NeedsPermission(update)
            return
        }
        job = scope.launch {
            try {
                val apk = File(context.cacheDir, "updates/abs-reader-${update.version}.apk")
                if (!apk.exists()) {
                    // Only one APK is kept; drop older ones.
                    apk.parentFile?.listFiles()?.forEach { it.delete() }
                    _state.value = UpdateState.Downloading(update, 0, update.apk.size)
                    checker.download(update.apk, apk) { read, total ->
                        _state.value = UpdateState.Downloading(update, read, total)
                    }
                }
                _state.value = UpdateState.Installing(update)
                withContext(Dispatchers.IO) { startInstall(apk) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = UpdateState.Failed(e.message ?: "The update failed.", update)
            }
        }
    }

    /** The system screen where the user lets this app install apps. */
    fun permissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    /** Called when the user comes back from the permission screen. */
    fun onPermissionResult() {
        val waiting = _state.value as? UpdateState.NeedsPermission ?: return
        if (context.packageManager.canRequestPackageInstalls()) install(waiting.update) else _state.value = UpdateState.Available(waiting.update)
    }

    private fun startInstall(apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(apk.length())
            // Once this app installed itself, later updates can skip the confirmation (Android 12+).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("abs-reader.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(context, UpdateInstallReceiver::class.java).setPackage(context.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
                val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pending.intentSender)
            }
        } catch (e: Exception) {
            installer.abandonSession(sessionId)
            throw UpdateException("Couldn't start the installer.", e)
        }
    }

    /** Status from Android's installer, via [UpdateInstallReceiver]. */
    internal fun onInstallStatus(status: Int, message: String?) {
        val update = (_state.value as? UpdateState.Installing)?.update
        _state.value = when (status) {
            PackageInstaller.STATUS_SUCCESS -> UpdateState.Idle // Only reached when a debug build installed the release app.
            PackageInstaller.STATUS_FAILURE_ABORTED -> update?.let { UpdateState.Available(it) } ?: UpdateState.Idle
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, PackageInstaller.STATUS_FAILURE_CONFLICT -> UpdateState.Failed(
                "Android refused the update because it's signed with a different key than this copy of the app. " +
                    "Uninstall this copy, then install the release from GitHub.",
                update,
            )
            PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateState.Failed("Not enough storage to install the update.", update)
            else -> UpdateState.Failed(message?.takeIf { it.isNotBlank() } ?: "The update couldn't be installed.", update)
        }
        if (status == PackageInstaller.STATUS_SUCCESS) {
            _dialogVisible.value = false
            File(context.cacheDir, "updates").deleteRecursively()
        }
    }

    private companion object {
        const val CHECK_INTERVAL_MS = 12 * 60 * 60 * 1000L
    }
}
