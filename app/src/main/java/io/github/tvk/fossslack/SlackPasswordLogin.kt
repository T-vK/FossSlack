package io.github.tvk.fossslack

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okhttp3.*

internal enum class PinMethod { AUTHENTICATOR, EMAIL, SMS, OTHER }

/** No password, code, email address or server message in this exception. */
internal class PinChallenge(
    val method: PinMethod,
    val teamId: String,
    val accountId: String,
) : Exception("verification_required")

/**
 * Password sign-in is independent of the WebView and of the FCM provider.
 * The caller must pass the candidate session to FossSlackApp.connect, which
 * checks auth.test (including the workspace and user) before persisting it.
 */
internal class SlackPasswordLogin(client: OkHttpClient = OkHttpClient()) {
    private val http = client.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(25, TimeUnit.SECONDS).build()

    private class Reply(val stage: LoginStage, val status: Int, val json: JsonObject) {
        fun fail(code: String, reason: String): Nothing =
            throw LoginError(code, LoginDiagnostic(stage, reason, status))
    }

    suspend fun signIn(details: LoginDetails): Session = withContext(Dispatchers.IO) {
        val domain = workspaceHost(details.workspace)?.removeSuffix(".slack.com")
        if (domain.isNullOrEmpty() || details.workspace.isBlank() || details.email.isBlank() ||
            details.password.isEmpty()) {
            throw LoginError("web_signin_required", LoginDiagnostic(LoginStage.WORKSPACE, "incomplete_form"))
        }

        val lookup = post(LoginStage.WORKSPACE, FormBody.Builder().add("domain", domain).build()) { reply, error ->
            throw LoginError(commonFailure(error), LoginDiagnostic.fromSlack(reply.stage, error, reply.status, details))
        }
        val team = lookup.json
        val teamId = team.text("team_id")
        if (teamId == null || !teamId.matches(Regex("T[A-Z0-9]+")) ||
            team.text("url")?.removeSuffix("/") != "https://$domain.slack.com"
        ) lookup.fail("wrong_workspace", "workspace_mismatch")

        // Leave SSO and enterprise device checks to Slack's interactive flow.
        val sso = team["sso"]
        val managed = team["enterprise_mobile_device_check"]
        val providers = team["sso_providers"]
        if (managed == JsonPrimitive(true)) lookup.fail("web_signin_required", "device_check_required")
        if (sso == JsonPrimitive(true) || !team.text("sso_type").isNullOrEmpty() ||
            (providers is JsonArray && providers.isNotEmpty())
        ) lookup.fail("web_signin_required", "workspace_sso")
        if (sso != JsonPrimitive(false) || managed != JsonPrimitive(false) ||
            (providers != null && providers !is JsonArray)
        ) lookup.fail("bad_reply", "incomplete_workspace_policy")

        currentCoroutineContext().ensureActive()
        authenticate(details, teamId, null)
    }

    /** Repeat sign-in only on explicit confirmation, using the team from the verified lookup. */
    suspend fun verify(details: LoginDetails, challenge: PinChallenge, pin: String): Session =
        withContext(Dispatchers.IO) {
            if (details.id != challenge.accountId || details.password.isEmpty()) {
                throw LoginError("wrong_workspace", LoginDiagnostic(LoginStage.VERIFICATION, "account_mismatch"))
            }
            if (!validPin(pin)) throw LoginError("invalid_pin", LoginDiagnostic(LoginStage.VERIFICATION, "invalid_pin"))
            authenticate(details, challenge.teamId, pin, challenge.method)
        }

    private fun authenticate(
        details: LoginDetails, teamId: String, pin: String?, previousMethod: PinMethod? = null,
    ): Session {
        val form = FormBody.Builder()
            .add("team", teamId)
            .add("email", details.email.trim())
            .add("password", details.password)
        if (pin != null) form.add("pin", pin)
        val stage = if (pin == null) LoginStage.PASSWORD else LoginStage.VERIFICATION
        val reply = post(stage, form.build()) { rejected, error ->
            reject(rejected, error, details, teamId, previousMethod)
        }
        val signedIn = reply.json
        val returnedTeams = listOfNotNull(
            signedIn.text("team_id"), (signedIn["team"] as? JsonObject)?.text("id"),
            signedIn.text("team")?.takeIf { it.matches(Regex("T[A-Z0-9]+")) },
        )
        if (returnedTeams.any { it != teamId }) reply.fail("wrong_workspace", "workspace_mismatch")
        val token = signedIn.text("token") ?: reply.fail("no_session", "missing_token")
        return try {
            Session.native(token, teamId)
        } catch (_: IllegalArgumentException) {
            reply.fail("no_session", "unsupported_session")
        }
    }

