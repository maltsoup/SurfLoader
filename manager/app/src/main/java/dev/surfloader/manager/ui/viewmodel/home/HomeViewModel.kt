package dev.surfloader.manager.ui.viewmodel.home

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cafe.adriel.voyager.core.model.ScreenModel
import cafe.adriel.voyager.core.model.screenModelScope
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.InstallManager
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.domain.repository.StockRepository
import dev.surfloader.manager.patcher.ApkPatcher
import dev.surfloader.manager.patcher.ManifestPatcher
import dev.surfloader.manager.updater.StockApkSource
import dev.surfloader.manager.updater.StockApkValidator
import dev.surfloader.manager.updater.StockCache
import dev.surfloader.manager.utils.SubwayVersion
import dev.surfloader.manager.utils.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Home screen state:
 * - installed companion version (from [InstallManager]),
 * - latest stock Subway Surfers version advertised by APKPure (or cached),
 * - manual stock APK import and mod (.so) import as fallbacks.
 */
class HomeViewModel(
    private val context: Context,
    val prefs: PreferenceManager,
    val installManager: InstallManager,
    private val stockRepository: StockRepository,
) : ScreenModel {

    var latest by mutableStateOf<StockApkSource.Latest?>(null)
        private set

    var cachedStock by mutableStateOf<ManifestPatcher.ManifestInfo?>(null)
        private set

    var isLoading by mutableStateOf(false)
        private set

    var busyMessage by mutableStateOf<String?>(null)
        private set

    var statusMessage by mutableStateOf<String?>(null)
        private set

    var importedMods by mutableStateOf<List<String>>(emptyList())
        private set

    var builtinMods by mutableStateOf<List<String>>(emptyList())
        private set

    init {
        refreshImportedMods()
        refresh()
    }

    val currentVersion: SubwayVersion?
        get() = SubwayVersion.fromPackageInfo(installManager.current)

    /** Latest version name known from APKPure or the cached stock APK. */
    val latestVersion: SubwayVersion?
        get() {
            val name = latest?.versionName ?: cachedStock?.versionName ?: return null
            val cached = cachedStock
            val code = if (cached != null && SubwayVersion.namesEqual(cached.versionName, name)) {
                cached.versionCode?.toLongOrNull() ?: 0L
            } else {
                0L
            }
            return SubwayVersion(name, code)
        }

    val isCachedStockLatest: Boolean
        get() {
            val cached = cachedStock ?: return false
            val latestName = latest?.versionName ?: return true
            return SubwayVersion.namesEqual(latestName, cached.versionName)
        }

    fun refresh() {
        if (isLoading) return
        isLoading = true
        screenModelScope.launch {
            val cached = withContext(Dispatchers.IO) {
                StockCache.readCached(context, prefs)
            }
            cachedStock = cached
            val resolved = withContext(Dispatchers.IO) {
                runCatching { stockRepository.resolveLatest() }
            }
            resolved.onSuccess { info ->
                latest = info
                statusMessage = null
            }
            resolved.onFailure { error ->
                latest = null
                statusMessage = context.getString(
                    R.string.msg_latest_check_failed,
                    error.message ?: error.javaClass.simpleName,
                ) + if (cached != null) {
                    " " + context.getString(R.string.msg_using_cached_stock, cached.versionName)
                } else {
                    " " + context.getString(R.string.msg_import_stock_hint)
                }
            }
            isLoading = false
        }
    }

    fun refreshImportedMods() {
        importedMods = File(context.filesDir, "mods")
            .listFiles { file -> file.isFile && file.name.endsWith(".so") }
            ?.map { it.name }
            ?.sorted()
            ?: emptyList()
        builtinMods = try {
            context.assets.list("arm64-v8a")
                ?.filter { it.startsWith(ApkPatcher.EMBEDDED_MOD_PREFIX) && it.endsWith(".so") }
                ?.sorted()
                ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
    }

    fun importStockFromUri(uri: Uri) {
        busyMessage = context.getString(R.string.msg_importing_stock)
        screenModelScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    val importDir = File(context.cacheDir, "import").also { it.mkdirs() }
                    val tmp = File(importDir, "imported-stock.apk")
                    tmp.delete()
                    try {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw IOException("Could not open the selected file.")
                        input.use { ins ->
                            tmp.outputStream().use { out -> ins.copyTo(out, 1024 * 1024) }
                        }
                        val info = StockApkValidator.validate(tmp)
                        StockCache.replace(context, tmp, info, "manual import", prefs)
                        info
                    } finally {
                        tmp.delete()
                    }
                }
                cachedStock = info
                statusMessage = context.getString(
                    R.string.msg_stock_imported,
                    info.versionName,
                    info.versionCode,
                )
                withContext(Dispatchers.Main) {
                    context.showToast(R.string.msg_stock_imported_toast)
                }
            } catch (t: Throwable) {
                val reason = t.message ?: t.javaClass.simpleName
                statusMessage = context.getString(R.string.msg_stock_import_failed, reason)
                withContext(Dispatchers.Main) {
                    context.showToast(R.string.msg_stock_import_failed_toast, short = false)
                }
            } finally {
                busyMessage = null
            }
        }
    }

    fun importModFromUri(uri: Uri, displayName: String?) {
        busyMessage = context.getString(R.string.msg_importing_mod)
        screenModelScope.launch {
            try {
                val savedName = withContext(Dispatchers.IO) {
                    val modsDir = File(context.filesDir, "mods").also { it.mkdirs() }
                    val raw = displayName?.trim().orEmpty().ifBlank { "imported.so" }
                    val safe = raw.substringAfterLast('/').substringAfterLast('\\')
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val base = safe.removeSuffix(".so").ifBlank { "imported" }
                    val fileName = if (base.startsWith(ApkPatcher.EMBEDDED_MOD_PREFIX)) {
                        "$base.so"
                    } else if (base.startsWith("lib")) {
                        ApkPatcher.EMBEDDED_MOD_PREFIX + base.substring(3) + ".so"
                    } else {
                        ApkPatcher.EMBEDDED_MOD_PREFIX + base + ".so"
                    }
                    // Reject reserved/conflicting names early.
                    ApkPatcher.embeddedModEntryName(fileName)

                    val dest = File(modsDir, fileName)
                    val tmp = File(modsDir, "$fileName.tmp")
                    tmp.delete()
                    try {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: throw IOException("Could not open the selected file.")
                        input.use { ins ->
                            tmp.outputStream().use { out -> ins.copyTo(out, 1024 * 1024) }
                        }
                        ApkPatcher.validateArm64Elf(tmp.toPath())
                        if (dest.exists()) dest.delete()
                        if (!tmp.renameTo(dest)) {
                            tmp.copyTo(dest, overwrite = true)
                            tmp.delete()
                        }
                    } finally {
                        tmp.delete()
                    }
                    fileName
                }
                refreshImportedMods()
                statusMessage = context.getString(R.string.msg_mod_imported, savedName)
                withContext(Dispatchers.Main) {
                    context.showToast(R.string.msg_mod_imported_toast, savedName)
                }
            } catch (t: Throwable) {
                val reason = t.message ?: t.javaClass.simpleName
                statusMessage = context.getString(R.string.msg_mod_import_failed, reason)
                withContext(Dispatchers.Main) {
                    context.showToast(R.string.msg_mod_import_failed_toast, short = false)
                }
            } finally {
                busyMessage = null
            }
        }
    }

    fun clearImportedMods() {
        File(context.filesDir, "mods")
            .listFiles { file -> file.isFile && file.name.endsWith(".so") }
            ?.forEach { it.delete() }
        refreshImportedMods()
        context.showToast(R.string.msg_mods_cleared)
    }

    fun clearStockCache() {
        screenModelScope.launch {
            withContext(Dispatchers.IO) {
                StockCache.clear(context, prefs)
            }
            cachedStock = null
            context.showToast(R.string.msg_cleared_cache)
        }
    }

    fun launchMod() {
        installManager.getInstalled()
        installManager.current?.let {
            val intent = context.packageManager.getLaunchIntentForPackage(it.packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (intent != null) context.startActivity(intent)
        }
    }

    fun uninstallMod() {
        installManager.uninstall()
    }

    fun launchModInfo() {
        installManager.getInstalled()
        installManager.current?.let {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                data = Uri.parse("package:${it.packageName}")
                context.startActivity(this)
            }
        }
    }
}
