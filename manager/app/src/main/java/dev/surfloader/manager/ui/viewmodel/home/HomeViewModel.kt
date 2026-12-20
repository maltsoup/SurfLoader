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
import dev.surfloader.manager.network.dto.Commit
import dev.surfloader.manager.network.service.GitHubService
import dev.surfloader.manager.patcher.ManifestPatcher
import dev.surfloader.manager.updater.StockApkSource
import dev.surfloader.manager.updater.StockCache
import dev.surfloader.manager.utils.SubwayVersion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Home screen state, mirroring Revenge Manager's layout: installed version,
 * latest available version, and the repository commit feed.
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

    var statusMessage by mutableStateOf<String?>(null)
        private set

    var commits by mutableStateOf<List<Commit>>(emptyList())
        private set

    var commitsLoading by mutableStateOf(false)
        private set

    var commitsFailed by mutableStateOf(false)
        private set

    init {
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
        loadCommits()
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
                )
            }
            isLoading = false
        }
    }

    fun loadCommits() {
        if (commitsLoading) return
        commitsLoading = true
        commitsFailed = false
        screenModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { GitHubService.getCommits() }
            }
            result.onSuccess { list ->
                commits = list
                commitsFailed = false
            }.onFailure {
                commitsFailed = true
            }
            commitsLoading = false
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
