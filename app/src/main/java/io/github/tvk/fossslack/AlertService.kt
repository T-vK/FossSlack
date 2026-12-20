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
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.LocaleList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch

internal const val SERVICE_CHANNEL = "listener"
internal const val ALERT_CHANNEL = "messages"
internal const val SERVICE_ID = 1
internal const val ALERT_ID = 2
internal const val CONNECTION_ALERT_ID = 3
private const val CONNECTION_CHANNEL = "connection"
private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

internal fun Context.canShowMessages(): Boolean {
    val manager = getSystemService(NotificationManager::class.java) ?: return false
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(ALERT_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

internal fun Context.canShowListener(): Boolean {
    val manager = getSystemService(NotificationManager::class.java) ?: return false
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(SERVICE_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

/** A missing listener notification prevents Active and polling. Verified FCM needs neither. */
internal fun Controller.stopListenerModes() {
    if (state.value.push.enabled) stopActive() else stopBackground()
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
    private lateinit var locales: LocaleList

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        locales = resources.configuration.locales
        startForeground(SERVICE_ID, listenerNotification(this, controller.state.value))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (locales == newConfig.locales) return
        locales = newConfig.locales
        refreshAlertLanguage()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            controller.stopBackground()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == AUTO) controller.stopActive()
        val state = controller.state.value
        if (!state.needsService && (intent == null || !state.checkingLogin || state.push == PushState.VERIFIED)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!registered) {
            registered = true
            controller.serviceRunning(true)
            scope.launch {
                controller.state.map { it.backgroundPolling && !it.push.enabled }.distinctUntilChanged().collect {
                    if (it) (application as FossSlackApp).pushJobs.recovery(false)
                }
            }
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
                controller.state.map { it.needsDisconnectWarning }.distinctUntilChanged().collectLatest { lost ->
                    manager.cancel(CONNECTION_ALERT_ID)
                    if (lost) {
                        delay(30_000)
                        if (controller.state.value.needsDisconnectWarning) warnDisconnected(this@AlertService)
                    }
                }
            }
            scope.launch {
                // A sticky restart can precede restoration of the signed-in workspace.
                controller.state.first { !it.needsService && (!it.checkingLogin || it.push == PushState.VERIFIED) }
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

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (controller.state.value.keepActive) controller.stopActive()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        manager.cancel(CONNECTION_ALERT_ID)
        if (registered) controller.serviceRunning(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

internal fun openApp(context: Context, room: String? = null, thread: String? = null): PendingIntent {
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

private data class ListenerState(
    val alerts: Boolean, val live: Boolean, val active: Boolean, val connected: Boolean, val activeUntil: Long?,
    val cloud: Boolean,
)
private fun Screen.listenerState() = ListenerState(
    alerts, realTime, keepActive, liveInBackground && connected, activeUntil, push == PushState.VERIFIED,
)

/** Rename existing channels without creating unused ones or changing their settings. */
internal fun Context.refreshAlertLanguage() {
    val manager = getSystemService(NotificationManager::class.java) ?: return
    val strings = localized().resources
    for (channel in manager.notificationChannels) {
        val label = when (channel.id) {
            SERVICE_CHANNEL -> R.string.chat_channel_listener
            ALERT_CHANNEL -> R.string.chat_channel_messages
            CONNECTION_CHANNEL -> R.string.chat_channel_connection
            else -> continue
        }
        val name = strings.getString(label)
        if (channel.name != name) {
            channel.name = name
            manager.createNotificationChannel(channel)
        }
    }
    if (!manager.areNotificationsEnabled()) return
    val active = manager.activeNotifications
    val state = (applicationContext as FossSlackApp).controller.state.value
    if (state.needsService && active.any { it.id == SERVICE_ID }) {
        manager.notify(SERVICE_ID, listenerNotification(this, state))
    }
    if (state.needsDisconnectWarning && active.any { it.id == CONNECTION_ALERT_ID }) {
        warnDisconnected(this)
    }
}

internal fun listenerNotification(context: Context, state: Screen = Screen(alerts = true)): Notification {
    val strings = context.localized().resources
    val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
    manager.createNotificationChannel(
        NotificationChannel(SERVICE_CHANNEL, strings.getString(R.string.chat_channel_listener), NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) }
    )
    val stop = Intent(context, AlertService::class.java).setAction(AlertService.STOP)
    val auto = Intent(context, AlertService::class.java).setAction(AlertService.AUTO)
    val message = when {
        state.keepActive || (state.realTime && state.connected) -> {
            val link = strings.getString(if (state.connected) R.string.chat_connected else R.string.chat_reconnecting)
            when {
                state.alerts && state.push == PushState.VERIFIED -> strings.getString(R.string.chat_fcm_alerts, link)
                state.realTime -> strings.getString(R.string.chat_realtime_alerts, link)
                state.alerts -> strings.getString(R.string.chat_background_alerts, link)
                else -> link
            }
        }
        state.realTime -> strings.getString(R.string.chat_checking_missed)
        else -> strings.getString(R.string.chat_checking_messages)
    }
    val title = when {
        !state.keepActive -> strings.getString(R.string.chat_alerts_on)
        state.activeUntil != null -> strings.getString(R.string.active_until, activeTime(context.localized(), state.activeUntil))
        else -> strings.getString(R.string.chat_active_on)
    }
    return Notification.Builder(context, SERVICE_CHANNEL)
        .setSmallIcon(R.drawable.ic_alert)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setContentTitle(title)
        .setContentText(message)
        .setStyle(Notification.BigTextStyle().bigText(message))
        .setContentIntent(openApp(context))
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setOngoing(true)
        .apply {
            if (state.keepActive) {
                val useAuto = PendingIntent.getService(context, 1, auto, FLAGS)
                // Android 14+ lets users swipe away an individual ongoing notification.
                setDeleteIntent(useAuto)
                addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(context, android.R.drawable.ic_menu_revert),
                        strings.getString(R.string.chat_use_auto), useAuto,
                    ).build()
                )
            }
            if (state.alerts) addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, android.R.drawable.ic_menu_close_clear_cancel),
                    strings.getString(if (state.keepActive) R.string.chat_stop_all else R.string.chat_stop),
                    PendingIntent.getService(context, 0, stop, FLAGS),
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
    val strings = context.localized().resources
    manager.createNotificationChannel(
        NotificationChannel(ALERT_CHANNEL, strings.getString(R.string.chat_channel_messages), NotificationManager.IMPORTANCE_DEFAULT)
    )
    val newMessage = strings.getString(R.string.chat_new_message)
    val generic = Notification.Builder(context, ALERT_CHANNEL)
        .setSmallIcon(R.drawable.ic_alert)
        .setContentTitle(strings.getString(R.string.app_name))
        .setContentText(newMessage)
        .build()
    val title = if (room.direct) message.author else strings.getString(R.string.chat_channel_message, message.author, room.title)
    val preview = message.text.lineSequence().firstOrNull().orEmpty().take(160).ifBlank {
        if (message.text.isBlank() && message.images.isEmpty()) strings.getString(R.string.chat_attachment) else newMessage
    }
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
    val strings = context.localized().resources
    manager.createNotificationChannel(
        NotificationChannel(CONNECTION_CHANNEL, strings.getString(R.string.chat_channel_connection), NotificationManager.IMPORTANCE_HIGH)
    )
    val message = strings.getString(R.string.chat_offline)
    val warning = Notification.Builder(context, CONNECTION_CHANNEL)
        .setSmallIcon(R.drawable.ic_alert)
        .setContentTitle(strings.getString(R.string.chat_connection_lost))
        .setContentText(message)
        .setStyle(Notification.BigTextStyle().bigText(message))
        .setContentIntent(openApp(context))
        .setCategory(Notification.CATEGORY_ERROR)
        .setOnlyAlertOnce(true)
        .setAutoCancel(true)
        .build()
    manager.notify(CONNECTION_ALERT_ID, warning)
}

/** Restore notification delivery after restart or upgrade, never a previous process's Active mode. */
class RestoreAlerts : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as FossSlackApp
        val state = app.controller.state.value
        if (!state.backgroundPolling) return
        if (!context.canShowListener()) {
            app.controller.stopListenerModes()
            return
        }
        try {
            context.startForegroundService(Intent(context, AlertService::class.java))
        } catch (_: IllegalStateException) {
            // Keep a scheduled catch-up until the next activity start can resume the listener.
            runCatching { app.pushJobs.recovery(true) }
        }
    }
}
