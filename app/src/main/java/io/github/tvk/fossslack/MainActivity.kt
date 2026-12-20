package io.github.tvk.fossslack

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*

class FossSlackApp : Application() {
    private val job = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    internal val store by lazy { SessionStore(this) }
    private val notifications get() = requireNotNull(getSystemService(NotificationManager::class.java))
    internal var media by mutableStateOf<WorkspaceMedia?>(null)
        private set
    private val schedule by lazy { AndroidStatusSchedule(this, store) }
    internal val pushJobs by lazy { PushJobs(this) }
    private val pushOperations = kotlinx.coroutines.sync.Mutex()
    internal var pushWindow: PushWindow? = null
        private set
    internal var cloud: CloudPush? = null
        set(value) {
            field = value
            pushWindow = value?.let { owner ->
                PushWindow(job,
                    fetch = { hints -> cloud !== owner || controller.pushWake(hints = hints) },
                    retry = { hint ->
                        if (cloud === owner && owner.state == PushState.VERIFIED) pushJobs.wake(hint)
                    },
                )
            }
        }

    private fun pushClient(session: Session): CloudPush {
        val provider = GmsRegistration(this, SLACK_SENDER)
        return CloudPush(
            job, session.teamId, SlackPushApi(SlackRpc(session)),
            available = { canShowMessages() && provider.available() },
            register = provider::register,
            workProfile = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    getSystemService(android.os.UserManager::class.java)?.isManagedProfile
                } else null
            },
            save = { store.savePush(session, it) },
            schedule = pushJobs::recovery,
            changed = ::pushChanged,
            operations = pushOperations,
            nativeSession = session.isNative,
        )
    }

    private fun pushChanged(value: PushState) {
        val previous = controller.state.value
        controller.pushState(value)
        // Android can deny a service start during background renewal. Keep a scheduled
        // catch-up until a foreground listener actually takes ownership of polling.
        if (previous.alerts && value != PushState.OFF && value != PushState.VERIFIED) {
            if (!value.enabled) runCatching { pushJobs.recovery(true) }
            if (previous.push == PushState.VERIFIED && !previous.keepActive && canShowListener()) {
                runCatching { startForegroundService(Intent(this, AlertService::class.java)) }
            }
        }
    }

    internal val controller: Controller by lazy {
        Controller(
            job,
            post = { room, msg -> postAlert(this, room, msg) },
            clear = {
                cloud?.disable()
                cloud = null
                pushJobs.recovery(false)
                media = null
                schedule.clear()
                store.clear()
                notifications.cancelAll()
            },
            stopPush = {
                cloud?.disable()
                pushJobs.recovery(false)
            },
            rememberAlerts = { store.alerts = it },
            clearAlert = { notifications.cancel(it, ALERT_ID) },
            createAlerts = { store.alertTracker() },
            schedule = schedule,
            rememberRealTime = { store.realTime = it },
            rememberActive = store::saveActive,
            isFavorite = { account, id -> store.favorite(account, id) },
            rememberFavorite = { account, id, enabled -> store.setFavorite(account, id, enabled) },
            loadFavoriteOrder = { account, ids -> store.favoriteOrder(account, ids) },
            rememberFavoriteOrder = { account, ids -> store.setFavoriteOrder(account, ids) },
            archive = Archive(store::roomPreference, store::setRoomPreference),
        )
    }

    override fun onCreate() {
        super.onCreate()
        store.endPreviousActiveSession()
        runCatching { store.load() }.fold(
            onSuccess = { session ->
                cloud = session?.let(::pushClient)
                val push = if (session != null && store.alerts) {
                    cloud?.restore(store.loadPush(session)) ?: PushState.OFF
                } else PushState.OFF
                controller.restore(session?.let(::client), store.alerts, store.realTime,
                    push = push, warnOnDisconnect = store.warnOnDisconnect)
                if (store.alerts && push != PushState.OFF && !push.enabled) runCatching { pushJobs.recovery(true) }
            },
            onFailure = {
                controller.logout()
                controller.error(UiError(R.string.error_workspace))
            },
        )
    }

    private fun prepareClient(session: Session): Pair<SlackClient, WorkspaceMedia> {
        val rpc = SlackRpc(session)
        val client = SlackClient(
            rpc, connection = SlackPresence(session), notificationPrefs = SlackNotificationPrefs(rpc),
            nativeDirectory = session.isNative,
        )
        return client to WorkspaceMedia(SlackMedia(session), rpc)
    }

    private fun client(session: Session) = prepareClient(session).also { media = it.second }.first

    internal suspend fun connect(session: Session): LoginProblem? {
        val (client, pictures) = prepareClient(session)
        // Validate Slack's new session before replacing an account that's still working.
        try {
            val candidate = client.account()
            val active = controller.state.value.account
            if (active != null && active.teamId == candidate.teamId && active.userId == candidate.userId) {
                val previous = withContext(Dispatchers.IO) { runCatching { store.load() }.getOrNull() }
                if (previous != null && previous.canKeepFor(session, candidate) { SlackClient(SlackRpc(previous)).account() }
                    && controller.state.value.account == active
                ) return null
            }
            currentCoroutineContext().ensureActive()
        } catch (e: SlackError) {
            val message = when (e.code) {
                "offline" -> R.string.error_offline
                "ratelimited" -> R.string.login_rate_limited
                "wrong_workspace" -> R.string.login_wrong_workspace
                else -> R.string.login_auth_failed
            }
            return LoginProblem(message, (e as? LoginError)?.diagnostic ?: LoginDiagnostic(LoginStage.SESSION, e.code))
        }
        try {
            store.save(session)
        } catch (_: Exception) {
            return LoginProblem(R.string.error_keystore, LoginDiagnostic(LoginStage.STORAGE, "save_failed"))
        }
        cloud?.disable()
        pushJobs.recovery(false)
        cloud = pushClient(session)
        schedule.clear()
        notifications.cancelAll()
        media = pictures
        controller.restore(client)
        return null
    }
}

