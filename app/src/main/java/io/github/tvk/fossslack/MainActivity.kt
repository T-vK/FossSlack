package io.github.tvk.fossslack

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*

class FossSlackApp : Application() {
    private val job = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store by lazy { SessionStore(this) }
    private val notifications get() = requireNotNull(getSystemService(NotificationManager::class.java))
    internal var media by mutableStateOf<WorkspaceMedia?>(null)
        private set
    private val schedule by lazy { AndroidStatusSchedule(this, store) }
    internal val controller by lazy {
        Controller(
            job,
            post = { room, msg -> postAlert(this, room, msg) },
            clear = { media = null; schedule.clear(); store.clear(); notifications.cancelAll() },
            rememberAlerts = { store.alerts = it },
            clearAlert = { notifications.cancel(it, ALERT_ID) },
            createAlerts = { store.alertTracker() },
            schedule = schedule,
        )
    }

    override fun onCreate() {
        super.onCreate()
        runCatching { store.load() }.fold(
            onSuccess = { controller.restore(it?.let(::client), store.alerts) },
            onFailure = {
                controller.logout()
                controller.error("Couldn’t open the saved workspace. Sign in again.")
            },
        )
    }

    private fun client(session: Session): SlackClient {
        val rpc = SlackRpc(session)
        media = WorkspaceMedia(SlackMedia(session), rpc)
        return SlackClient(rpc, connection = SlackPresence(session))
    }

    internal fun connect(session: Session) {
        try {
            store.save(session)
            store.clearBrowser()
            controller.restore(client(session))
        } catch (_: Exception) {
            controller.logout()
            controller.error("Couldn’t save your session in the device keystore.")
        }
    }
}

class MainActivity : ComponentActivity(), Actions {
    private val app get() = application as FossSlackApp
    private val controller get() = app.controller
    private var signingIn by mutableStateOf(false)
    private val requestPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) startAlerts() else controller.error("Allow notifications in Android settings to receive alerts.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        signingIn = savedInstanceState?.getBoolean("signIn") == true
        if (savedInstanceState == null) handleNotification(intent)
        setContent {
            val state by controller.state.collectAsStateWithLifecycle()
            if (signingIn) {
                DisposableEffect(Unit) {
                    // The workspace form and Slack's web sign-in share a light surface
                    // even when the rest of the app follows the system's dark theme.
                    val light = SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
                    enableEdgeToEdge(statusBarStyle = light, navigationBarStyle = light)
                    onDispose { enableEdgeToEdge() }
                }
                SignIn(onCancel = { signingIn = false; controller.logout() }, onSuccess = {
                    signingIn = false
                    app.connect(it)
                })
            } else {
                ProvideMedia(app.media) { FossSlackScreen(state, this) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("signIn", signingIn)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleNotification(intent)
    }

    private fun handleNotification(intent: Intent) {
        // Only our immutable notification intent targets the private activity.
        // Public launcher intents must never select or mark a conversation read.
        if (intent.component?.className != MainActivity::class.java.name) return
        intent.getStringExtra("room")?.takeIf { it.matches(Regex("[CDG][A-Z0-9]{1,32}")) }
            ?.let(controller::fromNotification)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        controller.userInteraction()
    }

    override fun onStart() {
        super.onStart()
        controller.foreground(true)
        if (controller.state.value.alerts) startAlerts()
    }

    override fun onStop() {
        controller.foreground(false)
        super.onStop()
    }

    private fun startAlerts() {
        if (getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != true) {
            controller.disableAlerts()
            controller.error("Notifications are disabled for FossSlack in Android settings.")
            return
        }
        try {
            controller.enableAlerts()
            startForegroundService(Intent(this, AlertService::class.java))
        } catch (_: IllegalStateException) {
            controller.disableAlerts()
            controller.error("Android couldn’t start the background listener. Try again with FossSlack open.")
        }
    }

    override fun alerts(enabled: Boolean) {
        if (!enabled) controller.disableAlerts()
        else if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else startAlerts()
    }

    override fun loadStatus() = controller.loadStatus()
    override fun saveStatus(status: ProfileStatus, startsAt: Long) = controller.saveStatus(status, startsAt)
    override fun cancelScheduledStatus() = controller.cancelScheduledStatus()
    override fun login() { signingIn = true }
    override fun logout() = controller.logout()
    override fun open(room: Room) = controller.open(room)
    override fun openThread(message: Message) = controller.openThread(message)
    override fun startDirect(contact: Contact) = controller.startDirect(contact)
    override fun back() = controller.back()
    override fun refresh() = controller.refresh()
    override fun draft(text: String) {
        controller.userInteraction() // Soft keyboard input may not dispatch a key event.
        controller.draft(text)
    }
    override fun send() = controller.send()
    override fun setPresence(value: Presence) = controller.setPresence(value)
    override fun dismissError() = controller.error(null)
}
