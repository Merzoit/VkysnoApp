package ru.vkysno.app.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import ru.vkysno.app.core.work.SyncCoordinator
import javax.inject.Inject

@HiltAndroidApp
class VkysnoApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var syncCoordinator: SyncCoordinator

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        // After Hilt inject: restore Outbox sync if unfinished ops survived process death / reboot.
        syncCoordinator.ensurePendingSyncOnAppStart()
    }
}
