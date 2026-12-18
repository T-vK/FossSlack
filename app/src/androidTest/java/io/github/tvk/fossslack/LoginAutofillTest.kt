package io.github.tvk.fossslack

import android.view.View
import android.webkit.WebView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Network-disabled, synthetic documents only. No account or password manager is involved. */
@RunWith(AndroidJUnit4::class)
class LoginAutofillTest {
    @get:Rule val ui = createComposeRule()
    private lateinit var browser: WebView
    private var page = 0

    @Before fun mount() {
        ui.setContent {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    loginBrowser(context).apply {
                        settings.blockNetworkLoads = true
                        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                        browser = this
                    }
                },
                onRelease = { it.destroy() },
            )
        }
    }

    @Test fun oneFormDispatchesInputAndSubmitsOnlyOnceEvenAfterRejection() {
        val flow = newFlow()
        load(EMAIL + PASSWORD)
        submitOnce(flow)
        assertEquals("true", js("eventsSeen.includes('email') && eventsSeen.includes('password')"))
        assertEquals("true", js("document.getElementById('email').value === '$ADDRESS'"))
        assertEquals("true", js("document.getElementById('password').value === ${JSONObject.quote(DUMMY)}"))
        // A failed sign-in may clear the fields or re-render the same form.
        load(EMAIL + PASSWORD)
        untouched(flow)
    }

    @Test fun emailAndPasswordCanAppearOnSuccessivePagesOfTheSameWorkspace() {
        val flow = newFlow()
        load(EMAIL, label = "Sign In with Email")
        submitOnce(flow)
        assertEquals("true", js("eventsSeen.includes('email') && document.getElementById('email').value === '$ADDRESS'"))
        load(PASSWORD)
        submitOnce(flow)
        assertEquals("true", js("eventsSeen.includes('password') && document.getElementById('password').value === ${JSONObject.quote(DUMMY)}"))
    }

    @Test fun choosesOnlyTheExplicitPasswordOptionOnceAndLeavesSsoAlone() {
        val flow = newFlow()
        load("""
            <input type="text" name="unrelated">
            <button type="button" id="sso">Sign in with SSO</button>
            <button type="button" id="password-choice">Sign in with a password instead</button>
            <button type="button" id="register">Create account</button>
        """)
        advanceSeveralTimes(flow)
        assertEquals("1", js("clicks"))
        assertEquals("\"password-choice\"", js("clickedId"))
        assertEquals("0", js("submits"))
        load(EMAIL + PASSWORD)
        submitOnce(flow)
    }

    @Test fun refusesAmbiguousAndOffsitePasswordChoices() {
        val button = """<button type="button">Sign in with a password instead</button>"""
        load("""<input type="text" name="unrelated">$button$button""")
        untouched(newFlow())
        load("""
            <input type="text" name="unrelated">
            <a href="https://outside.invalid/signin">Sign in with a password instead</a>
            <button type="button">Continue with SSO</button>
        """)
        untouched(newFlow())
        load("""<input type="text"><button>Sign in with a password instead</button>""",
            action = "https://outside.invalid/signin")
        untouched(newFlow())
    }

    @Test fun workspaceRedirectOffersAPasswordLinkThenASameOriginPostForm() {
        val flow = newFlow()
        val redir = "?redir=%2Fssb%2Fredirect%3Fentry_point%3Dsignin"
        val path = "/sign_in_with_password$redir"
        load(EMAIL + """<a id="password-choice" href="$path">sign in with a password instead</a>""",
            url = "https://example.slack.com/$redir", action = "/", label = "Sign In With Email")
        advanceSeveralTimes(flow)
        assertEquals("\"password-choice\"", js("clickedId"))
        assertEquals("0", js("submits"))
        load(EMAIL + PASSWORD.replace("current-password", "off"),
            url = "https://example.slack.com$path", action = path)
        submitOnce(flow)
    }

    @Test fun neverSendsAWorkspacePasswordToTheGenericSignInSite() {
        load(EMAIL + PASSWORD, url = "https://slack.com/signin")
        untouched(newFlow())
    }

    @Test fun neverOverwritesManualEditsOrHandlesVerificationCodes() {
        load(EMAIL.replace("<input", "<input value='other@example.invalid'") + PASSWORD)
        untouched(newFlow())
        load(EMAIL + PASSWORD.replace("<input", "<input value='manual-entry'"))
        untouched(newFlow())
        load(EMAIL + PASSWORD + """<input name="code" autocomplete="one-time-code" inputmode="numeric">""")
        untouched(newFlow())
    }

    @Test fun humanVerificationKeepsSubmissionUnderUserControl() {
        load(EMAIL + """
            <iframe title="reCAPTCHA" src="https://captcha.invalid/recaptcha/api2/anchor"
                srcdoc="<button>Verify</button>"></iframe>
        """, label = "Sign In with Email")
        advanceSeveralTimes(newFlow())
        assertEquals("0", js("submits"))
        assertEquals("0", js("clicks"))
        assertEquals("true", js("eventsSeen.every(id => id === 'email')"))
    }

    @Test fun rejectsOtherWorkspacesUnsafeOriginsAndForeignFormActionsBeforeFilling() {
        for (url in listOf(
            "https://other.slack.com/signin", "https://example.slack.com.invalid/signin",
            "https://example.slack.com:8443/signin", "http://example.slack.com/signin",
        )) {
            load(EMAIL + PASSWORD, url = url)
            untouched(newFlow())
        }
        load(EMAIL + PASSWORD, action = "https://outside.invalid/signin")
        untouched(newFlow())
    }

    @Test fun passwordResetIsNeverAnEligibleSignIn() {
        load(EMAIL + PASSWORD, url = "https://example.slack.com/reset")
        untouched(newFlow())
        load(EMAIL + PASSWORD.replace("current-password", "new-password"), label = "Reset password")
        untouched(newFlow())
    }

    private fun newFlow() = LoginAutofill(LoginDetails(workspace = "example", email = ADDRESS, password = DUMMY))

    private fun load(
        fields: String, url: String = "https://example.slack.com/signin",
        action: String = "/signin", label: String = "Sign In",
    ) {
        val id = ++page
        val html = """
            <!doctype html>
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <body data-fixture="$id">
              <form method="post" action="$action">
                $fields
                <button type="submit">$label</button>
              </form>
              <script>
                window.submits = 0;
                window.clicks = 0;
                window.eventsSeen = [];
                document.addEventListener("input", e => eventsSeen.push(e.target.id));
                document.addEventListener("click", e => {
                    clicks++;
                    window.clickedId = e.target.id;
                    if (e.target.closest("a")) e.preventDefault();
                });
                document.addEventListener("submit", e => { e.preventDefault(); submits++; });
              </script>
            </body>
        """
        // Both the Android URL and the DOM must represent the intended origin.
        ui.runOnUiThread { browser.loadDataWithBaseURL(url, html, "text/html", "UTF-8", url) }
        ui.waitUntil(15_000) {
            js("""
                document.readyState === 'complete' && document.body.dataset.fixture === '$id' &&
                Array.isArray(window.eventsSeen) && document.querySelector('input').getClientRects().length > 0
            """) == "true"
        }
        ui.runOnUiThread { assertEquals(url, browser.url) }
        assertEquals("true", js("location.href === '$url'"))
    }

    private fun submitOnce(flow: LoginAutofill) {
        ui.waitUntil(8_000) {
            ui.runOnUiThread { flow.advance(browser) }
            js("submits > 0") == "true"
        }
        val initialEvents = js("eventsSeen.length")
        advanceSeveralTimes(flow)
        assertEquals("1", js("submits"))
        assertEquals(initialEvents, js("eventsSeen.length"))
    }

    private fun untouched(flow: LoginAutofill) {
        advanceSeveralTimes(flow)
        assertEquals("0", js("clicks"))
        assertEquals("0", js("submits"))
        assertEquals("0", js("eventsSeen.length"))
        assertEquals("true", js("Array.from(document.querySelectorAll('input')).every(i => i.value === i.defaultValue)"))
    }

    private fun advanceSeveralTimes(flow: LoginAutofill) {
        repeat(5) {
            ui.runOnUiThread { flow.advance(browser) }
            // Cross the renderer boundary between attempts, including on rejected pages.
            assertEquals("true", js("document.readyState === 'complete'"))
        }
        // The helper deliberately delays submit to let Slack validate the form.
        // Give that timer time to fire before making any negative assertion.
        js("window.checkedAttempts = performance.now()")
        ui.waitUntil(5_000) { js("performance.now() - checkedAttempts >= 450") == "true" }
    }

    private fun js(script: String): String {
        val result = CompletableFuture<String>()
        ui.runOnUiThread { browser.evaluateJavascript(script) { result.complete(it ?: "null") } }
        return result.get(5, TimeUnit.SECONDS)
    }

    private companion object {
        const val ADDRESS = "fixture@example.invalid"
        const val DUMMY = "offline-'quoted'-\"test\"-\\-fixture"
        const val EMAIL = """<input type="email" name="email" autocomplete="username" id="email">"""
        const val PASSWORD = """<input type="password" name="password" autocomplete="current-password" id="password">"""
    }
}
