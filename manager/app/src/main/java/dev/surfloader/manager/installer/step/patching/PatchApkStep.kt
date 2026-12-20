package dev.surfloader.manager.installer.step.patching

import androidx.compose.runtime.Stable
import dev.surfloader.manager.BuildConfig
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.installer.step.Step
import dev.surfloader.manager.installer.step.StepGroup
import dev.surfloader.manager.installer.step.StepRunner
import dev.surfloader.manager.patcher.ApkPatcher
import dev.surfloader.manager.patcher.SigningIdentity
import org.koin.core.component.inject
import java.io.File

/**
 * Repacks the cached stock APK for the arm64-v8a companion package:
 * - drops all non-arm64-v8a native libraries,
 * - patches the manifest (new package, extractNativeLibs, unexported bootstrap provider),
 * - adds the bootstrap DEX, bundled loader and embedded mods,
 * - writes an unsigned APK for [SignApkStep].
 */
@Stable
class PatchApkStep : Step() {

    private val preferences: PreferenceManager by inject()

    override val group = StepGroup.PATCHING
    override val nameRes = R.string.step_patch_apk

    override suspend fun run(runner: StepRunner) {
        val stockInfo = runner.stockInfo
            ?: throw Error("No stock APK is available to patch.")
        val loader = runner.loaderFile
            ?: throw Error("Bundled loader library was not staged.")
        val bootstrap = runner.bootstrapFile
            ?: throw Error("Bundled bootstrap DEX was not staged.")

        val targetPackage = preferences.packageName
            .ifBlank { BuildConfig.MODDED_APP_PACKAGE_NAME }
            .trim()
        val keepPackage = targetPackage == stockInfo.packageName
        if (!keepPackage && !ApkPatcher.isValidPackageName(targetPackage)) {
            throw Error("Invalid target package name: $targetPackage")
        }

        if (runner.unsignedFile.exists()) runner.unsignedFile.delete()

        runner.logger.i("Patching Subway Surfers ${stockInfo.versionName} (${stockInfo.versionCode})")
        runner.logger.i("Stock package: ${stockInfo.packageName} -> patched package: $targetPackage")
        runner.logger.i("Embedded mods: ${runner.modFiles.size}")

        val result = ApkPatcher.patch(
            runner.stockFile,
            runner.unsignedFile,
            loader,
            bootstrap,
            runner.modFiles,
            targetPackage,
            keepPackage,
            ApkPatcher.ProgressListener { message ->
                if (!message.isNullOrBlank()) runner.logger.d(message)
            },
            null,
        )
        runner.patchResult = result
        runner.logger.i("Repacked ${result.packageName} with bootstrap entry ${result.dexEntry}")
        runner.logger.i(
            "Output: ${runner.unsignedFile.length() / (1024 * 1024)} MB (unsigned)"
        )
    }
}
