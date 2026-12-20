package dev.surfloader.manager.installer.step.installing

import android.content.Context
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.InstallMethod
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.installer.Installer
import dev.surfloader.manager.installer.session.SessionInstaller
import dev.surfloader.manager.installer.shizuku.ShizukuInstaller
import dev.surfloader.manager.installer.shizuku.ShizukuPermissions
import dev.surfloader.manager.installer.step.Step
import dev.surfloader.manager.installer.step.StepGroup
import dev.surfloader.manager.installer.step.StepRunner
import dev.surfloader.manager.utils.isMiui
import dev.surfloader.manager.utils.showToast
import org.koin.core.component.inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Installs the patched companion APK with the user's preferred [Installer].
 *
 * @see SessionInstaller
 * @see ShizukuInstaller
 */
class InstallStep : Step() {

    private val preferences: PreferenceManager by inject()
    private val context: Context by inject()

    override val group = StepGroup.INSTALLING
    override val nameRes = R.string.step_installing

    override suspend fun run(runner: StepRunner) {
        val apk: File = runner.signedFile
        if (!apk.isFile) {
            throw Error("Missing patched APK from patching step; failure likely")
        }

        val installMethod = if (preferences.installMethod == InstallMethod.SHIZUKU && !ShizukuPermissions.waitShizukuPermissions()) {
            // Temporarily use DEFAULT if SHIZUKU permissions are not granted
            withContext(Dispatchers.Main) {
                context.applicationContext.showToast(R.string.msg_shizuku_denied)
            }
            InstallMethod.DEFAULT
        } else {
            preferences.installMethod
        }

        if (installMethod == InstallMethod.DEFAULT && !canRequestPackageInstalls()) {
            runner.logger.i("Install unknown apps permission is missing; waiting for the user to allow it")
            val deferred = withContext(Dispatchers.Main) {
                context.applicationContext.showToast(R.string.msg_allow_install_unknown_sources, short = false)
                runner.requestInstallPermission()
            }
            val granted = try {
                withTimeoutOrNull(5 * 60 * 1000L) { deferred.await() } ?: false
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    runner.clearPendingInstallPermission()
                }
            }
            if (!granted) {
                throw Error("Permission to install unknown apps was not granted.")
            }
            runner.logger.i("Install unknown apps permission granted; continuing installation")
        }

        runner.logger.i("Installing ${apk.name} (${apk.length() / (1024 * 1024)} MB) via $installMethod")
        val installer: Installer = when (installMethod) {
            InstallMethod.DEFAULT -> SessionInstaller(context)
            InstallMethod.SHIZUKU -> ShizukuInstaller(context)
        }

        installer.installApks(silent = !isMiui, apk)
    }

    private fun canRequestPackageInstalls(): Boolean =
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
}
