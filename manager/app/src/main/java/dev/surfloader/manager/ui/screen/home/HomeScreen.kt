package dev.surfloader.manager.ui.screen.home

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.koin.getScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.ui.components.SegmentedButton
import dev.surfloader.manager.ui.screen.installer.InstallerScreen
import dev.surfloader.manager.ui.screen.settings.SettingsScreen
import dev.surfloader.manager.ui.viewmodel.home.HomeViewModel
import dev.surfloader.manager.ui.widgets.AppIcon
import dev.surfloader.manager.utils.DimenUtils
import dev.surfloader.manager.utils.SubwayVersion
import dev.surfloader.manager.utils.navigate
import org.koin.androidx.compose.get

class HomeScreen : Screen {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val prefs: PreferenceManager = get()
        val context = LocalContext.current
        val viewModel: HomeViewModel = getScreenModel()

        val currentVersion = viewModel.currentVersion
        val latestVersion = viewModel.latestVersion

        val stockPicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) viewModel.importStockFromUri(uri)
        }
        val modPicker = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                val name = queryDisplayName(context, uri)
                viewModel.importModFromUri(uri, name)
            }
        }

        Scaffold(
            topBar = { TitleBar(viewModel) },
        ) { pv ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .padding(pv)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp)
                    .padding(bottom = DimenUtils.navBarPadding)
                    .fillMaxWidth()
            ) {
                AppIcon(modifier = Modifier.size(60.dp))

                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleLarge
                )

                Text(
                    text = stringResource(R.string.home_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalContentColor.current.copy(alpha = 0.6f),
                    textAlign = TextAlign.Center
                )

                if (viewModel.isLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (currentVersion != null) {
                        Text(
                            text = stringResource(
                                R.string.version_current,
                                currentVersion.toString()
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = LocalContentColor.current.copy(alpha = 0.5f),
                            textAlign = TextAlign.Center
                        )
                    }

                    if (latestVersion != null) {
                        Text(
                            text = stringResource(
                                R.string.version_latest,
                                latestVersion.toString()
                            ),
                            style = MaterialTheme.typography.labelLarge,
                            color = LocalContentColor.current.copy(alpha = 0.5f),
                            textAlign = TextAlign.Center
                        )
                    }

                    val cached = viewModel.cachedStock
                    if (cached != null) {
                        Text(
                            text = stringResource(
                                R.string.home_cached_stock,
                                cached.versionName ?: "?",
                                cached.versionCode ?: "?",
                                if (viewModel.isCachedStockLatest) "" else
                                    " (" + stringResource(R.string.home_cached_outdated) + ")",
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = LocalContentColor.current.copy(alpha = 0.5f),
                            textAlign = TextAlign.Center
                        )
                    } else {
                        Text(
                            text = stringResource(R.string.home_no_stock),
                            style = MaterialTheme.typography.labelMedium,
                            color = LocalContentColor.current.copy(alpha = 0.5f),
                            textAlign = TextAlign.Center
                        )
                    }
                }

                Button(
                    onClick = {
                        navigator.navigate(InstallerScreen(latestVersion!!))
                    },
                    enabled = latestVersion != null &&
                        viewModel.busyMessage == null &&
                        (prefs.allowDowngrade || currentVersion == null || latestVersion >= currentVersion),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val label = when {
                        latestVersion == null -> R.string.msg_loading
                        currentVersion == null -> R.string.action_install
                        currentVersion == latestVersion -> R.string.action_reinstall
                        latestVersion > currentVersion -> R.string.action_update
                        else -> if (prefs.allowDowngrade) R.string.msg_downgrade else R.string.msg_downgrade_disallowed
                    }

                    Text(
                        text = stringResource(label),
                        textAlign = TextAlign.Center,
                    )
                }

                viewModel.busyMessage?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center
                    )
                }

                viewModel.statusMessage?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                }

                if (viewModel.installManager.current != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.clip(RoundedCornerShape(16.dp))
                    ) {
                        SegmentedButton(
                            icon = Icons.Filled.OpenInNew,
                            text = stringResource(R.string.action_launch),
                            onClick = { viewModel.launchMod() }
                        )
                        SegmentedButton(
                            icon = Icons.Filled.Info,
                            text = stringResource(R.string.action_info),
                            onClick = { viewModel.launchModInfo() }
                        )
                        SegmentedButton(
                            icon = Icons.Filled.Delete,
                            text = stringResource(R.string.action_uninstall),
                            onClick = { viewModel.uninstallMod() }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.home_section_stock),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.home_section_stock_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = LocalContentColor.current.copy(alpha = 0.6f)
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedButton(
                                onClick = { stockPicker.launch(arrayOf("*/*")) },
                                enabled = viewModel.busyMessage == null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.action_import_stock))
                            }
                            if (viewModel.cachedStock != null) {
                                TextButton(
                                    onClick = { viewModel.clearStockCache() },
                                    enabled = viewModel.busyMessage == null
                                ) {
                                    Text(stringResource(R.string.action_clear_cache))
                                }
                            }
                        }
                    }
                }

                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.home_section_mods),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(
                                R.string.home_builtin_mods,
                                if (viewModel.builtinMods.isEmpty()) stringResource(R.string.home_none)
                                else viewModel.builtinMods.joinToString(", ")
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = stringResource(
                                R.string.home_imported_mods,
                                if (viewModel.importedMods.isEmpty()) stringResource(R.string.home_none)
                                else viewModel.importedMods.joinToString(", ")
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedButton(
                                onClick = { modPicker.launch(arrayOf("*/*")) },
                                enabled = viewModel.busyMessage == null,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(stringResource(R.string.action_import_mod))
                            }
                            if (viewModel.importedMods.isNotEmpty()) {
                                TextButton(
                                    onClick = { viewModel.clearImportedMods() },
                                    enabled = viewModel.busyMessage == null
                                ) {
                                    Text(stringResource(R.string.action_clear_mods))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    @OptIn(ExperimentalMaterial3Api::class)
    private fun TitleBar(viewModel: HomeViewModel) {
        val navigator = LocalNavigator.currentOrThrow

        TopAppBar(
            title = { Text(stringResource(R.string.title_home)) },
            actions = {
                IconButton(onClick = { viewModel.refresh() }) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = stringResource(R.string.action_reload)
                    )
                }
                IconButton(onClick = { navigator.navigate(SettingsScreen()) }) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.action_open_settings)
                    )
                }
            }
        )
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else null
            }
    } catch (t: Throwable) {
        null
    }
}
