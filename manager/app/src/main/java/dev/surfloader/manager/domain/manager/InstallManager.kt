package dev.surfloader.manager.domain.manager

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.surfloader.manager.BuildConfig
import dev.surfloader.manager.installer.session.InstallService

/**
 * Tracks the installed patched companion package (default
 * `com.kiloo.subwaysurf.surfloader`). Forked from Revenge Manager.
 */
class InstallManager(
    private val context: Context,
    private val prefs: PreferenceManager,
) {

    var current by mutableStateOf<PackageInfo?>(null)

    init {
        getInstalled()
    }

    val targetPackage: String
        get() = prefs.packageName.ifBlank { BuildConfig.MODDED_APP_PACKAGE_NAME }

    fun getInstalled() {
        current = try {
            val pkg = prefs.packageName.ifBlank { BuildConfig.MODDED_APP_PACKAGE_NAME }
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    context.packageManager.getPackageInfo(
                        pkg,
                        PackageManager.PackageInfoFlags.of(0L)
                    )
                }

                else -> {
                    context.packageManager.getPackageInfo(pkg, 0)
                }
            }
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
    }

    fun uninstall() {
        current?.let {
            val callbackIntent = Intent(context, InstallService::class.java).apply {
                action = InstallService.ACTION_UNINSTALL
            }

            @SuppressLint("UnspecifiedImmutableFlag")
            val contentIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.getService(context, 0, callbackIntent, PendingIntent.FLAG_MUTABLE)
            } else {
                PendingIntent.getService(context, 0, callbackIntent, 0)
            }

            context.packageManager.packageInstaller.uninstall(
                it.packageName,
                contentIntent.intentSender
            )
        }
    }
}
