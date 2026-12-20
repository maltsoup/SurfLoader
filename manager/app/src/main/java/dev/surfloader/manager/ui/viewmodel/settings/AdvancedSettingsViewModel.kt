package dev.surfloader.manager.ui.viewmodel.settings

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.InstallMethod
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.domain.manager.UpdateCheckerDuration
import dev.surfloader.manager.installer.shizuku.ShizukuPermissions
import dev.surfloader.manager.updatechecker.worker.UpdateWorker
import dev.surfloader.manager.updater.StockCache
import dev.surfloader.manager.utils.showToast
import kotlinx.coroutines.launch
import java.io.File

class AdvancedSettingsViewModel(
    private val context: Context,
    private val prefs: PreferenceManager,
) : ScreenModel {

    fun clearCache() {
        StockCache.clear(context, prefs)
        File(context.cacheDir, "installer").deleteRecursively()
        context.showToast(R.string.msg_cleared_cache)
    }

    fun updateCheckerDuration(updateCheckerDuration: UpdateCheckerDuration) {
        val wm = WorkManager.getInstance(context)
        when (updateCheckerDuration) {
            UpdateCheckerDuration.DISABLED -> wm.cancelUniqueWork("dev.surfloader.manager.UPDATE_CHECK")
            else -> wm.enqueueUniquePeriodicWork(
                "dev.surfloader.manager.UPDATE_CHECK",
                ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE,
                PeriodicWorkRequestBuilder<UpdateWorker>(
                    updateCheckerDuration.time,
                    updateCheckerDuration.unit
                ).build()
            )
        }
    }

    fun setInstallMethod(method: InstallMethod) {
        when (method) {
            InstallMethod.SHIZUKU -> screenModelScope.launch {
                if (ShizukuPermissions.waitShizukuPermissions()) {
                    prefs.installMethod = InstallMethod.SHIZUKU
                } else {
                    context.showToast(R.string.msg_shizuku_denied)
                }
            }

            else -> prefs.installMethod = method
        }
    }

}
