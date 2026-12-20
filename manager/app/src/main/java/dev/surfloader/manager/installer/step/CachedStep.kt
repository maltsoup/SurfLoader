package dev.surfloader.manager.installer.step

/**
 * Implemented by steps whose result can be reused from cache (shown as a
 * "Cached" label in the installer UI).
 */
interface CachedStep {
    val cached: Boolean
}
