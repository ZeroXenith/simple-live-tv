package com.simple.livetv

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.util.Log

/**
 * Secondary persisted JobScheduler boot fallback (official Android API).
 */
class BootJobService : JobService() {

    companion object {
        private const val TAG = "SimpleTV.BootJob"
        private const val JOB_ID = 7001

        fun ensureScheduled(context: Context) {
            try {
                val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                val existing = js.allPendingJobs.any { it.id == JOB_ID }
                if (existing) return
                val info = JobInfo.Builder(JOB_ID, ComponentName(context, BootJobService::class.java))
                    .setPersisted(true)
                    .setPeriodic(15L * 60L * 1000L)
                    .build()
                val res = js.schedule(info)
                Log.i(TAG, "Scheduled persisted boot job: result=$res")
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to schedule persisted boot job", e)
            }
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        Log.i(TAG, "Persisted job fired (uptime=${SystemClock.elapsedRealtime()}ms)")
        BootWatchService.triggerBootLaunchIfNeeded(applicationContext, "job_scheduler")
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
