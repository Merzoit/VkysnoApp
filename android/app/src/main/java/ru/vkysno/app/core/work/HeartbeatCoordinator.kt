package ru.vkysno.app.core.work

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Testable facade over [HeartbeatScheduler]. */
interface HeartbeatCoordinator {
    fun ensureScheduled()
    fun cancel()
}

@Singleton
class AndroidHeartbeatCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
) : HeartbeatCoordinator {
    override fun ensureScheduled() = HeartbeatScheduler.ensureScheduled(context)
    override fun cancel() = HeartbeatScheduler.cancel(context)
}
