package dev.surfloader.manager.ui.screen.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.surfloader.manager.BuildConfig
import dev.surfloader.manager.R
import dev.surfloader.manager.domain.manager.InstallManager
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.patcher.ApkPatcher
import dev.surfloader.manager.ui.components.settings.SettingsButton
import dev.surfloader.manager.ui.components.settings.SettingsSwitch
import dev.surfloader.manager.ui.components.settings.SettingsTextField
import dev.surfloader.manager.utils.DimenUtils
import org.koin.androidx.compose.get

class DeveloperSettings: Screen {

    @Composable
    @OptIn(ExperimentalMaterial3Api::class)
    override fun Content() {
        val prefs: PreferenceManager = get()
        val installManager: InstallManager = get()
        val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

        var packageName by remember {
            mutableStateOf(prefs.packageName.ifBlank { BuildConfig.MODDED_APP_PACKAGE_NAME })
        }
        val packageNameError = !ApkPatcher.isValidPackageName(packageName)

        Scaffold(
            topBar = { TitleBar(scrollBehavior) },
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection)
        ) { pv ->
            Column(
                modifier = Modifier
                    .padding(pv)
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = DimenUtils.navBarPadding)
            ) {
                SettingsTextField(
                    label = stringResource(R.string.settings_package_name),
                    pref = packageName,
                    error = packageNameError,
                    supportingText = if (packageNameError) {
                        stringResource(R.string.msg_invalid_package_name)
                    } else {
                        stringResource(R.string.settings_package_name_description)
                    },
                    onPrefChange = {
                        packageName = it
                        if (ApkPatcher.isValidPackageName(it)) {
                            prefs.packageName = it
                            installManager.getInstalled()
                        }
                    }
                )

                SettingsButton(
                    label = stringResource(R.string.settings_reset_package_name),
                    onClick = {
                        packageName = BuildConfig.MODDED_APP_PACKAGE_NAME
                        prefs.packageName = packageName
                        installManager.getInstalled()
                    }
                )

                SettingsSwitch(
                    label = stringResource(R.string.settings_allow_downgrade),
                    secondaryLabel = stringResource(R.string.settings_allow_downgrade_description),
                    pref = prefs.allowDowngrade,
                    onPrefChange = { prefs.allowDowngrade = it }
                )
            }
        }
    }

    @Composable
    @OptIn(ExperimentalMaterial3Api::class)
    fun TitleBar(
        scrollBehavior: TopAppBarScrollBehavior
    ) {
        val navigator = LocalNavigator.currentOrThrow

        LargeTopAppBar(
            title = {
                Text(stringResource(R.string.settings_developer))
            },
            navigationIcon = {
                IconButton(onClick = { navigator.pop() }) {
                    Icon(
                        imageVector = Icons.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.action_back)
                    )
                }
            },
            scrollBehavior = scrollBehavior
        )
    }

}
