package com.cirava.app.data.safety

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit

/**
 * Hands the server a safety act it never received, with the app closed (2026-10-31).
 *
 * Found on the phone: a check-in cancelled while the server was unreachable, with the app then
 * closed, stayed running on the server — which would have told the circle she missed it. The
 * in-app retry only runs while the app is open, and a force-stop or a reboot forgets it. WorkManager
 * keeps this job across both, and runs it once a network is available.
 *
 * It does nothing new: [SafetySync.deliverUnsent] reads each circle and resends what the server
 * lacks, the same pass the app runs when it comes to the foreground, and the server takes each act
 * idempotently by its id — so a job that runs twice cannot double anything.
 */
class SafetyDeliveryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun safetySync(): SafetySync
    }

    override suspend fun doWork(): Result {
        val sync = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java).safetySync()
        return if (sync.deliverUnsentInBackground()) Result.success() else Result.retry()
    }

    companion object {
        private const val UNIQUE = "safety-delivery"

        /** Queues one delivery job; asking again while one waits keeps the waiting one. */
        fun schedule(context: Context) {
            val request = OneTimeWorkRequestBuilder<SafetyDeliveryWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.KEEP, request)
        }
    }
}
