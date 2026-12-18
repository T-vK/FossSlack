package io.github.tvk.fossslack

import android.net.Uri
import android.webkit.WebMessage
import android.webkit.WebView
import kotlinx.serialization.json.*
import java.net.URI
import java.util.UUID

private val loginPath = Regex("/(?:sign_in_with_password|(?:sign_?in|login)(?:/(?:password|email))?)/?")

internal fun signInOrigin(address: String, workspace: String): String? {
    if (!isSlackPage(address)) return null
    val uri = URI(address)
    val expected = URI(loginUrl(workspace) ?: return null).host
    if (uri.host != expected && uri.host != "slack.com") return null
    if (uri.host == "app.slack.com" || (uri.rawPath != "/" && !loginPath.matches(uri.rawPath))) return null
    if (uri.host == "slack.com" && uri.rawPath == "/") return null
    return "https://" + uri.host
}

/** One user-initiated attempt. Only Slack's visible sign-in form may receive data.
 * Passwords never enter script source, URLs, logs or Android saved state. */
internal class LoginAutofill(private val details: LoginDetails) {
    private var emailSent = false
    private var passwordSent = false
    private var chosePassword = false
    private var pending = false

    fun advance(browser: WebView) {
        if (pending || details.email.isBlank() || passwordSent) return
        val address = browser.url ?: return
        val origin = signInOrigin(address, details.workspace) ?: return
        val password = details.password.isNotEmpty() && details.workspace.isNotBlank() &&
            origin != "https://slack.com"
        if (emailSent && !password) return
        val nonce = UUID.randomUUID().toString()
        val options = buildJsonObject {
            put("origin", origin)
            put("nonce", nonce)
            put("password", password)
            put("emailSent", emailSent)
            put("choose", password && !chosePassword)
            put("awaitPassword", chosePassword)
        }
        pending = true
        browser.evaluateJavascript("($PREPARE)($options)") { result ->
            pending = false
            if (browser.url != address) return@evaluateJavascript
            when (result) {
                "\"choose\"" -> { chosePassword = true; return@evaluateJavascript }
                "\"email\"" -> if (emailSent) return@evaluateJavascript
                "\"password\"" -> if (!password) return@evaluateJavascript
                else -> return@evaluateJavascript
            }
            passwordSent = result == "\"password\""
            emailSent = true
            val data = buildJsonObject {
                put("email", details.email)
                if (passwordSent) put("password", details.password)
            }
            // Give the prepared document a one-use port. Only the nonce goes to
            // the window message listener. Never send data to a wildcard origin.
            val ports = browser.createWebMessageChannel()
            try {
                browser.postWebMessage(WebMessage(nonce, arrayOf(ports[1])), Uri.parse(origin))
                ports[0].postMessage(WebMessage(data.toString()))
            } finally {
                ports[0].close()
            }
        }
    }
}

private const val PREPARE = """
function (opts) {
    const page = location.href;
    const valid = () => window === top && location.origin === opts.origin &&
        location.href === page && !location.username && !location.password &&
        loginPath.test(location.pathname) &&
        !/reset|forgot|signup|new.password|verify|register|sso|oauth/i.test(location.hash);
    const loginPath = /^\/(?:(?:sign_in_with_password|(?:sign_?in|login)(?:\/(?:password|email))?)\/?)?$/;
    if (!valid()) return;
    const visible = el => !el.hidden && !el.disabled && !el.readOnly && el.getClientRects().length &&
        el.getAttribute('aria-disabled') !== 'true' && getComputedStyle(el).visibility === 'visible';
    const find = (selector) => Array.from(document.querySelectorAll(selector)).filter(visible);
    const safePath = url => url.origin === opts.origin && !url.username && !url.password &&
        loginPath.test(url.pathname);
    if (find('input[autocomplete="one-time-code"],input[autocomplete="new-password"],input[name*="code" i]').length) return;
    const emails = find('input[type=email],input[autocomplete=username],input[name=email],input#email');
    const passwords = find('input[type=password]');
    if (emails.length > 1 || passwords.length > 1) return;
    const email = emails[0], pwd = passwords[0];
    // The original email form can remain visible during a slow redirect.
    // Never submit that form after selecting the password route.
    if (opts.awaitPassword && !pwd) return;
    const challenge = () => find('iframe[src*="captcha" i],.g-recaptcha,[data-sitekey],iframe[title*="challenge" i]').length;
    if (opts.choose && !pwd && !challenge()) {
        const choices = find('button, a[href]').filter(el =>
            /^(sign in with (a |your )?password( instead)?|use (a |your )?password( instead)?|stattdessen mit passwort anmelden|mit passwort anmelden)$/i.test(el.textContent.trim()) &&
            (el.href ? safePath(new URL(el.href)) : el.type === 'button') &&
            !el.hasAttribute('formaction') && !el.target);
        if (choices.length === 1) { choices[0].click(); return 'choose'; }
    }
    if (pwd && (!opts.password || (!email && !opts.emailSent) ||
        !(pwd.autocomplete === 'current-password' || /^(signin_)?password$/i.test(pwd.name || pwd.id)))) return;
    if ((!pwd && opts.emailSent) || (!email && !pwd)) return;
    const form = (pwd || email).form;
    const safeForm = () => valid() && form && form.isConnected && safePath(new URL(form.action || page)) &&
        (!form.target || form.target === '_self') && (!email || (email.form === form && visible(email))) &&
        (!pwd || (pwd.form === form && visible(pwd) && pwd.type === 'password' && form.method === 'post')) &&
        !form.querySelector('[formaction],[formmethod],[formtarget]');
    if (!safeForm()) return;
    const install = event => {
        if (event.data !== opts.nonce || event.ports.length !== 1) return;
        window.removeEventListener('message', install);
        const port = event.ports[0];
        port.onmessage = ({ data }) => {
            port.close();
            if (!safeForm()) return;
            const entry = JSON.parse(data);
            if (email && email.value && email.value.toLowerCase() !== entry.email.toLowerCase()) return;
            if (pwd && (!entry.password || pwd.value.length)) return;
            const fill = (el, text) => {
                Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(el, text);
                el.dispatchEvent(new Event('input', { bubbles: true }));
                el.dispatchEvent(new Event('change', { bubbles: true }));
            };
            if (email && !email.value) fill(email, entry.email);
            if (pwd && safeForm()) fill(pwd, entry.password);
            // Give Slack time to validate and enable its own submit button.
            setTimeout(() => {
                if (!safeForm() || challenge() || !form.checkValidity() ||
                    (email && email.value.toLowerCase() !== entry.email.toLowerCase()) ||
                    (pwd && pwd.value !== entry.password)) return;
                const submit = Array.from(form.querySelectorAll('button,input[type=submit]')).filter(el =>
                    visible(el) && el.type === 'submit' && el.form === form &&
                    /^(sign in( with (email|password))?|continue|log in|next|anmelden|weiter|se connecter|continuer|iniciar sesión|continuar)$/i
                        .test((el.textContent || el.value).trim().replace(/\s+/g,' ')));
                if (submit.length === 1) submit[0].click();
            }, 200);
        };
    };
    window.addEventListener('message', install);
    setTimeout(() => window.removeEventListener('message', install), 3000);
    return pwd ? 'password' : 'email';
}
"""
