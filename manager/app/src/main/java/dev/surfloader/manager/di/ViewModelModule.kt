package dev.surfloader.manager.di

import dev.surfloader.manager.ui.viewmodel.home.HomeViewModel
import dev.surfloader.manager.ui.viewmodel.home.ImportsViewModel
import dev.surfloader.manager.ui.viewmodel.installer.InstallerViewModel
import dev.surfloader.manager.ui.viewmodel.installer.LogViewerViewModel
import dev.surfloader.manager.ui.viewmodel.libraries.LibrariesViewModel
import dev.surfloader.manager.ui.viewmodel.settings.AdvancedSettingsViewModel
import org.koin.core.module.dsl.factoryOf
import org.koin.dsl.module

val viewModelModule = module {
    factoryOf(::InstallerViewModel)
    factoryOf(::AdvancedSettingsViewModel)
    factoryOf(::HomeViewModel)
    factoryOf(::ImportsViewModel)
    factoryOf(::LogViewerViewModel)
    factoryOf(::LibrariesViewModel)
}
