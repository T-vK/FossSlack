package io.github.tvk.fossslack

import java.io.IOException
import java.net.URI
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

    suspend fun signIn(details: LoginDetails): Session = withContext(Dispatchers.IO) {
        val domain = loginUrl(details.workspace)?.let { URI(it).host.removeSuffix(".slack.com") }
        if (domain.isNullOrEmpty() || details.workspace.isBlank() || details.email.isBlank() ||
            details.password.isEmpty()) throw SlackError("web_signin_required")

        val team = post("auth.findTeam", FormBody.Builder().add("domain", domain).build())
        if (team["ok"] != JsonPrimitive(true)) throw SlackError(commonFailure(team.text("error")))
        val teamId = team.text("team_id")
        if (teamId == null || !teamId.matches(Regex("T[A-Z0-9]+")) ||
            team.text("url")?.removeSuffix("/") != "https://$domain.slack.com"
        ) throw SlackError("wrong_workspace")

        // Leave SSO and enterprise device checks to Slack's interactive flow.
        val sso = team["sso"]
        val managed = team["enterprise_mobile_device_check"]
        val providers = team["sso_providers"]
        if (sso == JsonPrimitive(true) || managed == JsonPrimitive(true) ||
            !team.text("sso_type").isNullOrEmpty() || (providers is JsonArray && providers.isNotEmpty())
        ) throw SlackError("web_signin_required")
        // Incomplete policy information must not be interpreted as either permission or a website mandate.
        if (sso != JsonPrimitive(false) || managed != JsonPrimitive(false) ||
            (providers != null && providers !is JsonArray)
        ) throw SlackError("invalid_response")

        currentCoroutineContext().ensureActive()
        authenticate(details, teamId, null)
    }

    /** Repeat sign-in only on explicit confirmation, using the team from the verified lookup. */
    suspend fun verify(details: LoginDetails, challenge: PinChallenge, pin: String): Session =
        withContext(Dispatchers.IO) {
            if (details.id != challenge.accountId || details.password.isEmpty()) throw SlackError("wrong_workspace")
            if (!validPin(pin)) throw SlackError("invalid_pin")
            authenticate(details, challenge.teamId, pin)
        }

    private fun authenticate(details: LoginDetails, teamId: String, pin: String?): Session {
        val form = FormBody.Builder()
            .add("team", teamId)
            .add("email", details.email.trim())
            .add("password", details.password)
        if (pin != null) form.add("pin", pin)
        val signedIn = post("auth.signin", form.build())
        if (signedIn["ok"] != JsonPrimitive(true)) {
            val error = signedIn.text("error")
            val method = when (error) {
                "missing_pin", "missing_pin_app_sms" -> PinMethod.AUTHENTICATOR
                "missing_pin_email" -> PinMethod.EMAIL
                "missing_pin_sms", "missing_pin_sms_sms", "missing_pin_sms_app" -> PinMethod.SMS
                "two_factor_required" -> PinMethod.OTHER
                else -> null
            }
            if (method != null) {
                if (pin != null) throw SlackError("invalid_pin")
                throw PinChallenge(method, teamId, details.id)
            }
            throw SlackError(when (error) {
                "invalid_pin" -> if (pin != null) "invalid_pin" else "invalid_response"
                "invalid_auth", "invalid_password", "bad_password", "invalid_credentials",
                "user_not_found", "invalid_email" -> "invalid_auth"
                "password_reset_required" -> "password_reset_required"
                "two_factor_setup_required" -> "two_factor_setup_required"
                else -> commonFailure(error)
            })
        }
        val returnedTeam = signedIn.text("team_id") ?: (signedIn["team"] as? JsonObject)?.text("id")
        if (returnedTeam != null && returnedTeam != teamId) throw SlackError("wrong_workspace")
        val token = signedIn.text("token") ?: throw SlackError("invalid_response")
        return try {
            Session.native(token, teamId)
        } catch (_: IllegalArgumentException) {
            throw SlackError("invalid_response")
        }
    }

    // Only classify known responses. Never log or display arbitrary server-provided text.
    private fun commonFailure(error: String?): String = when (error) {
        "ratelimited", "rate_limited", "too_many_requests" -> "ratelimited"
        "team_not_found", "invalid_team", "invalid_domain" -> "team_not_found"
        "account_inactive", "user_disabled", "team_disabled" -> "account_inactive"
        "sso_required", "sso_only", "sso_nonra", "sso_nonowner", "challenge_required", "captcha_required",
        "web_signin_required" -> "web_signin_required"
        "internal_error", "service_unavailable", "fatal_error" -> "unavailable"
        else -> "invalid_response"
    }

    private fun JsonObject.text(name: String): String? =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun post(method: String, form: FormBody): JsonObject {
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
                if (response.code == 429) throw SlackError("ratelimited")
                if (response.code in 500..599) throw SlackError("unavailable")
                if (!response.isSuccessful) throw SlackError("invalid_response")
                return Json.parseToJsonElement(response.body?.string() ?: throw SlackError("invalid_response"))
                    as? JsonObject ?: throw SlackError("invalid_response")
            }
        } catch (_: IOException) {
            throw SlackError("offline")
        } catch (_: SerializationException) {
            throw SlackError("invalid_response")
        }
    }
}

// Keep leading zeroes. Slack also accepts nine-digit recovery codes here.
internal fun validPin(pin: String) = (pin.length == 6 || pin.length == 9) && pin.all { it in '0'..'9' }