    private fun reject(
        reply: Reply, error: String, details: LoginDetails, teamId: String, previousMethod: PinMethod?,
    ): Nothing {
        val diagnostic = LoginDiagnostic.fromSlack(reply.stage, error, reply.status, details)
        val method = when (error) {
            "missing_pin", "missing_pin_app_sms" -> PinMethod.AUTHENTICATOR
            "missing_pin_email" -> PinMethod.EMAIL
            "missing_pin_sms", "missing_pin_sms_sms", "missing_pin_sms_app" -> PinMethod.SMS
            "two_factor_required" -> PinMethod.OTHER
            else -> null
        }
        if (method != null) {
            // Repeating the same challenge asks for a correction. Another method is a fresh prompt.
            if (previousMethod == method) throw LoginError("invalid_pin", diagnostic)
            throw PinChallenge(method, teamId, details.id)
        }
        val code = when (error) {
            "invalid_pin" -> if (reply.stage == LoginStage.VERIFICATION) "invalid_pin" else "login_declined"
            "invalid_auth", "invalid_password", "bad_password", "invalid_credentials", "invalid_login",
            "invalid_email_password", "incorrect_email_password", "incorrect_password", "bad_login",
            "invalid_passwd", "user_not_found", "invalid_email" -> "invalid_auth"
            "password_reset_required" -> "password_reset_required"
            "two_factor_setup_required" -> "two_factor_setup_required"
            else -> commonFailure(error)
        }
        throw LoginError(code, diagnostic)
    }

    // Only classify known responses. Never log or display arbitrary server-provided text.
    private fun commonFailure(error: String?): String = when (error) {
        "ratelimited", "rate_limited", "too_many_requests" -> "ratelimited"
        "team_not_found", "invalid_team", "invalid_domain" -> "team_not_found"
        "account_inactive", "user_disabled", "team_disabled" -> "account_inactive"
        "challenge_required", "captcha_required", "recaptcha_required" -> "web_challenge"
        "sso_required", "sso_only", "sso_nonra", "sso_nonowner", "web_signin_required" -> "web_signin_required"
        "internal_error", "service_unavailable", "fatal_error" -> "unavailable"
        else -> "login_declined"
    }

    private fun JsonObject.text(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun post(
        stage: LoginStage, form: FormBody, rejected: (Reply, String) -> Nothing,
    ): Reply {
        val method = if (stage == LoginStage.WORKSPACE) "auth.findTeam" else "auth.signin"
        // Even a 503 with Retry-After: 0 must not repeat a password submission.
        val once = object : RequestBody() {
            override fun contentType() = form.contentType()
            override fun contentLength() = form.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) = form.writeTo(sink)
        }
        val request = Request.Builder().url("https://slack.com/api/$method")
            .header("User-Agent", SLACK_USER_AGENT).post(once).build()
        try {
            http.newCall(request).execute().use { response ->
                val status = response.code
                fun fail(code: String, reason: String): Nothing =
                    throw LoginError(code, LoginDiagnostic(stage, reason, status))
                when (status) {
                    429 -> fail("ratelimited", "rate_limited")
                    in 500..599 -> fail("unavailable", "server_error")
                    in 300..399 -> fail("http_error", "redirect_blocked")
                }
                // A 4xx can carry the same Slack challenge as an HTTP 200. Only process explicit
                // negative replies on that path. Never activate a session from an HTTP error.
                val json = try {
                    Json.parseToJsonElement(response.body?.string().orEmpty()) as? JsonObject
                } catch (_: SerializationException) { null }
                if (json?.get("ok") == JsonPrimitive(false) && status in 200..499) {
                    val error = json.text("error")
                    if (!error.isNullOrBlank()) rejected(Reply(stage, status, json), error)
                }
                if (!response.isSuccessful) fail("http_error", "request_rejected")
                if (json == null) fail("bad_reply", "invalid_json")
                if (json["ok"] != JsonPrimitive(true)) fail("bad_reply", "missing_result")
                return Reply(stage, status, json)
            }
        } catch (_: IOException) {
            throw LoginError("offline", LoginDiagnostic(stage, "offline"))
        }
    }
}

// Keep leading zeroes. Slack also accepts nine-digit recovery codes here.
internal fun validPin(pin: String) = (pin.length == 6 || pin.length == 9) && pin.all { it in '0'..'9' }
