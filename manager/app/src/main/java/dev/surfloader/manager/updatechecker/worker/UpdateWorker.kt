package dev.surfloader.manager.updatechecker.worker

import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dev.surfloader.manager.domain.manager.InstallManager
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.updatechecker.receiver.UpdateBroadcastReceiver
import dev.surfloader.manager.updater.StockApkSource
import dev.surfloader.manager.utils.Intents
import dev.surfloader.manager.utils.SubwayVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/**
 * Periodically checks APKPure for a newer stock Subway Surfers version than
 * the installed patched companion app and posts a notification.
 */
class UpdateWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params), KoinComponent {

    val prefs: PreferenceManager by inject()
    val installManager: InstallManager by inject()

    override suspend fun doWork(): Result {
        installManager.getInstalled()
        val current = SubwayVersion.fromPackageInfo(installManager.current)
            ?: return Result.success()

        return try {
            val latest = withContext(Dispatchers.IO) {
                StockApkSource().resolveLatest()
            }
            val latestVersion = latest.versionName
                ?: return Result.success()

            if (SubwayVersion.compareNames(latestVersion, current.name) <= 0) {
                return Result.success()
            }

            prefs.stockVersionName = latestVersion
            context.sendBroadcast(
                Intent(context, UpdateBroadcastReceiver::class.java).apply {
                    putExtra(Intents.Extras.VERSION, latestVersion)
                }
            )
            Result.success()
        } catch (t: Throwable) {
            Result.retry()
        }
    }

}
