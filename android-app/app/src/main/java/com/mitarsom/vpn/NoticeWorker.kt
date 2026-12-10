package com.mitarsom.vpn

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mitarsom.vpn.ui.Notices
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Broadcast delivery without a push service: Android's shortest legal periodic interval is 15
 * minutes, so a notice can lag that much unless the VPN happens to be connected.
 */
class NoticeWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        Notices.check(applicationContext)
        runCatching { com.mitarsom.vpn.ui.AdNotifier.check(applicationContext) }
        Result.success()
    }

    companion object {
        private const val UNIQUE = "ayande_broadcasts"

        fun schedule(ctx: Context) {
            val request = PeriodicWorkRequestBuilder<NoticeWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniquePeriodicWork(UNIQUE, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
