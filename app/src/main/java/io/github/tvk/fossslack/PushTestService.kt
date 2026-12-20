package io.github.tvk.fossslack

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.*

internal const val TEST_ALERT_ID = 2705
private const val PROGRESS_ID = 2704

/** Keep only the user-requested delay and round trip alive while the display is off. */
class PushTestService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var running: Job? = null
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as FossSlackApp
        val owner = app.cloud
        val ticket = intent?.getStringExtra("ticket")
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        val strings = localized().resources
        manager.createNotificationChannel(
            NotificationChannel(SERVICE_CHANNEL, strings.getString(R.string.chat_channel_listener), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        val progress = Notification.Builder(this, SERVICE_CHANNEL)
            .setContentTitle(strings.getString(R.string.delivery_testing))
            .setSmallIcon(R.drawable.ic_alert)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(this))
            .build()
        try {
            startForeground(PROGRESS_ID, progress)
        } catch (_: RuntimeException) {
            if (ticket != null) owner?.cancelTest(ticket)
            app.controller.deliveryTest(DeliveryTest.FAILED)
            stopSelf()
            return START_NOT_STICKY
        }
        if (owner == null || ticket == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        running?.cancel()
        manager.cancel(TEST_ALERT_ID)
        running = scope.launch {
            val wake = requireNotNull(getSystemService(PowerManager::class.java))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FossSlack:PushTest")
            try {
                wake.acquire(60_000)
                owner.testDelivery(ticket, app.controller::deliveryTest) {
                    app.cloud === owner && app.controller.state.value.alerts && showTestResult(manager)
                }
            } finally {
                if (wake.isHeld) wake.release()
                owner.cancelTest(ticket)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun showTestResult(manager: NotificationManager): Boolean {
        if (!canShowMessages() || (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) return false
        val strings = localized().resources
        manager.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL, strings.getString(R.string.chat_channel_messages), NotificationManager.IMPORTANCE_DEFAULT),
        )
        val alert = Notification.Builder(this, ALERT_CHANNEL)
            .setSmallIcon(R.drawable.ic_alert)
            .setContentTitle(strings.getString(R.string.delivery_received))
            .setContentText(strings.getString(R.string.delivery_body))
            .setContentIntent(openApp(this))
            .setAutoCancel(true)
            .build()
        manager.notify(TEST_ALERT_ID, alert)
        return true
    }

    override fun onTimeout(startId: Int) { stopSelf() }
    override fun onDestroy() {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
