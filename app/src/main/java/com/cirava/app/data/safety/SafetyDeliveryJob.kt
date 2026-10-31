package com.cirava.app.data.safety

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

/**
 * Hands the server a safety act it never received, with the app closed (2026-10-31).
 *
 * Found on the phone: a check-in cancelled while the server was unreachable, with the app then
 * closed, stayed running on the server — which would have told the circle she missed it. The
 * in-app retry only runs while the app is open, and a process death forgets it.
 *
 * A **persisted** platform job: on stock Android the system itself keeps it across a reboot. It runs
 * once any network is available, backing off while the server stays unreachable.
 *
 * Measured on a Xiaomi (HyperOS) with Cirava's Autostart permission off, its default for an app
 * installed by the user: after the app is put away and its process killed, the job delivered in
 * 53 s; after a **reboot** the job was gone (WorkManager's boot-time re-registration was tried
 * first and is blocked the same way), so delivery waited until the app was opened. The
 * confirmation therefore asks the person to open Cirava once after restarting. Turning Autostart on
 * is the owner's choice in the phone's settings and is not something the app asks for.
 *
 * It does nothing new: [SafetySync.deliverUnsentInBackground] reads each circle and resends what the
 * server lacks — the same pass the app runs in the foreground — and the server takes each act
 * idempotently by its id, so a job that runs twice cannot double anything.
 */
class SafetyDeliveryJob : JobService() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun safetySync(): SafetySync
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onStartJob(params: JobParameters): Boolean {
        val sync = EntryPointAccessors.fromApplication(applicationContext, Dependencies::class.java).safetySync()
        scope.launch {
            val done = runCatching { sync.deliverUnsentInBackground() }.getOrDefault(false)
            jobFinished(params, !done)
        }
        return true
    }

    /** The system took the job back (network lost, time up): try again later. */
    override fun onStopJob(params: JobParameters): Boolean {
        scope.coroutineContext.cancelChildren()
        return true
    }

    override fun onDestroy() {
        scope.coroutineContext.cancelChildren()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 0x5AFE_0001

        /** Queues one delivery job; asking again while one waits keeps the waiting one. */
        fun schedule(context: Context) {
            val jobs = context.getSystemService(JobScheduler::class.java) ?: return
            if (jobs.getPendingJob(JOB_ID) != null) return
            jobs.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, SafetyDeliveryJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setBackoffCriteria(BACKOFF_MILLIS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build()
            )
        }

        private const val BACKOFF_MILLIS = 30_000L
    }
}
