package io.github.tvk.fossslack

import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BrowserHandoffDeviceTest {
    @get:Rule val ui = createComposeRule()
    private lateinit var browser: WebView
    private var page = 0

    @Before fun mountOfflineBrowser() {
        ui.setContent {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    loginBrowser(context).apply {
                        settings.blockNetworkLoads = true
                        browser = this
                    }
                },
                onRelease = { it.destroy() },
            )
        }
    }

    @Test fun clicksOnlyTheBrowserControlAndOnlyOnce() {
        checkPage(
            """
                <a id="desktop" href="slack://open">Open Slack</a>
                <button id="consent">Allow</button>
                <button id="identity">Sign in</button>
                <a id="hidden" hidden href="/messages">Browser</a>
                <button disabled data-qa="open_in_browser">Disabled</button>
                <button aria-disabled="true" data-qa="open_in_browser">Unavailable</button>
                <button id="browser"> Use Slack in your browser </button>
            """,
            shouldOpen = true,
        )
    }

    @Test fun recognizesTranslatedBrowserControlsWithoutEnglishText() {
        checkPage("""<a id="browser" href="/messages/">Im Browser öffnen</a>""", true)
        checkPage("""<a id="browser" href="https://app.slack.com/client/T1/C2">Dans le navigateur</a>""", true)
        checkPage("""<button id="browser" data-qa="open_in_browser">En el navegador</button>""", true)
    }

    @Test fun refusesAmbiguousControlsAndUnrelatedActions() {
        checkPage("""<a href="/messages">Browser</a><button data-qa="open_in_browser">Open</button>""")
        checkPage("""<button>Sign in</button><a href="/oauth/authorize">Allow</a>""")
    }

    @Test fun rechecksTheDocumentLocationBeforeClicking() {
        for (url in listOf(
            "https://example.slack.com.invalid/ssb/redirect",
            "https://example.slack.com:8443/ssb/redirect",
            "https://app.slack.com/ssb/redirect",
            "https://example.slack.com/signin",
        )) {
            checkPage("""<a id="browser" href="/messages">Browser</a>""", url = url)
        }
    }

    @Test fun browserLabelCannotAuthorizeAnUnsafeDestination() {
        // Check separately so two incorrectly accepted links cannot hide behind ambiguity.
        for (href in listOf(
            "https://app.slack.com.invalid/client/T1",
            "https://wrong-user@app.slack.com/client/T1",
            "https://example.slack.com@outside.invalid/messages",
            "javascript:void(0)",
            "slack://open",
        )) {
            checkPage("""<a id="browser" href="$href" data-qa="open_in_browser">Use Slack in your browser</a>""")
        }
    }

    @Test fun declinesOnlyExplicitOptionalCookiesOnce() {
        val controls = """<button id="accept">ACCEPT ALL COOKIES</button>
            <button id="privacy">Cookie preferences</button><button id="continue">Sign in</button>
            <button id="onetrust-reject-all-handler">Alle ablehnen</button>"""
        checkPage(controls, true, script = DECLINE_OPTIONAL_COOKIES, clicked = "onetrust-reject-all-handler")
        checkPage("""<button id="decline">REJECT ALL COOKIES</button>""", true,
            script = DECLINE_OPTIONAL_COOKIES, clicked = "decline")
        checkPage(controls, url = "https://app.slack.com/client/T1", script = DECLINE_OPTIONAL_COOKIES)
        checkPage(controls, url = "https://slack.com.invalid/signin", script = DECLINE_OPTIONAL_COOKIES)
        checkPage("""<button>Accept</button><button>Reject</button><button>Sign In</button>
            <form><button>Reject all cookies</button></form><button hidden>Reject all cookies</button>""",
            script = DECLINE_OPTIONAL_COOKIES)
        checkPage(controls + "<button>Reject all cookies</button>", script = DECLINE_OPTIONAL_COOKIES)
    }

    private fun checkPage(
        controls: String,
        shouldOpen: Boolean = false,
        url: String = "https://example.slack.com/ssb/redirect",
        script: String = OPEN_WEB_CLIENT,
        clicked: String = "browser",
    ) {
        val id = ++page
        val html = """
            <!doctype html>
            <body data-fixture="$id">
              $controls
              <script>
                window.clicks = [];
                document.addEventListener("click", event => {
                  event.preventDefault();
                  window.clicks.push(event.target.id || "unexpected");
                }, true);
              </script>
            </body>
        """
        ui.runOnUiThread { browser.loadDataWithBaseURL(url, html, "text/html", "UTF-8", null) }
        // Distinguish same-URL reloads and require a laid-out DOM even for negative cases.
        ui.waitUntil(15_000) {
            evaluate("""
                document.readyState === 'complete' && document.body.dataset.fixture === '$id' &&
                Array.isArray(window.clicks) && document.body.firstElementChild.getClientRects().length > 0
            """) == "true"
        }
        val description = "$url $controls"
        assertEquals(description, "true", evaluate("location.href === '$url'"))
        assertEquals(description, shouldOpen.toString(), evaluate(script))
        assertEquals(description, "false", evaluate(script))
        assertEquals(description, if (shouldOpen) """["$clicked"]""" else "[]", evaluate("window.clicks"))
    }

    private fun evaluate(script: String): String {
        val result = CompletableFuture<String>()
        ui.runOnUiThread { browser.evaluateJavascript(script) { result.complete(it ?: "null") } }
        return result.get(5, TimeUnit.SECONDS)
    }
}
