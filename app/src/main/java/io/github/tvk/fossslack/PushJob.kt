package io.github.tvk.fossslack

import android.app.Activity
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.*

private const val WAKE = 2702
private const val RECOVERY = 2703
internal const val PUSH_ACTION = "com.google.android.c2dm.intent.RECEIVE"

/** No sender, notification content, or account data is persisted in the job. */
internal class PushJobs(private val context: Context) {
    var revision = 0L
        private set
    var failures = 0
    private val pending = linkedSetOf<PushHint>()

    fun takeHints(): List<PushHint> = pending.toList().also { pending.clear() }

    private val scheduler get() = requireNotNull(context.getSystemService(JobScheduler::class.java))
    private fun job(id: Int) = JobInfo.Builder(id, ComponentName(context, PushJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)

    fun recovery(enabled: Boolean) {
        if (!enabled) {
            pending.clear()
            failures = 0
            scheduler.cancel(WAKE)
            scheduler.cancel(RECOVERY)
        } else if (scheduler.getPendingJob(RECOVERY) == null) {
            val check = job(RECOVERY).setPeriodic(15 * 60_000L).setPersisted(true).build()
            check(scheduler.schedule(check) == JobScheduler.RESULT_SUCCESS)
        }
    }

    fun wake(hint: PushHint?) {
        if (hint != null) {
            if (pending.size >= 8) pending.remove(pending.first())
            pending.add(hint)
        }
        // Collapse bursts into a single catch-up. Never rely on expedited quota.
        revision++
        if (scheduler.getPendingJob(WAKE) != null) return
        if (Build.VERSION.SDK_INT >= 31) {
            val result = runCatching { scheduler.schedule(job(WAKE).setExpedited(true).build()) }
            if (result.getOrNull() == JobScheduler.RESULT_SUCCESS) return
        }
        scheduler.schedule(job(WAKE).build())
    }
}

/**
 * A high-priority FCM delivery briefly grants network access even during Doze.
 * A network-constrained job can stay queued through that entire window. Start
 * the authenticated read now, and hand slow or failed attempts to JobScheduler.
 * Confined to Main and to one login. A burst needs at most one read in flight.
 */
internal class PushWindow(
    private val scope: CoroutineScope,
    private val fetch: suspend (List<PushHint>) -> Boolean,
    private val retry: (PushHint?) -> Unit,
) {
    private val pending = linkedSetOf<PushHint>()
    private var revision = 0L
    private var running: Deferred<Boolean>? = null

    fun deliver(hint: PushHint?, finish: () -> Unit) {
        if (hint != null) {
            if (pending.size >= 8) pending.remove(pending.first())
            pending.add(hint)
        }
        revision++
        val read = running?.takeIf { it.isActive } ?: scope.async {
            do {
                val before = revision
                val hints = pending.toList()
                pending.clear()
                if (!fetch(hints)) return@async false
            } while (before != revision)
            true
        }.also { running = it }

        scope.launch {
            try {
                // Wait independently. A blocking HTTPS call may take longer to
                // cancel than Android allows the pending broadcast to live.
                val success = try {
                    withTimeoutOrNull(6_000) { read.await() } == true
                } catch (_: Exception) { false }
                if (!success) {
                    read.cancel()
                    runCatching { retry(hint) }
                }
            } finally {
                finish()
            }
        }
    }
}

/** Android enforces the GMS SEND permission declared on this receiver. */
class PushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PUSH_ACTION) return
        val app = context.applicationContext as FossSlackApp
        val push = app.cloud ?: return
        val wake = runCatching {
            @Suppress("DEPRECATION")
            val time = intent.extras?.get("google.sent_time")?.toString()?.toLongOrNull()
            val test = intent.getStringExtra("type") == "test"
            push.receive(
                intent.getStringExtra("from"), intent.getStringExtra("team"),
                intent.getStringExtra("test_id"), time, test,
                if (test) intent.getStringExtra("message") else null,
            )
        }.getOrDefault(false)
        if (isOrderedBroadcast) resultCode = Activity.RESULT_OK
        if (!wake) return
        val window = app.pushWindow ?: return
        val hint = runCatching {
            PushHint.parse(intent.getStringExtra("channel_id"), intent.getStringExtra("thread_ts"))
        }.getOrNull()
        val pending = goAsync()
        window.deliver(hint) { pending?.finish() }
    }
}

class PushJob : JobService() {
    private val running = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as FossSlackApp
        val id = params.jobId
        val push = app.cloud ?: return false
        val recovery = id == RECOVERY
        val state = app.controller.state.value
        if (!state.alerts || push.state == PushState.TESTING) return false
        if (!recovery && push.state != PushState.VERIFIED) return false
        running[id] = CoroutineScope(Dispatchers.Main).launch {
            val ok = try {
                withTimeout(90_000) {
                    if (id == RECOVERY) push.maintain()
                    // A second delivery can race an inbox request already in flight.
                    var complete: Boolean
                    do {
                        val before = app.pushJobs.revision
                        val hints = if (recovery) emptyList() else app.pushJobs.takeHints()
                        complete = app.cloud !== push || app.controller.pushWake(recovery, hints)
                    } while (complete && app.cloud === push && before != app.pushJobs.revision)
                    complete
                }
            } catch (_: Exception) {
                false
            }
            if (isActive) {
                running.remove(id)
                // Periodic recovery covers missed notifications and exhausted retry budgets.
                val retry = !ok && id == WAKE && app.cloud === push && app.pushJobs.failures++ < 2
                if (id == WAKE && !retry) app.pushJobs.failures = 0
                jobFinished(params, retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return params.jobId == WAKE
    }
}
