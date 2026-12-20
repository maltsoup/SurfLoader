package dev.surfloader.manager.installer.step.download

import android.content.Context
import android.content.res.AssetManager
import androidx.compose.runtime.Stable
import dev.surfloader.manager.R
import dev.surfloader.manager.installer.step.Step
import dev.surfloader.manager.installer.step.StepGroup
import dev.surfloader.manager.installer.step.StepRunner
import dev.surfloader.manager.patcher.ApkPatcher
import org.koin.core.component.inject
import java.io.File
import java.io.FileOutputStream

/**
 * Copies the bundled loader, bootstrap DEX and built-in mods from the
 * manager's assets into the working directory, then appends any user-imported
 * arm64-v8a mods from `<filesDir>/mods`.
 */
@Stable
class StageLoaderStep : Step() {

    private val context: Context by inject()

    override val group = StepGroup.PATCHING
    override val nameRes = R.string.step_stage_loader

    override suspend fun run(runner: StepRunner) {
        val assets = context.assets
        val loader = File(runner.stageDir, "libsurfloader.so")
        val bootstrap = File(runner.stageDir, "bootstrap.dex")

        runner.logger.i("Copying bundled loader and bootstrap DEX")
        copyAsset(assets, "arm64-v8a/libsurfloader.so", loader)
        copyAsset(assets, "bootstrap.dex", bootstrap)
        ApkPatcher.validateArm64Elf(loader.toPath())
        ApkPatcher.validateDex(bootstrap.toPath())

        val mods = mutableListOf<File>()
        val entries = mutableSetOf<String>()

        val builtin = assets.list("arm64-v8a")
            ?.filter { it.startsWith(ApkPatcher.EMBEDDED_MOD_PREFIX) && it.endsWith(".so") }
            ?.sorted()
            ?: emptyList()
        for (name in builtin) {
            val file = File(runner.stageDir, name)
            copyAsset(assets, "arm64-v8a/$name", file)
            ApkPatcher.validateArm64Elf(file.toPath())
            entries.add(ApkPatcher.embeddedModEntryName(name))
            mods.add(file)
        }
        runner.logger.i("Bundled mods: ${if (builtin.isEmpty()) "none" else builtin.joinToString(", ")}")

        val modsDir = File(context.filesDir, "mods")
        val imported = modsDir.listFiles { file -> file.isFile && file.name.endsWith(".so") }
            ?.sortedBy { it.name }
            ?: emptyList()
        for (file in imported) {
            val entry = ApkPatcher.embeddedModEntryName(file.name)
            if (!entries.add(entry)) {
                throw Error("Imported mod ${file.name} conflicts with an embedded mod ($entry). Rename or remove it.")
            }
            ApkPatcher.validateArm64Elf(file.toPath())
            mods.add(file)
        }
        runner.logger.i("Imported mods: ${if (imported.isEmpty()) "none" else imported.joinToString(", ") { it.name }}")

        runner.loaderFile = loader
        runner.bootstrapFile = bootstrap
        runner.modFiles = mods
    }

    private fun copyAsset(assets: AssetManager, assetPath: String, dest: File) {
        val input = assets.open(assetPath)
        input.use { ins ->
            FileOutputStream(dest).use { out -> ins.copyTo(out, 1024 * 1024) }
        }
    }
}
