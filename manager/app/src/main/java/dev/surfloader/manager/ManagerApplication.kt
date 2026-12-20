package dev.surfloader.manager

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import dev.surfloader.manager.di.managerModule
import dev.surfloader.manager.di.repositoryModule
import dev.surfloader.manager.di.viewModelModule
import dev.surfloader.manager.domain.manager.PreferenceManager
import dev.surfloader.manager.domain.manager.UpdateCheckerDuration
import dev.surfloader.manager.updatechecker.worker.UpdateWorker
import dev.surfloader.manager.utils.Channels
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class ManagerApplication : Application(), Configuration.Provider {

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        initNotificationChannels()

        startKoin {
            androidContext(this@ManagerApplication)
            modules(
                managerModule,
                viewModelModule,
                repositoryModule
            )
        }

        val prefs: PreferenceManager = get()

        if (prefs.updateDuration != UpdateCheckerDuration.DISABLED) {
            val duration = prefs.updateDuration
            runCatching {
                WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
                    "dev.surfloader.manager.UPDATE_CHECK",
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<UpdateWorker>(duration.time, duration.unit).build()
                )
            }
        }
    }

    private fun initNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val updates = NotificationChannel(
            Channels.UPDATE,
            "Subway Surfers updates",
            NotificationManager.IMPORTANCE_DEFAULT
        )

        nm.createNotificationChannel(updates)
    }
}
