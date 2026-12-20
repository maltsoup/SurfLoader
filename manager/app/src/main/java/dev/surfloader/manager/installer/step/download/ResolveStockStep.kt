package dev.surfloader.manager.installer.step.download

import androidx.compose.runtime.Stable
import dev.surfloader.manager.R
import dev.surfloader.manager.installer.step.Step
import dev.surfloader.manager.installer.step.StepGroup
import dev.surfloader.manager.installer.step.StepRunner
import dev.surfloader.manager.updater.StockApkSource

/**
 * Asks APKPure for the latest stock Subway Surfers APK metadata (version,
 * final URL, advertised size) without downloading the file yet. If the lookup
 * fails but a stock APK is already cached, the installer falls back to it in
 * [DownloadStockStep].
 */
@Stable
class ResolveStockStep : Step() {

    override val group = StepGroup.DL
    override val nameRes = R.string.step_resolve_version

    override suspend fun run(runner: StepRunner) {
        runner.logger.i("Checking APKPure for the latest Subway Surfers version")
        try {
            val latest = StockApkSource().resolveLatest()
            runner.latest = latest
            val size = if (latest.sizeBytes > 0) " - ${latest.sizeBytes / (1024 * 1024)} MB" else ""
            runner.logger.i(
                "Latest stock APK: ${latest.fileName ?: "unknown file"}" +
                    (latest.versionName?.let { " (version $it)" } ?: "") + size
            )
        } catch (t: Throwable) {
            runner.latest = null
            runner.logger.e(
                "Could not resolve the latest stock version: ${t.message ?: t.javaClass.simpleName}"
            )
            if (!runner.stockFile.isFile) {
                throw Error(
                    "Could not check the latest Subway Surfers version and no stock APK is cached. " +
                        "Connect to the internet and try again."
                )
            }
            runner.logger.i("Falling back to the cached stock APK")
        }
    }
}
