package dev.surfloader.manager.di

import dev.surfloader.manager.domain.repository.StockRepository
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

val repositoryModule = module {
    singleOf(::StockRepository)
}
