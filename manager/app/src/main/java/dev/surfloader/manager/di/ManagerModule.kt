package dev.surfloader.manager.di

import dev.surfloader.manager.domain.manager.InstallManager
import dev.surfloader.manager.domain.manager.PreferenceManager
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val managerModule = module {
    singleOf(::PreferenceManager)
    singleOf(::InstallManager)
}
