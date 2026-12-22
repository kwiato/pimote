package io.github.kwiato.pimote

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process alive while a command from a widget or the tile is in
 * progress, so they show how it ended. Not done in the widget's broadcast
 * receiver on purpose: Android holds back further taps until a broadcast is
 * finished and then delivers them all, one after another.
 */
class FollowJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = scope.launch {
            Pc.follow(applicationContext)
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return Store(this).busy != null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ID = 1

        fun schedule(context: Context) {
            val b = JobInfo.Builder(ID, ComponentName(context, FollowJob::class.java))
            if (Build.VERSION.SDK_INT >= 31) b.setExpedited(true) else b.setOverrideDeadline(0)
            context.getSystemService(JobScheduler::class.java)?.schedule(b.build())
        }
    }
}
