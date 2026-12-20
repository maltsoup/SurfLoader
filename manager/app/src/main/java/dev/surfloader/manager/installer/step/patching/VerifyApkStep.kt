package dev.surfloader.manager.installer.step.patching

import androidx.compose.runtime.Stable
import com.android.apksig.ApkVerifier
import dev.surfloader.manager.R
import dev.surfloader.manager.installer.step.Step
import dev.surfloader.manager.installer.step.StepGroup
import dev.surfloader.manager.installer.step.StepRunner
import dev.surfloader.manager.patcher.ApkPatcher
import dev.surfloader.manager.patcher.Axml
import dev.surfloader.manager.patcher.ManifestPatcher
import dev.surfloader.manager.utils.SubwayVersion
import java.util.zip.ZipFile

/**
 * Verifies the signed output before it is handed to PackageInstaller:
 * - apksig reports a valid v2/v3 signature (and matching v1 when present),
 * - manifest carries the bootstrap provider and the expected package ID,
 * - bootstrap DEX, loader and every embedded mod are present in the archive,
 * - only arm64-v8a native libraries remain.
 */
@Stable
class VerifyApkStep : Step() {

    override val group = StepGroup.PATCHING
    override val nameRes = R.string.step_verify_apk

    override suspend fun run(runner: StepRunner) {
        val signed = runner.signedFile
        if (!signed.isFile || signed.length() == 0L) {
            throw Error("Signed APK is missing.")
        }
        val result = runner.patchResult
            ?: throw Error("Patcher result is missing.")

        runner.logger.i("Verifying APK signature")
        val verifyResult = ApkVerifier.Builder(signed).build().verify()
        if (!verifyResult.isVerified) {
            val errors = verifyResult.errors.joinToString("; ") { it.toString() }
            throw Error("APK signature verification failed: $errors")
        }
        runner.logger.i(
            "Signature verified (v2=${verifyResult.isVerifiedUsingV2Scheme}, " +
                "v3=${verifyResult.isVerifiedUsingV3Scheme})"
        )

        runner.logger.i("Verifying patched archive contents")
        ZipFile(signed).use { zip ->
            val manifestEntry = zip.getEntry("AndroidManifest.xml")
                ?: throw Error("Patched APK has no AndroidManifest.xml.")
            val manifestBytes = zip.getInputStream(manifestEntry).use { it.readBytes() }
            val doc = Axml.parse(manifestBytes)
            if (!ManifestPatcher.hasBootstrapProvider(doc)) {
                throw Error("Patched manifest is missing the bootstrap provider.")
            }
            val info = ManifestPatcher.describe(doc)
            if (info.packageName != result.packageName) {
                throw Error(
                    "Patched package mismatch: expected ${result.packageName}, found ${info.packageName}"
                )
            }
            val required = buildList {
                add(result.dexEntry)
                add(ApkPatcher.EMBEDDED_LIB_DIR + ApkPatcher.LOADER_LIB_NAME)
                result.embeddedMods.forEach { mod ->
                    add(ApkPatcher.embeddedModEntryName(mod))
                }
            }
            for (entry in required) {
                if (zip.getEntry(entry) == null) {
                    throw Error("Patched APK is missing $entry.")
                }
            }
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val name = entries.nextElement().name
                if (name.startsWith("lib/") && !name.startsWith(ApkPatcher.EMBEDDED_LIB_DIR)) {
                    throw Error("Patched APK still contains non-arm64 library: $name")
                }
            }
            runner.logger.i(
                "Verified package ${info.packageName} version ${info.versionName} (${info.versionCode})"
            )
            runner.patchedVersion = SubwayVersion(
                info.versionName ?: runner.targetVersion.name,
                info.versionCode?.toLongOrNull() ?: 0L,
            )
        }
    }
}
