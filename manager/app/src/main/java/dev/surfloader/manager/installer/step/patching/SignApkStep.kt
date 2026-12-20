package dev.surfloader.manager.installer.step.patching

import android.content.Context
import androidx.compose.runtime.Stable
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.installer.step.Step
import dev.surfloader.manager.installer.step.StepGroup
import dev.surfloader.manager.installer.step.StepRunner
import dev.surfloader.manager.patcher.ApkSignerUtil
import dev.surfloader.manager.patcher.SigningIdentity
import org.koin.core.component.inject
import java.io.File
import java.security.MessageDigest

/**
 * Signs the repacked APK (v1 + v2 + v3) with the persistent on-device RSA key
 * so every rebuild can update the companion package in place.
 */
@Stable
class SignApkStep : Step() {

    private val context: Context by inject()
    private val preferences: PreferenceManager by inject()

    override val group = StepGroup.PATCHING
    override val nameRes = R.string.step_sign_apk

    override suspend fun run(runner: StepRunner) {
        val unsigned = runner.unsignedFile
        if (!unsigned.isFile) {
            throw Error("Repacked APK is missing; patching must have failed.")
        }
        if (runner.signedFile.exists()) runner.signedFile.delete()

        val identityDir = File(context.filesDir, "signing")
        runner.logger.i("Loading persistent signing key from ${identityDir.absolutePath}")
        val identity = SigningIdentity.loadOrCreate(identityDir.toPath())

        runner.logger.i("Signing APK with v1/v2/v3 schemes")
        ApkSignerUtil.sign(unsigned, runner.signedFile, identity)
        unsigned.delete()

        val fingerprint = sha256(identity.certificate.encoded)
        runner.signingFingerprint = fingerprint
        preferences.signingFingerprint = fingerprint

        val info = runner.stockInfo
        preferences.patchedVersionName = info?.versionName ?: ""
        preferences.patchedVersionCode = info?.versionCode ?: ""

        runner.logger.i("Signed ${runner.signedFile.name} (${runner.signedFile.length() / (1024 * 1024)} MB)")
        runner.logger.i("Signing key SHA-256: $fingerprint")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString(":") { "%02X".format(it) }
}
