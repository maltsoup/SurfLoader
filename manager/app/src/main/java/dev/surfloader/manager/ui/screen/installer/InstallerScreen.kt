package dev.surfloader.manager.ui.screen.installer

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.core.screen.ScreenKey
import cafe.adriel.voyager.koin.getScreenModel
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.surfloader.manager.BuildConfig
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.installer.step.StepStatus
import dev.surfloader.manager.ui.viewmodel.installer.InstallerViewModel
import dev.surfloader.manager.ui.widgets.dialog.BackWarningDialog
import dev.surfloader.manager.ui.widgets.dialog.DownloadFailedDialog
import dev.surfloader.manager.ui.widgets.installer.StepGroupCard
import dev.surfloader.manager.utils.SubwayVersion
import kotlinx.collections.immutable.toImmutableList
import org.koin.androidx.compose.get
import org.koin.core.parameter.parametersOf
import java.util.UUID

class InstallerScreen(
    val version: SubwayVersion
) : Screen {

    override val key: ScreenKey = "Installer-${UUID.randomUUID()}"

    @Composable
    override fun Content() {
        val nav = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val activity = context as? ComponentActivity
        val lifecycleOwner = LocalLifecycleOwner.current
        val viewModel: InstallerViewModel = getScreenModel {
            parametersOf(version)
        }

        // Opens "Install unknown apps" when the install step needs the user to
        // grant REQUEST_INSTALL_PACKAGES, then resumes installation on return.
        val installPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.StartActivityForResult()
        ) {
            viewModel.completeInstallPermissionPrompt()
        }
        var handledPermissionPrompt by remember {
            mutableIntStateOf(viewModel.runner.installPermissionPrompt)
        }

        LaunchedEffect(viewModel.runner.installPermissionPrompt) {
            val prompt = viewModel.runner.installPermissionPrompt
            if (prompt > handledPermissionPrompt) {
                handledPermissionPrompt = prompt
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                )
                try {
                    installPermissionLauncher.launch(intent)
                } catch (t: Throwable) {
                    viewModel.logError("Could not open Install unknown apps settings: ${t.message}")
                    viewModel.completeInstallPermissionPrompt()
                }
            }
        }

        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    viewModel.completeInstallPermissionPrompt()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }

        LaunchedEffect(viewModel.runner.currentStep) {
            viewModel.expandGroup(viewModel.runner.currentStep?.group)
        }

        // Listen for error messages from InstallService
        val intentListener: (Intent) -> Unit = remember {
            {
                val msg = it.getStringExtra("${BuildConfig.APPLICATION_ID}.extras.EXTRA_MESSAGE")
                if (msg?.isNotBlank() == true) viewModel.logError(msg)
            }
        }

        DisposableEffect(Unit) {
            activity?.addOnNewIntentListener(intentListener)
            onDispose {
                activity?.removeOnNewIntentListener(intentListener)
            }
        }

        BackHandler(
            enabled = !viewModel.runner.completed
        ) {
            viewModel.openBackDialog()
        }

        if(viewModel.backDialogOpened) {
            BackWarningDialog(
                onExitClick = {
                    viewModel.closeBackDialog()
                    viewModel.cancelInstall()
                    nav.pop()
                },
                onClose = { viewModel.closeBackDialog() }
            )
        }

        if(viewModel.runner.downloadErrored) {
            DownloadFailedDialog(
                onTryAgainClick = {
                    viewModel.dismissDownloadFailedDialog()
                    viewModel.cancelInstall()
                    nav.replace(InstallerScreen(version))
                },
                onDismiss = {
                    viewModel.dismissDownloadFailedDialog()
                }
            )
        }

        Scaffold(
            topBar = {
                TitleBar(
                    viewModel = viewModel,
                    onBackClick = {
                        if(!viewModel.runner.completed)
                            viewModel.openBackDialog()
                        else
                            nav.pop()
                    }
                )
            }
        ) {
            Column(
                modifier = Modifier
                    .padding(it)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                if (viewModel.runner.awaitingInstallPermission) {
                    Text(
                        text = stringResource(R.string.msg_waiting_install_permission),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                }

                for ((group, steps) in viewModel.groupedSteps) {
                    key(group) {
                        StepGroupCard(
                            name = stringResource(group.nameRes),
                            isCurrent = viewModel.expandedGroup == group,
                            onClick = { viewModel.expandGroup(group) },
                            steps = steps,
                        )
                    }
                }

                if (viewModel.runner.completed) {
                    Spacer(modifier = Modifier.height(16.dp))

                    // Show launch only if success
                    val installSuccessful = viewModel.runner.currentStep?.status == StepStatus.SUCCESSFUL
                    if (installSuccessful) {
                        Button(
                            onClick = { viewModel.launchMod() },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.action_launch))
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                    ) {
                        FilledTonalButton(
                            onClick = { activity?.let { viewModel.shareLogs(it) } },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.action_share_logs))
                        }

                        FilledTonalButton(
                            onClick = { viewModel.clearCache() },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.action_clear_cache))
                        }
                    }
                }
            }
        }
    }

    @Composable
    @OptIn(ExperimentalMaterial3Api::class)
    private fun TitleBar(
        onBackClick: () -> Unit,
        viewModel: InstallerViewModel
    ) {
        val prefs: PreferenceManager = get()
        val nav = LocalNavigator.currentOrThrow

        TopAppBar(
            title = { Text(stringResource(R.string.title_installer)) },
            navigationIcon = {
                IconButton(onClick = onBackClick) {
                    Icon(
                        imageVector = Icons.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.action_back)
                    )
                }
            },
            actions = {
                if (prefs.isDeveloper && viewModel.runner.completed) {
                    IconButton(onClick = { nav.push(LogViewerScreen(viewModel.runner.logger.logs.toImmutableList())) }) {
                        Icon(
                            imageVector = Icons.Outlined.Article,
                            contentDescription = stringResource(R.string.action_view_logs)
                        )
                    }
                }
            }
        )
    }

}