class MainActivity : ComponentActivity(), Actions {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(newBase.localized())

    private val app get() = application as FossSlackApp
    private val controller get() = app.controller
    private var signingIn by mutableStateOf(false)
    private var selectedAccountId: String? = null
    private var requestedMethod = DeliveryMethod.CLOUD
    private var requestingPermission = false
    private var requestActive = false
    private var activeMinutes: Int? = null
    private var resumedSinceStart = false
    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(), ::notificationPermissionResult,
    )

    internal fun notificationPermissionResult(allowed: Boolean) {
        requestingPermission = false
        if (allowed) applyBackgroundRequest()
        else {
            if (!requestActive && !controller.state.value.alerts) app.store.alerts = false
            controller.error(UiError(R.string.error_permissions))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedMethod = DeliveryMethod.entries.find { it.name == savedInstanceState?.getString("requestedMethod") }
            ?: DeliveryMethod.CLOUD
        requestingPermission = savedInstanceState?.getBoolean("requestingPermission") == true
        requestActive = savedInstanceState?.getBoolean("requestActive") == true
        activeMinutes = savedInstanceState?.getInt("activeMinutes")?.takeIf { it > 0 }
        signingIn = savedInstanceState?.getBoolean("signIn") == true
        val appearance = ThemePreference(this)
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        applyWindowTheme(!signingIn && appearance.mode.isDark(systemDark))
        if (savedInstanceState == null) handleNotification(intent)
        lifecycleScope.launch {
            val power = getSystemService(PowerManager::class.java)
            val keyguard = getSystemService(KeyguardManager::class.java)
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                controller.watchFocus {
                    !signingIn && hasWindowFocus() && power?.isInteractive == true &&
                        keyguard?.isKeyguardLocked == false
                }
            }
        }
        setContent {
            val state by controller.state.collectAsStateWithLifecycle()
            val account = state.account
            LaunchedEffect(account?.teamId, account?.userId, signingIn) {
                if (account != null && !signingIn && app.cloud != null) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                        if (!requestingPermission && controller.state.value.account == account) {
                            val initial = app.store.initialDelivery(account, controller.state.value.push)
                            controller.warnOnDisconnect(app.store.warnOnDisconnect)
                            if (initial != null) requestAlerts(initial)
                        }
                    }
                }
            }
            val dark = appearance.mode.isDark(isSystemInDarkTheme())
            // Slack's workspace form and web sign-in always have a light surface.
            DisposableEffect(signingIn, dark) {
                applyWindowTheme(!signingIn && dark)
                onDispose {}
            }
            if (signingIn) {
                SignIn(
                    initialAccountId = selectedAccountId,
                    onCancel = ::closeLogin,
                    connect = app::connect,
                    onSuccess = { saveError ->
                        if (saveError) controller.error(UiError(R.string.login_save_failed))
                        closeLogin()
                    },
                )
            } else {
                ProvideMedia(app.media) { FossSlackScreen(state, this, appearance) }
            }
        }
    }

    private fun applyWindowTheme(dark: Boolean) {
        window.setBackgroundDrawable(ColorDrawable(appColors(dark).background.toArgb()))
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
        else SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("signIn", signingIn)
        outState.putString("requestedMethod", requestedMethod.name)
        outState.putBoolean("requestingPermission", requestingPermission)
        outState.putBoolean("requestActive", requestActive)
        activeMinutes?.let { outState.putInt("activeMinutes", it) }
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
            ?.let { room ->
                val parent = intent.getStringExtra("thread")?.takeIf { it.matches(Regex("[0-9]{1,14}([.][0-9]{1,9})?")) }
                controller.fromNotification(room, parent)
            }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        userInteraction()
    }

    override fun userInteraction() = controller.userInteraction()

    override fun onStart() {
        super.onStart()
        resumedSinceStart = false
        controller.foreground(true)
        if (controller.state.value.needsService) startListener()
    }

    override fun onResume() {
        super.onResume()
        // A temporary overlay can pause the activity without stopping it. A full
        // restart already reports foreground entry in onStart.
        if (resumedSinceStart && !signingIn) controller.reportFocus()
        resumedSinceStart = true
    }

    override fun onStop() {
        controller.foreground(false)
        super.onStop()
    }

    private fun applyBackgroundRequest() {
        if (!requestActive && !canShowMessages()) {
            if (!controller.state.value.alerts) app.store.alerts = false
            controller.error(UiError(R.string.error_messages_channel))
            return
        }
        val listener = canShowListener()
        if (!listener && (requestActive || requestedMethod != DeliveryMethod.CLOUD)) {
            if (!requestActive && !controller.state.value.alerts) app.store.alerts = false
            controller.error(UiError(R.string.error_channel))
            return
        }
        if (requestActive) {
            controller.setPresence(Presence.ACTIVE, activeMinutes, ::startListener)
        } else {
            app.store.preferredDelivery = requestedMethod
            controller.enableAlerts()
            controller.realTime(requestedMethod == DeliveryMethod.WEBSOCKETS)
            if (requestedMethod == DeliveryMethod.CLOUD) cloudPush(true)
            if (listener && controller.state.value.needsService) startListener()
        }
    }

    private fun startListener() {
        if (!canShowListener()) {
            controller.stopListenerModes()
            controller.error(UiError(R.string.error_channel))
            return
        }
        try {
            startForegroundService(Intent(this, AlertService::class.java))
        } catch (_: IllegalStateException) {
            controller.stopListenerModes()
            controller.error(UiError(R.string.error_service))
        }
    }

    override fun testPush() {
        val push = app.cloud ?: return
        if (!canShowMessages()) {
            controller.deliveryTest(DeliveryTest.BLOCKED)
            return
        }
        val ticket = push.reserveTest() ?: run {
            if (controller.state.value.deliveryTest !in setOf(DeliveryTest.COUNTDOWN, DeliveryTest.WAITING)) {
                controller.deliveryTest(DeliveryTest.FAILED)
            }
            return
        }
        controller.deliveryTest(DeliveryTest.COUNTDOWN)
        try {
            startForegroundService(Intent(this, PushTestService::class.java).putExtra("ticket", ticket))
        } catch (_: RuntimeException) {
            push.cancelTest(ticket)
            controller.deliveryTest(DeliveryTest.FAILED)
        }
    }

    override fun cloudPush(enabled: Boolean) {
        if (!controller.state.value.alerts) return
        if (enabled) {
            if (!canShowMessages()) {
                controller.error(UiError(R.string.error_messages_channel))
                return
            }
            app.store.preferredDelivery = DeliveryMethod.CLOUD
            app.cloud?.enable() ?: controller.pushState(PushState.UNAVAILABLE)
        } else {
            // Confirm the replacement listener can start before removing a working push registration.
            if (controller.state.value.push == PushState.VERIFIED && !canShowListener()) {
                controller.error(UiError(R.string.error_channel))
                return
            }
            app.cloud?.disable()
            if (controller.state.value.needsService) startListener()
        }
    }

    override fun realTime(enabled: Boolean) {
        if (enabled) requestAlerts(DeliveryMethod.WEBSOCKETS)
        else if (!controller.state.value.push.enabled) {
            app.store.preferredDelivery = DeliveryMethod.POLLING
            controller.realTime(false)
        }
    }

    override fun warnOnDisconnect(enabled: Boolean) {
        app.store.warnOnDisconnect = enabled
        controller.warnOnDisconnect(enabled)
    }

    override fun toggleFavorite(room: Room) = controller.toggleFavorite(room)
    override fun setNotifyMode(room: Room, mode: NotifyMode?) = controller.setNotifyMode(room, mode)
    override fun moveFavorite(roomId: String, beforeId: String?) = controller.moveFavorite(roomId, beforeId)

    override fun alerts(enabled: Boolean) {
        if (enabled) requestAlerts(app.store.preferredDelivery) else controller.disableAlerts()
    }

    private fun requestAlerts(method: DeliveryMethod = DeliveryMethod.CLOUD, active: Boolean = false) {
        if (requestingPermission) return
        requestedMethod = method
        requestActive = active
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestingPermission = true
            requestPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else applyBackgroundRequest()
    }

    override fun loadStatus() = controller.loadStatus()
    override fun loadStatusPresets() = controller.loadStatusPresets()
    override fun saveStatus(status: ProfileStatus, startsAt: Long) = controller.saveStatus(status, startsAt)
    override fun cancelScheduledStatus() = controller.cancelScheduledStatus()
    private fun closeLogin() {
        signingIn = false
        selectedAccountId = null
    }

    override suspend fun savedAccounts() = withContext(Dispatchers.IO) { SavedAccounts(app).list() }

    override suspend fun forgetAccount(id: String) = withContext(Dispatchers.IO) { SavedAccounts(app).forget(id) }

    override fun switchAccount(id: String) {
        selectedAccountId = id
        signingIn = true
    }

    override fun login() {
        selectedAccountId = null
        signingIn = true
    }

    override fun logout() = controller.logout()
    override fun discovery(account: Account) = controller.discovery(account)
    override fun open(room: Room) = controller.open(room)
    override fun openThread(message: Message) = controller.openThread(message)
    override fun startDirect(contact: Contact) = controller.startDirect(contact)
    override fun back() = controller.back()
    override fun refresh() = controller.refresh()
    override fun draft(text: String) {
        userInteraction() // Soft keyboard input may not dispatch a key event.
        controller.draft(text)
    }
    override fun addAttachments(files: List<UploadAttachment>) = controller.addAttachments(files)
    override fun removeAttachment(file: UploadAttachment) = controller.removeAttachment(file)
    override fun send() = controller.send()
    override fun changeMessage(message: Message, action: MessageAction) = controller.changeMessage(message, action)
    override fun confirmCommand(command: SlashCommand) = controller.confirmCommand(command)
    override fun dismissCommand() = controller.dismissCommand()
    override fun setPresence(value: Presence, activeMinutes: Int?) {
        this.activeMinutes = activeMinutes
        if (value == Presence.ACTIVE) requestAlerts(active = true)
        else controller.setPresence(value)
    }
    override fun dismissError() = controller.error(null)
}
