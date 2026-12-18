package io.github.tvk.fossslack

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

private const val SERVICE_CHANNEL = "listener"
private const val ALERT_CHANNEL = "messages"
private const val SERVICE_ID = 1
internal const val ALERT_ID = 2
internal const val CONNECTION_ALERT_ID = 3
private const val CONNECTION_CHANNEL = "connection"
private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

/** Keep notification checks alive only while the user has enabled them. */
class AlertService : Service() {
    companion object {
        const val STOP = "io.github.tvk.fossslack.STOP_ALERTS"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller get() = (application as FossSlackApp).controller
    private var registered = false
    private val manager get() = requireNotNull(getSystemService(NotificationManager::class.java))

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(SERVICE_ID, listenerNotification(this))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            controller.disableAlerts()
            stopSelf()
            return START_NOT_STICKY
        }
        val state = controller.state.value
        if (!state.alerts && !state.checkingLogin) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!registered) {
            registered = true
            controller.serviceRunning(true)
            scope.launch {
                controller.state.map { it.alerts && it.realTime }.distinctUntilChanged().collectLatest { live ->
                    if (live) keepListening()
                }
            }
            scope.launch {
                controller.state.map { it.listenMode() }.distinctUntilChanged().collectLatest { mode ->
                    manager.cancel(CONNECTION_ALERT_ID)
                    if (mode == ListenMode.OFF) return@collectLatest
                    manager.notify(SERVICE_ID, listenerNotification(this@AlertService, mode))
                    if (mode == ListenMode.CONNECTING) {
                        delay(30_000)
                        if (controller.state.value.listenMode() == mode) warnDisconnected(this@AlertService)
                    }
                }
            }
            scope.launch {
                // A sticky restart can precede restoration of the signed-in workspace.
                controller.state.first { !it.checkingLogin && !it.alerts }
                stopSelf()
            }
        }
        return START_STICKY
    }

    private suspend fun keepListening() {
        val connectivity = requireNotNull(getSystemService(ConnectivityManager::class.java))
        val routes = object : ConnectivityManager.NetworkCallback() {
            private var active = connectivity.activeNetwork
            override fun onAvailable(network: Network) {
                if (active == network) return
                active = network
                scope.launch { controller.networkChanged() }
            }
            override fun onLost(network: Network) {
                if (network != active) return
                active = null
                scope.launch { controller.networkChanged() }
            }
        }
        val observing = runCatching { connectivity.registerDefaultNetworkCallback(routes) }.isSuccess
        // Explicit high-reliability mode only. Keep the CPU available for socket
        // heartbeats with the display off. A finite lease also bounds a stalled loop.
        val lock = requireNotNull(getSystemService(PowerManager::class.java))
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FossSlack:LiveAlerts")
            .apply { setReferenceCounted(false) }
        try {
            while (true) {
                lock.acquire(10 * 60_000L)
                delay(8 * 60_000L)
            }
        } finally {
            if (lock.isHeld) lock.release()
            if (observing) connectivity.unregisterNetworkCallback(routes)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        manager.cancel(CONNECTION_ALERT_ID)
        if (registered) controller.serviceRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

private fun openApp(context: Context, room: String? = null, thread: String? = null): PendingIntent {
    val open = Intent(context, MainActivity::class.java).apply {
        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        if (room != null) {
            // Intent identity excludes extras. Give each room a distinct PendingIntent.
            data = Uri.Builder().scheme("fossslack").authority("room").appendPath(room).build()
            putExtra("room", room)
            if (thread != null) putExtra("thread", thread)
        }
    }
    return PendingIntent.getActivity(context, 0, open, FLAGS)
}

internal enum class ListenMode { OFF, POLLING, CONNECTING, LIVE }

internal fun Screen.listenMode() = when {
    !alerts -> ListenMode.OFF
    !realTime -> ListenMode.POLLING
    connected -> ListenMode.LIVE
    else -> ListenMode.CONNECTING
}

internal fun listenerNotification(context: Context, mode: ListenMode = ListenMode.POLLING): Notification {
    val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    manager.createNotificationChannel(
        NotificationChannel(SERVICE_CHANNEL, "Background checks", NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) }
    )
    val stop = Intent(context, AlertService::class.java).setAction(AlertService.STOP)
    return Notification.Builder(context, SERVICE_CHANNEL)
        .setSmallIcon(R.drawable.ic_alert)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setContentTitle("FossSlack alerts are on")
        .setContentText(when (mode) {
            ListenMode.LIVE -> "Connected to Slack · Real-time alerts"
            ListenMode.CONNECTING -> "Connecting to Slack · Checking for missed messages"
            else -> "Checking for direct messages and mentions"
        })
        .setContentIntent(openApp(context))
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                "Stop", PendingIntent.getService(context, 0, stop, FLAGS),
            ).build()
        )
        .apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
        }
        .build()
}

fun postAlert(context: Context, room: Room, message: Message) {
    val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    if (!manager.areNotificationsEnabled()) return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return
    manager.createNotificationChannel(
        NotificationChannel(ALERT_CHANNEL, "Direct messages and mentions", NotificationManager.IMPORTANCE_DEFAULT)
    )
    val generic = Notification.Builder(context, ALERT_CHANNEL)
        .setSmallIcon(R.drawable.ic_alert)
        .setContentTitle("FossSlack")
        .setContentText("New message")
        .build()
    val title = if (room.direct) message.author else "${message.author} in #${room.title}"
    val preview = message.text.lineSequence().firstOrNull().orEmpty().take(160).ifBlank { "New message" }
    val alert = Notification.Builder(context, ALERT_CHANNEL)
        .setSmallIcon(R.drawable.ic_alert)
        .setCategory(Notification.CATEGORY_MESSAGE)
        .setContentTitle(title.take(100))
        .setContentText(preview)
        .setStyle(Notification.BigTextStyle().bigText(preview))
        .setContentIntent(openApp(context, room.id, message.threadTs?.takeUnless { it == message.id }))
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setPublicVersion(generic)
        .setAutoCancel(true)
        .build()
    // Replace the previous preview for this room without displacing other conversations.
    manager.notify(room.id, ALERT_ID, alert)
}


internal fun warnDisconnected(context: Context) {
    val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    if (!manager.areNotificationsEnabled()) return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) return
    manager.createNotificationChannel(
        NotificationChannel(CONNECTION_CHANNEL, "Connection warnings", NotificationManager.IMPORTANCE_HIGH)
    )
    val warning = Notification.Builder(context, CONNECTION_CHANNEL)
        .setSmallIcon(R.drawable.ic_alert)
        .setContentTitle("Slack connection lost")
        .setContentText("Offline for 30 seconds. Real-time alerts may be delayed. Retrying…")
        .setContentIntent(openApp(context))
        .setCategory(Notification.CATEGORY_ERROR)
        .setOnlyAlertOnce(true)
        .setAutoCancel(true)
        .build()
    manager.notify(CONNECTION_ALERT_ID, warning)
}

/** Re-establish only an explicitly requested live listener after a restart or app upgrade. */
class RestoreAlerts : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val state = (context.applicationContext as FossSlackApp).controller.state.value
        if (!state.alerts || !state.realTime) return
        if (context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != true) return
        try {
            context.startForegroundService(Intent(context, AlertService::class.java))
        } catch (_: IllegalStateException) {
            // Android may restrict background starts. onStart retries when the user returns.
        }
    }
}
