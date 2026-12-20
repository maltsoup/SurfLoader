package dev.surfloader.manager.updater

import android.content.Context
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.patcher.ManifestPatcher
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Persistent private-storage cache of the stock Subway Surfers APK
 * (`<filesDir>/stock/stock.apk`) plus its metadata in [PreferenceManager].
 */
object StockCache {

    fun file(context: Context): File = File(File(context.filesDir, "stock"), "stock.apk")

    /**
     * Returns validated metadata for the cached stock APK, or null after
     * discarding a missing/corrupt/foreign cache.
     */
    fun readCached(context: Context, prefs: PreferenceManager): ManifestPatcher.ManifestInfo? {
        val file = file(context)
        if (!file.isFile) return null
        return try {
            StockApkValidator.validate(file)
        } catch (t: Throwable) {
            file.delete()
            clearMetadata(prefs)
            null
        }
    }

    /**
     * Moves/copies a validated stock APK into the cache and records metadata.
     * The source file is consumed.
     */
    @Throws(IOException::class)
    fun replace(
        context: Context,
        source: File,
        info: ManifestPatcher.ManifestInfo,
        sourceLabel: String,
        prefs: PreferenceManager,
    ) {
        val target = file(context)
        target.parentFile?.mkdirs()
        if (target.exists() && !target.delete()) {
            throw IOException("Could not replace the previously cached stock APK.")
        }
        if (!source.renameTo(target)) {
            source.inputStream().use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output, 1024 * 1024) }
            }
            source.delete()
        }
        prefs.stockVersionName = info.versionName ?: ""
        prefs.stockVersionCode = info.versionCode ?: ""
        prefs.stockSource = sourceLabel
        // The previous patch no longer matches the cached stock.
        prefs.patchedVersionName = ""
        prefs.patchedVersionCode = ""
    }

    fun clear(context: Context, prefs: PreferenceManager) {
        file(context).delete()
        File(context.cacheDir, "installer").deleteRecursively()
        clearMetadata(prefs)
        prefs.patchedVersionName = ""
        prefs.patchedVersionCode = ""
    }

    private fun clearMetadata(prefs: PreferenceManager) {
        prefs.stockVersionName = ""
        prefs.stockVersionCode = ""
        prefs.stockSource = ""
    }
}
