package dev.surfloader.manager.installer.step

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.surfloader.manager.BuildConfig
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.installer.step.download.DownloadStockStep
import dev.surfloader.manager.installer.step.download.ResolveStockStep
import dev.surfloader.manager.installer.step.download.StageLoaderStep
import dev.surfloader.manager.installer.step.installing.InstallStep
import dev.surfloader.manager.installer.step.patching.PatchApkStep
import dev.surfloader.manager.installer.step.patching.SignApkStep
import dev.surfloader.manager.installer.step.patching.VerifyApkStep
import dev.surfloader.manager.installer.util.LogEntry
import dev.surfloader.manager.installer.util.Logger
import dev.surfloader.manager.patcher.ApkPatcher
import dev.surfloader.manager.patcher.ManifestPatcher
import dev.surfloader.manager.updater.StockApkSource
import dev.surfloader.manager.updater.StockCache
import dev.surfloader.manager.utils.SubwayVersion
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.delay
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File

/**
 * Represents a group of [Step]s
 */
enum class StepGroup(@StringRes val nameRes: Int) {
    /** All steps deal with resolving and downloading the stock APK */
    DL(R.string.group_download),

    /** Steps that modify and sign the APK */
    PATCHING(R.string.group_patch),

    /** Only contains the [install step][InstallStep] */
    INSTALLING(R.string.group_installing),
}

/**
 * Runs all installation steps in order.
 *
 * Forked from Revenge Manager's `StepRunner` (credit to rushii) and retargeted
 * from Discord splits + LSPatch to the SurfLoader single-APK patcher:
 *
 * 1. resolve the latest stock Subway Surfers APK from APKPure,
 * 2. reuse the cached stock APK or download it,
 * 3. stage the bundled loader/bootstrap and any imported mods,
 * 4. repack the APK with the patched manifest,
 * 5. sign with the persistent on-device key,
 * 6. verify the signed output,
 * 7. hand it to PackageInstaller (or Shizuku).
 */
@Stable
class StepRunner(
    val targetVersion: SubwayVersion,
) : KoinComponent {

    private val preferenceManager: PreferenceManager by inject()
    private val context: Context by inject()

    private val debugInfo = """
            ${BuildConfig.MOD_NAME} Manager v${BuildConfig.VERSION_NAME}
            Fork of ${BuildConfig.UPSTREAM_NAME} (${BuildConfig.UPSTREAM_REPO})
            Running Android ${android.os.Build.VERSION.RELEASE}, API level ${android.os.Build.VERSION.SDK_INT}
            Supported ABIs: ${android.os.Build.SUPPORTED_ABIS.joinToString()}
            Device: ${android.os.Build.MANUFACTURER} - ${android.os.Build.MODEL} (${android.os.Build.DEVICE})
            Target: ${BuildConfig.TARGET_APP_NAME} ${targetVersion.name}
            Patched package: ${preferenceManager.packageName.ifBlank { BuildConfig.MODDED_APP_PACKAGE_NAME }}
        """.trimIndent()

    /** Logger associated with this runner. */
    val logger = Logger("StepRunner").also { logger ->
        debugInfo.split("\n").forEach {
            logger.logs += LogEntry(it, LogEntry.Level.INFO)
        }
    }

    /** Cached stock APK in the manager's private storage. */
    val stockFile: File = StockCache.file(context)

    /** Per-run working directory (wiped at the start of every install). */
    val workDir: File = File(context.cacheDir, "installer").also { it.deleteRecursively(); it.mkdirs() }
    val stageDir: File = File(workDir, "stage").also { it.mkdirs() }
    val patchedDir: File = File(workDir, "patched").also { it.mkdirs() }
    val unsignedFile: File = File(patchedDir, "unsigned.apk")
    val signedFile: File = File(patchedDir, "surfloader-patched.apk")

    // Shared state passed between steps.
    var latest: StockApkSource.Latest? = null
    var stockInfo: ManifestPatcher.ManifestInfo? = null
    var loaderFile: File? = null
    var bootstrapFile: File? = null
    var modFiles: List<File> = emptyList()
    var patchResult: ApkPatcher.Result? = null
    var patchedVersion: SubwayVersion = targetVersion
    var signingFingerprint: String? = null

    var currentStep by mutableStateOf<Step?>(null)
        private set

    /**
     * Whether the process completed (successfully or not).
     */
    var completed by mutableStateOf(false)
        private set

    /**
     * Whether a download failed due to network conditions (offer retry).
     */
    var downloadErrored by mutableStateOf(false)

    /**
     * List of steps to go through for this install. ORDER MATTERS.
     */
    val steps: ImmutableList<Step> = listOf(
        ResolveStockStep(),
        DownloadStockStep(),
        StageLoaderStep(),
        PatchApkStep(),
        SignApkStep(),
        VerifyApkStep(),
        InstallStep(),
    ).toImmutableList()

    /**
     * Get a step that has already been successfully executed.
     */
    inline fun <reified T : Step> getCompletedStep(): T {
        val step = steps.asSequence()
            .filterIsInstance<T>()
            .filter { it.status == StepStatus.SUCCESSFUL }
            .firstOrNull()

        if (step == null) {
            throw IllegalArgumentException("No completed step ${T::class.simpleName} exists in container")
        }

        return step
    }

    /**
     * Clears the cached stock APK and working files.
     */
    fun clearCache() {
        StockCache.clear(context, preferenceManager)
    }

    /**
     * Run all the [steps] in order.
     */
    suspend fun runAll(): Throwable? {
        for (step in steps) {
            if (completed) return null

            currentStep = step
            val error = step.runCatching(this)
            if (error != null) {
                logger.e("Failed on ${step::class.simpleName}", error)

                completed = true
                return error
            }

            // Small delay for human psychology and better group visibility in UI.
            if (!preferenceManager.isDeveloper && step.durationMs < 1000) {
                delay(1000L - step.durationMs)
            }
        }

        completed = true
        return null
    }
}
