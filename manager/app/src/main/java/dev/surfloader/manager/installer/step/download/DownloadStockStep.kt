package dev.surfloader.manager.installer.step.download

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.installer.step.CachedStep
import dev.surfloader.manager.installer.step.Step
import dev.surfloader.manager.installer.step.StepGroup
import dev.surfloader.manager.installer.step.StepRunner
import dev.surfloader.manager.updater.StockApkSource
import dev.surfloader.manager.updater.StockApkValidator
import dev.surfloader.manager.updater.StockCache
import dev.surfloader.manager.utils.SubwayVersion
import dev.surfloader.manager.utils.mainThread
import dev.surfloader.manager.utils.showToast
import org.koin.core.component.inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import java.io.File
import java.io.IOException

/**
 * Ensures the stock APK cache contains the latest Subway Surfers build.
 * Reuses the cached copy (marked "Cached" in the installer UI) when its
 * manifest version matches APKPure's advertised version, or when the metadata
 * lookup failed; otherwise downloads it atomically and validates it.
 */
@Stable
class DownloadStockStep : Step(), CachedStep {

    private val preferences: PreferenceManager by inject()
    private val context: Context by inject()

    override val group = StepGroup.DL
    override val nameRes = R.string.step_download_stock

    override var cached by mutableStateOf(false)
        private set

    override suspend fun run(runner: StepRunner) {
        val latest = runner.latest
        val cachedInfo = StockCache.readCached(context, preferences)
        val cachedMatches = cachedInfo != null &&
            (latest?.versionName == null || SubwayVersion.namesEqual(latest.versionName, cachedInfo.versionName))

        if (cachedMatches) {
            cached = true
            runner.stockInfo = cachedInfo
            runner.logger.i("Using cached stock Subway Surfers ${cachedInfo!!.versionName} (${cachedInfo.versionCode})")
            return
        }

        if (cachedInfo != null) {
            runner.logger.i(
                "Cached stock ${cachedInfo.versionName} differs from latest ${latest?.versionName}; downloading latest"
            )
        }

        if (latest == null || latest.finalUrl == null) {
            throw Error(
                "Could not check the latest Subway Surfers version and no valid stock APK is cached. " +
                    "Connect to the internet and try again."
            )
        }

        val label = latest.versionName ?: "latest"
        runner.logger.i("Downloading Subway Surfers $label from ${latest.finalUrl}")
        val tmp = File(runner.stockFile.parentFile, "stock.apk.tmp")
        tmp.delete()

        val job = currentCoroutineContext()[Job]
        try {
            try {
                StockApkSource().download(tmp) { read, total ->
                    if (job?.isActive == false) {
                        throw CancellationException("Download cancelled")
                    }
                    progress = if (total > 0) {
                        (read.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                    } else {
                        null
                    }
                }
            } catch (t: IOException) {
                runner.logger.e("Download failed: ${t.message ?: "network error"}")
                mainThread {
                    context.showToast(R.string.msg_download_failed)
                    runner.downloadErrored = true
                }
                throw Error("Download failed: ${t.message}")
            }

            runner.logger.i("Validating downloaded stock APK")
            val info = StockApkValidator.validate(tmp)
            if (latest.versionName != null && !SubwayVersion.namesEqual(latest.versionName, info.versionName)) {
                runner.logger.i(
                    "Notice: APKPure advertised ${latest.versionName}, APK manifest reports ${info.versionName}"
                )
            }
            StockCache.replace(context, tmp, info, "APKPure", preferences)
            runner.stockInfo = info
            runner.logger.i("Cached stock Subway Surfers ${info.versionName} (${info.versionCode})")
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }
}
