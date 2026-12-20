package io.github.tvk.fossslack

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.view.ViewGroup.LayoutParams
import android.webkit.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal fun loginUrl(workspace: String): String? {
    val name = workspace.trim().lowercase().removePrefix("https://").removeSuffix("/").removeSuffix(".slack.com")
    if (name.isBlank()) return if (workspace.isBlank()) "https://slack.com/signin" else null
    if (!name.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))) return null
    // Slack's workspace redirect offers password sign-in where enabled.
    // The plain /signin URL can silently fall back to the email-code-only page.
    return "https://$name.slack.com/ssb/redirect?entry_point=signin"
}

internal fun isSlackPage(url: String): Boolean = runCatching {
    val uri = java.net.URI(url)
    val host = uri.host ?: return false
    uri.scheme == "https" && uri.port in listOf(-1, 443) && uri.rawUserInfo == null &&
        (host == "slack.com" || host.endsWith(".slack.com"))
}.getOrDefault(false)

internal fun isClientPage(url: String) = isSlackPage(url) &&
    java.net.URI(url).let { it.host == "app.slack.com" && it.path.startsWith("/client/") }

// Read only the workspace opened by this sign-in in FossSlack's private WebView.
// No JavascriptInterface, password fields, other browser profiles or files are involved.
private const val CONNECT = """
(() => {
    if (location.origin !== "https://app.slack.com" || !location.pathname.startsWith("/client")) return null;
    const id = location.pathname.split("/")[2];
    if (!/^T[A-Z0-9]+$/.test(id)) return null;
    const team = JSON.parse(localStorage.getItem("localConfig_v2") || "{}").teams?.[id];
    return team?.token ? {team:id, token:team.token} : null;
})()
"""

@SuppressLint("SetJavaScriptEnabled")
internal fun loginBrowser(context: Context): WebView = WebView(context).apply {
    // Compose fills the screen, but WebView also uses its own layout parameters
    // to size the HTML viewport. WRAP_CONTENT can collapse Slack’s form to zero height.
    layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    isFocusable = true
    isFocusableInTouchMode = true
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    settings.setSupportMultipleWindows(false)
    settings.setSupportZoom(true)
    settings.builtInZoomControls = true
    settings.displayZoomControls = false
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    // Request Slack's browser client instead of an Android store handoff.
    val engine = settings.userAgentString.substringAfter("Chrome/").substringBefore(" ")
    settings.userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$engine Safari/537.36"
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
}

