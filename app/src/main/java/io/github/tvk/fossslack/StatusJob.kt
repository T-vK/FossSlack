package io.github.tvk.fossslack

import android.app.job.*
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.*

private const val STATUS_JOB = 2701

/** No profile data goes into Android job extras. Only one future change is pending at a time. */
internal class AndroidStatusSchedule(private val context: Context, private val store: SessionStore) : StatusSchedule {
    private val scheduler get() = requireNotNull(context.getSystemService(JobScheduler::class.java))

    override fun read(): ScheduledStatus? = store.scheduled()

    override fun replace(value: ScheduledStatus?) {
        val previous = read()
        store.schedule(value)
        if (value == null) {
            scheduler.cancel(STATUS_JOB)
            return
        }
        val job = JobInfo.Builder(STATUS_JOB, ComponentName(context, StatusJob::class.java))
            .setMinimumLatency((value.startsAt * 1000L - System.currentTimeMillis()).coerceAtLeast(0))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        if (runCatching { scheduler.schedule(job) }.getOrNull() != JobScheduler.RESULT_SUCCESS) {
            store.schedule(previous)
            throw SlackError("schedule_failed")
        }
    }

    fun clear() { scheduler.cancel(STATUS_JOB) }
}

class StatusJob : JobService() {
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = CoroutineScope(Dispatchers.Main).launch {
            val retry = (application as FossSlackApp).controller.deliverScheduledStatus()
            if (isActive) jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }
}
