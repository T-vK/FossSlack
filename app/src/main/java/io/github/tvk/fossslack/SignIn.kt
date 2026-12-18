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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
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
internal fun SignIn(onCancel: () -> Unit, onSuccess: (Session) -> Unit) {
    var workspace by rememberSaveable { mutableStateOf("") }
    var start by rememberSaveable { mutableStateOf<String?>(null) }
    var view by remember { mutableStateOf<WebView?>(null) }
    var host by remember { mutableStateOf("") }
    var issue by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    var complete by remember { mutableStateOf(false) }
    val back = {
        if (start == null) onCancel() else {
            start = null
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
                    TextButton(onClick = back) { Text("Back") }
                    Text(if (start == null) "Sign in to Slack" else host,
                        style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    if (start != null) TextButton(onClick = { issue = null; view?.reload() }) { Text("Reload") }
                }
                issue?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp)) }
                val url = start
                if (url == null) {
                    val destination = loginUrl(workspace)
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        Text("Open your workspace", style = MaterialTheme.typography.headlineMedium)
                        Text("Sign in on Slack’s own page. FossSlack uses the workspace session on this device for messages, presence and alerts.")
                        OutlinedTextField(workspace, { workspace = it }, singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("workspace"),
                            label = { Text("Workspace URL (optional)") },
                            placeholder = { Text("example.slack.com") },
                            isError = destination == null,
                            supportingText = { Text(if (destination == null) "Enter a workspace name or Slack URL." else "Enter a workspace to use a password, or leave blank for email sign-in.") },
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, keyboardType = KeyboardType.Uri))
                        Button(onClick = { start = destination }, enabled = destination != null,
                            modifier = Modifier.fillMaxWidth().height(52.dp).testTag("continue")) { Text("Continue to Slack") }
                    }
                } else {
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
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
                                                issue = "This sign-in leaves slack.com. Please use Slack’s email sign-in."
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
                                            if (request.isForMainFrame) issue = "Could not reach Slack. Check the connection and reload."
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
                                    Text("Opening your workspace…")
                                }
                            }
                            // If Slack changes the handoff page, leave its controls available.
                            LaunchedEffect(Unit) { delay(6_000); opening = false }
                        }
                    }
                    LaunchedEffect(view) {
                        val browser = view ?: return@LaunchedEffect
                        var attempts = 0
                        while (!complete) {
                            delay(650)
                            val address = browser.url.orEmpty()
                            if (isSlackPage(address) && !isClientPage(address)) {
                                browser.evaluateJavascript(DECLINE_OPTIONAL_COOKIES, null)
                            }
                            if (isLaunchPage(address) && opening) {
                                browser.evaluateJavascript(OPEN_WEB_CLIENT, null)
                                continue
                            }
                            if (!isClientPage(address)) continue
                            if (++attempts == 45) issue = "Slack has not opened a workspace yet. Select one or reload."
                            browser.evaluateJavascript(CONNECT) { output ->
                                if (view !== browser || complete || !isClientPage(browser.url.orEmpty())) return@evaluateJavascript
                                val session = runCatching {
                                    val obj = Json.parseToJsonElement(output).jsonObject
                                    val cookie = CookieManager.getInstance().getCookie("https://slack.com/")
                                        ?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("d=") }
                                        ?: return@evaluateJavascript
                                    Session(obj.getValue("token").jsonPrimitive.content, obj.getValue("team").jsonPrimitive.content, cookie)
                                }.getOrNull() ?: return@evaluateJavascript
                                complete = true
                                onSuccess(session)
                            }
                        }
                    }
                }
            }
        }
    }
}