@Composable
internal fun SignIn(
    initialAccountId: String?,
    onCancel: () -> Unit, connect: suspend (Session) -> LoginProblem?, onSuccess: (saveError: Boolean) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val vault = remember { SavedAccounts(context) }
    val sessionStore = remember { SessionStore(context) }
    val scope = rememberCoroutineScope()
    var start by remember { mutableStateOf<String?>(null) }
    var assistant by remember { mutableStateOf<LoginAutofill?>(null) }
    var requestedSave by remember { mutableStateOf<LoginDetails?>(null) }
    var accounts by remember { mutableStateOf(emptyList<SavedAccount>()) }
    var selectedId by remember { mutableStateOf(initialAccountId) }
    var waitingForSelection by remember { mutableStateOf(initialAccountId != null) }
    var unavailable by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    fun updateAccounts(edit: () -> Unit = {}) {
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { edit(); vault.list() } }
            unavailable = result.isFailure
            accounts = result.getOrDefault(emptyList())
            waitingForSelection = false
        }
    }
    LaunchedEffect(Unit) { updateAccounts() }
    DisposableEffect(Unit) { onDispose { sessionStore.clearBrowser() } }
    var view by remember { mutableStateOf<WebView?>(null) }
    var host by remember { mutableStateOf("") }
    var issue by remember { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    var complete by remember { mutableStateOf(false) }
    // Both routes must activate the new workspace before saving any requested sign-in details.
    suspend fun finish(session: Session, save: LoginDetails?): LoginProblem? {
        complete = true
        val failure = connect(session)
        if (failure != null) {
            complete = false
            return failure
        }
        assistant = null
        requestedSave = null
        val failed = save != null && withContext(Dispatchers.IO) {
            runCatching { vault.save(save) }.isFailure
        }
        onSuccess(failed)
        return null
    }
    val back = {
        if (complete) Unit else if (start == null) onCancel() else {
            sessionStore.clearBrowser()
            start = null
            requestedSave = null
            assistant = null
            issue = null
            opening = false
            view = null
        }
    }
    BackHandler { back() }
    MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xff006c5b))) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    TextButton(enabled = !complete, onClick = back) { Text(stringResource(R.string.chat_back)) }
                    Text(if (start == null) stringResource(R.string.chat_sign_in_to_slack) else host,
                        style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (start != null) TextButton(enabled = !complete, onClick = { issue = null; view?.reload() }) {
                        Text(stringResource(R.string.chat_reload))
                    }
                }
                issue?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
                val url = start
                if (url == null) {
                    if (unavailable) {
                        Text(stringResource(R.string.login_accounts_unavailable), Modifier.padding(horizontal = 16.dp))
                        TextButton(onClick = { reset = true }) { Text(stringResource(R.string.login_forget_all)) }
                    }
                    if (reset) AlertDialog(
                        onDismissRequest = { reset = false },
                        text = { Text(stringResource(R.string.login_confirm_forget_all)) },
                        confirmButton = {
                            TextButton(onClick = { reset = false; updateAccounts { vault.forgetAll() } }) {
                                Text(stringResource(R.string.login_forget_all))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { reset = false }) { Text(stringResource(R.string.cancel)) }
                        },
                    )
                    // Resolve the selection against the current vault before the first editable frame.
                    if (waitingForSelection) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else LoginEntry(
                        accounts, initialAccount = accounts.firstOrNull { it.id == selectedId },
                        load = vault::read, forget = { id -> updateAccounts { vault.forget(id) } },
                        authenticated = ::finish,
                        web = { details, save ->
                            val destination = loginUrl(details.workspace)
                            if (destination != null) {
                                // Back from a web challenge must not submit the saved account again.
                                selectedId = null
                                assistant = LoginAutofill(details)
                                requestedSave = details.takeIf { save }
                                start = destination
                            }
                        },
                    )
                } else {
                    if (loading || complete) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Box(Modifier.fillMaxSize()) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { context ->
                                loginBrowser(context).apply {
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                                            // Keep the successful sign-in on this device when Slack
                                            // offers to launch the official desktop application.
                                            if (request.url.scheme == "slack") return true
                                            val blocked = !isSlackPage(request.url.toString())
                                            if (blocked && request.isForMainFrame) {
                                                issue = R.string.error_external
                                            }
                                            return blocked && request.isForMainFrame
                                        }

                                        override fun onPageStarted(v: WebView, address: String, icon: Bitmap?) {
                                            loading = true
                                            opening = isLaunchPage(address)
                                            host = Uri.parse(address).host.orEmpty()
                                            issue = null
                                        }

                                        override fun onPageFinished(v: WebView, address: String) {
                                            loading = false
                                            opening = isLaunchPage(v.url.orEmpty())
                                        }

                                        override fun onReceivedError(v: WebView, request: WebResourceRequest, error: WebResourceError) {
                                            if (request.isForMainFrame) issue = R.string.error_reload
                                        }
                                    }
                                    view = this
                                    loadUrl(url)
                                }
                            },
                            onRelease = { it.stopLoading(); it.clearHistory(); it.clearCache(true); it.destroy() },
                        )
                        if (opening && issue == null) {
                            Surface(Modifier.fillMaxSize()) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    CircularProgressIndicator()
                                    Spacer(Modifier.height(16.dp))
                                    Text(stringResource(R.string.chat_opening_workspace))
                                }
                            }
                            // If Slack changes the handoff page, leave its controls available.
                            LaunchedEffect(Unit) { delay(6_000); opening = false }
                        }
                    }
                    LaunchedEffect(view) {
                        val browser = view ?: return@LaunchedEffect
                        var attempts = 0
                        while (isActive) {
                            delay(650)
                            if (complete || (issue != null && issue != R.string.error_open) || view !== browser) continue
                            val address = browser.url.orEmpty()
                            if (isSlackPage(address) && !isClientPage(address)) {
                                browser.evaluateJavascript(DECLINE_OPTIONAL_COOKIES, null)
                                if (!loading) assistant?.advance(browser)
                            }
                            if (isLaunchPage(address) && opening) {
                                browser.evaluateJavascript(OPEN_WEB_CLIENT, null)
                                continue
                            }
                            if (!isClientPage(address)) continue
                            if (++attempts == 45) issue = R.string.error_open
                            browser.evaluateJavascript(CONNECT) { output ->
                                if (view !== browser || complete || !isClientPage(browser.url.orEmpty())) return@evaluateJavascript
                                val session = runCatching {
                                    val obj = Json.parseToJsonElement(output).jsonObject
                                    val cookie = CookieManager.getInstance().getCookie("https://slack.com/")
                                        ?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("d=") }
                                        ?: return@evaluateJavascript
                                    Session(obj.getValue("token").jsonPrimitive.content, obj.getValue("team").jsonPrimitive.content, cookie)
                                }.getOrNull() ?: return@evaluateJavascript
                                scope.launch {
                                    if (view === browser && !complete) issue = finish(session, requestedSave)?.message
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class LoginFailure(val problem: LoginProblem, val webDetails: LoginDetails)
private class Verification(val details: LoginDetails, val save: Boolean, val challenge: PinChallenge)

private fun loginError(code: String): Int = when (code) {
    "offline" -> R.string.error_offline
    "ratelimited" -> R.string.login_rate_limited
    "wrong_workspace" -> R.string.login_wrong_workspace
    "team_not_found" -> R.string.login_unknown_workspace
    "invalid_auth" -> R.string.login_invalid_auth
    "web_signin_required" -> R.string.login_web_required
    "two_factor_setup_required" -> R.string.login_setup_required
    "password_reset_required" -> R.string.login_password_reset
    "account_inactive" -> R.string.login_inactive
    "unavailable" -> R.string.login_temporarily_unavailable
    "login_declined" -> R.string.login_declined
    "bad_reply" -> R.string.login_bad_reply
    "no_session" -> R.string.login_no_session
    "http_error" -> R.string.login_http_error
    else -> R.string.login_unexpected
}

/** One direct attempt per user action. A web challenge gets only the workspace and email. */
@Composable
internal fun LoginEntry(
    accounts: List<SavedAccount>, load: (String) -> LoginDetails?, forget: (String) -> Unit,
    authenticated: suspend (Session, LoginDetails?) -> LoginProblem?, web: (LoginDetails, Boolean) -> Unit,
    initialAccount: SavedAccount? = null,
    passwordLogin: suspend (LoginDetails) -> Session = { SlackPasswordLogin().signIn(it) },
    verifyPin: suspend (LoginDetails, PinChallenge, String) -> Session = { details, challenge, pin ->
        SlackPasswordLogin().verify(details, challenge, pin)
    },
) {
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<LoginFailure?>(null) }
    var resetPassword by remember { mutableIntStateOf(0) }
    // Keep an incomplete login only in memory. It is never a session or a saved sign-in.
    var verification by remember { mutableStateOf<Verification?>(null) }
    var pinError by remember { mutableStateOf(false) }

    fun attempt(details: LoginDetails, save: Boolean, login: suspend () -> Session) {
        if (pending || failure != null) return
        pending = true
        pinError = false
        scope.launch {
            try {
                val session = withContext(Dispatchers.IO) { login() }
                verification = null
                authenticated(session, details.takeIf { save })?.let {
                    failure = LoginFailure(it, LoginDetails(details.workspace, details.email))
                }
            } catch (challenge: PinChallenge) {
                verification = Verification(details, save, challenge)
            } catch (e: SlackError) {
                if (e.code == "web_challenge" || (e.code == "web_signin_required" && initialAccount != null)) {
                    verification = null
                    web(LoginDetails(details.workspace, details.email), false)
                } else if (e.code == "invalid_pin" && verification != null) {
                    pinError = true
                } else {
                    val stage = if (verification == null) LoginStage.PASSWORD else LoginStage.VERIFICATION
                    val diagnostic = (e as? LoginError)?.diagnostic ?: LoginDiagnostic(stage, e.code)
                    verification = null
                    if (e.code == "invalid_auth" || e.code == "login_declined") resetPassword++
                    failure = LoginFailure(
                        LoginProblem(loginError(e.code), diagnostic), LoginDetails(details.workspace, details.email),
                    )
                }
            } finally {
                pending = false
            }
        }
    }

    if (pending && verification == null && initialAccount == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    LoginForm(accounts, load = load, forget = forget, submitting = pending, resetPassword = resetPassword,
        initialAccount = initialAccount,
        submit = { details, save ->
            if (pending || failure != null || verification != null) return@LoginForm
            if (details.password.isEmpty()) web(details, save)
            else attempt(details, save) { passwordLogin(details) }
        },
    )
    verification?.let { step ->
        VerificationDialog(
            method = step.challenge.method, pending = pending, invalid = pinError,
            submit = { pin ->
                attempt(step.details, step.save) { verifyPin(step.details, step.challenge, pin) }
            },
            cancel = { verification = null },
            web = {
                verification = null
                web(LoginDetails(step.details.workspace, step.details.email), false)
            },
        )
    }
    failure?.let { (problem, webDetails) ->
        AlertDialog(
            onDismissRequest = { failure = null },
            title = { Text(stringResource(R.string.login_direct_failed)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(problem.message))
                    LoginDiagnosticView(problem.diagnostic)
                    Text(stringResource(R.string.login_no_resend), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { failure = null; web(webDetails, false) },
                    modifier = Modifier.testTag("login-fallback-web"),
                ) { Text(stringResource(R.string.chat_continue_to_slack)) }
            },
            dismissButton = {
                TextButton(onClick = { failure = null }, modifier = Modifier.testTag("login-fallback-cancel")) {
                    Text(stringResource(R.string.login_edit))
                }
            },
        )
    }
}
