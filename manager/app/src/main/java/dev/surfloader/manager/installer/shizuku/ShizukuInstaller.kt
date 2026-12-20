package dev.surfloader.manager.installer.shizuku

import android.content.Context
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.InstallManager
import dev.surfloader.manager.installer.Installer
import dev.surfloader.manager.utils.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import rikka.shizuku.Shizuku
import java.io.File

class ShizukuInstaller(private val context: Context) : Installer, KoinComponent {

    val installManager: InstallManager by inject()

    override suspend fun installApks(silent: Boolean, vararg apks: File) {
        if (!ShizukuPermissions.waitShizukuPermissions()) {
            withContext(Dispatchers.Main) {
                context.showToast(R.string.msg_shizuku_denied, short = false)
            }

            throw Error("Failed to install due to missing Shizuku permissions")
        }

        val tempDir = File("/data/local/tmp")
        val movedApks = mutableListOf<File>()

        try {
            // Copy each APK to tmp
            apks.forEach {
                val moveCommand = "cp \"${it.absolutePath}\" \"${tempDir.absolutePath}/\""
                val moveResult = executeShellCommand(moveCommand)

                if (moveResult.isBlank())
                    movedApks.add(File(tempDir.absolutePath, it.name))
                else
                    throw RuntimeException("Failed to move ${it.absolutePath} to temp dir")
            }

            val installCommand = "pm install -r ${movedApks.joinToString(" ") { "\"${it.absolutePath}\"" }}"
            val result = executeShellCommand(installCommand)
            if (!result.contains("Success", ignoreCase = true)) {
                throw RuntimeException("Failed to install via Shizuku: $result")
            }
        } finally {
            movedApks.forEach { it.delete() }
        }

        installManager.getInstalled()
    }

    private fun executeShellCommand(command: String): String {
        @Suppress("DEPRECATION")
        val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)

        val errorStr = process.errorStream.bufferedReader().use { it.readText().trim() }
        if (errorStr.isNotBlank()) throw RuntimeException("Failed to execute $command:\n\n$errorStr")

        return process.inputStream.bufferedReader().use { it.readText().trim() }
    }

}
