package dev.surfloader.manager.domain.repository

import dev.surfloader.manager.updater.StockApkSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Resolves metadata for the latest stock Subway Surfers APK from APKPure.
 */
class StockRepository {

    suspend fun resolveLatest(): StockApkSource.Latest = withContext(Dispatchers.IO) {
        StockApkSource().resolveLatest()
    }
}
