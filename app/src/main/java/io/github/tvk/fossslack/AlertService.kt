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

internal fun Context.canShowListener(): Boolean {
    val manager = getSystemService(NotificationManager::class.java) ?: return false
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(SERVICE_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

/** Share one ongoing notification for Active mode and optional message alerts. */
class AlertService : Service() {
    companion object {
        const val STOP = "io.github.tvk.fossslack.STOP_ALERTS"
        const val AUTO = "io.github.tvk.fossslack.USE_AUTO"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val controller get() = (application as FossSlackApp).controller
    private var registered = false
    private val manager get() = requireNotNull(getSystemService(NotificationManager::class.java))

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(SERVICE_ID, listenerNotification(this, controller.state.value))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            controller.stopBackground()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == AUTO) controller.stopActive()
        val state = controller.state.value
        if (!state.needsService && !state.checkingLogin) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!registered) {
            registered = true
            controller.serviceRunning(true)
            scope.launch {
                controller.state.map { it.liveInBackground }.distinctUntilChanged().collectLatest { live ->
                    if (live) keepListening()
                }
            }
            scope.launch {
                controller.state.distinctUntilChangedBy { it.listenerState() }.collect { state ->
                    if (state.needsService) manager.notify(SERVICE_ID, listenerNotification(this@AlertService, state))
                }
            }
            scope.launch {
                controller.state.map { it.realTime && it.alerts && !it.connected }.distinctUntilChanged().collectLatest { lost ->
                    manager.cancel(CONNECTION_ALERT_ID)
                    if (lost) {
                        delay(30_000)
                        val current = controller.state.value
                        if (current.realTime && current.alerts && !current.connected) warnDisconnected(this@AlertService)
                    }
                }
            }
            scope.launch {
                // A sticky restart can precede restoration of the signed-in workspace.
                controller.state.first { !it.checkingLogin && !it.needsService }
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

private data class ListenerState(val alerts: Boolean, val live: Boolean, val active: Boolean, val connected: Boolean)
private fun Screen.listenerState() = ListenerState(alerts, realTime, keepActive, liveInBackground && connected)

internal fun listenerNotification(context: Context, state: Screen = Screen(alerts = true)): Notification {
    val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    manager.createNotificationChannel(
        NotificationChannel(SERVICE_CHANNEL, "Background checks", NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) }
    )
    val stop = Intent(context, AlertService::class.java).setAction(AlertService.STOP)
    val auto = Intent(context, AlertService::class.java).setAction(AlertService.AUTO)
    val message = when {
        state.keepActive -> {
            val link = if (state.connected) "Connected to Slack" else "Reconnecting to Slack…"
            when {
                state.realTime -> "$link · Real-time alerts"
                state.alerts -> "$link · Background alerts"
                else -> link
            }
        }
        state.realTime && state.connected -> "Connected to Slack · Real-time alerts"
        state.realTime -> "Connecting to Slack · Checking for missed messages"
        else -> "Checking for direct messages and mentions"
    }
    return Notification.Builder(context, SERVICE_CHANNEL)
        .setSmallIcon(R.drawable.ic_alert)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setContentTitle(if (state.keepActive) "Active mode is on" else "FossSlack alerts are on")
        .setContentText(message)
        .setContentIntent(openApp(context))
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .apply {
            if (state.keepActive) addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_revert),
                    "Use Auto", PendingIntent.getService(context, 1, auto, FLAGS),
                ).build()
            )
            if (state.alerts) addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                    if (state.keepActive) "Stop all" else "Stop", PendingIntent.getService(context, 0, stop, FLAGS),
                ).build()
            )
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
        if (!state.liveInBackground) return
        if (!context.canShowListener()) {
            (context.applicationContext as FossSlackApp).controller.stopBackground()
            return
        }
        try {
            context.startForegroundService(Intent(context, AlertService::class.java))
        } catch (_: IllegalStateException) {
            // Android may restrict background starts. onStart retries when the user returns.
        }
    }
}
