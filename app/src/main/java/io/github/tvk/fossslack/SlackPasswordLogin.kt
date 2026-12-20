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
        val teamId = team.text("team_id")
        if (teamId == null || !teamId.matches(Regex("T[A-Z0-9]+")) ||
            team.text("url")?.removeSuffix("/") != "https://$domain.slack.com"
        ) throw SlackError("wrong_workspace")

        // Leave SSO, device checks and challenges to Slack's interactive flow.
        if (team["sso"] != JsonPrimitive(false) || !team.text("sso_type").isNullOrEmpty() ||
            team["sso_providers"]?.let { it !is JsonArray || it.isNotEmpty() } == true ||
            team["enterprise_mobile_device_check"] != JsonPrimitive(false)
        ) throw SlackError("web_signin_required")

        currentCoroutineContext().ensureActive()
        val signedIn = post("auth.signin", FormBody.Builder()
            .add("team", teamId)
            .add("email", details.email.trim())
            .add("password", details.password).build())
        val returnedTeam = signedIn.text("team_id") ?: (signedIn["team"] as? JsonObject)?.text("id")
        if (returnedTeam != null && returnedTeam != teamId) throw SlackError("wrong_workspace")
        val token = signedIn.text("token") ?: throw SlackError("web_signin_required")
        try {
            Session.native(token, teamId)
        } catch (_: IllegalArgumentException) {
            throw SlackError("invalid_response")
        }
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
                if (!response.isSuccessful) throw SlackError("web_signin_required")
                val result = Json.parseToJsonElement(response.body?.string() ?: throw SlackError("invalid_response"))
                    as? JsonObject ?: throw SlackError("invalid_response")
                if (result["ok"] != JsonPrimitive(true)) {
                    // Do not surface arbitrary server text, which could contain account data.
                    throw SlackError(when (result.text("error")) {
                        "ratelimited" -> "ratelimited"
                        "invalid_auth", "invalid_password", "bad_password" -> "invalid_auth"
                        else -> "web_signin_required"
                    })
                }
                return result
            }
        } catch (_: IOException) {
            throw SlackError("offline")
        } catch (_: SerializationException) {
            throw SlackError("invalid_response")
        }
    }
}
