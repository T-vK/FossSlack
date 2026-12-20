package io.github.tvk.fossslack

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import okhttp3.*

internal const val SLACK_USER_AGENT = "FossSlack/Android"

internal fun Request.Builder.workspaceCookie(session: Session) = apply {
    if (!session.isNative) header("Cookie", session.workspaceCookie)
}

/** Only Slack's API can receive the session, even on a redirect. No automatic re-post on I/O failure. */
internal class SlackRpc(
    private val session: Session,
    client: OkHttpClient = OkHttpClient(),
) : Rpc {
    private val client = client.newBuilder().cookieJar(CookieJar.NO_COOKIES).callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
    private val methods = setOf(
        "auth.test", "team.prefs.get", "client.userBoot", "users.list", "users.profile.get", "users.profile.set",
        "users.conversations", "users.getPresence", "users.setPresence", "users.prefs.get",
        "client.counts", "conversations.open", "conversations.info", "conversations.history", "conversations.replies", "conversations.mark", "emoji.list", "chat.postMessage", "chat.command",
        "chat.update", "chat.delete", "chat.getPermalink", "reactions.add", "reactions.remove", "pins.add", "pins.remove",
        "search.messages", "conversations.list", "conversations.members", "conversations.join", "conversations.invite",
        "files.getUploadURLExternal", "files.completeUploadExternal",
        "push.add", "push.test", "push.ack", "push.remove",
    )
    override suspend fun call(method: String, args: Map<String, String>): JsonObject = withContext(Dispatchers.IO) {
        require(method in methods && "token" !in args)
        // Never allow an unscoped diagnostic, removal, or a push address in another API call.
        if (method.startsWith("push.")) require(args.values.none { it == session.token || it == session.workspaceCookie })
        when (method) {
            "push.add", "push.test", "push.remove" -> {
                require(!args["push_token"].isNullOrBlank() && "unique_id" !in args)
                if (method == "push.test") {
                    require(args.keys == setOf("app_id", "push_token", "message"))
                    require(java.util.UUID.fromString(args.getValue("message")).toString() == args["message"])
                } else require(!args["device_id"].isNullOrBlank())
            }
            "push.ack" -> require(args.size == 1 && !args["unique_id"].isNullOrBlank())
            else -> require("push_token" !in args && "unique_id" !in args)
        }
        val form = FormBody.Builder().apply {
            args.forEach { (key, value) -> add(key, value) }
        }.build()
        // A 503 with Retry-After: 0 must never replay a command, message or upload.
        val oneShot = method.startsWith("chat.") || method.startsWith("files.") ||
            method.startsWith("reactions.") || method.startsWith("pins.") ||
            method == "conversations.join" || method == "conversations.invite"
        val body = if (!oneShot) form else object : RequestBody() {
            override fun contentType() = form.contentType()
            override fun contentLength() = form.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: okio.BufferedSink) = form.writeTo(sink)
        }
        val request = Request.Builder()
            .url("https://slack.com/api/$method")
            .workspaceCookie(session)
            .header("Authorization", "Bearer ${session.token}")
            .header("User-Agent", SLACK_USER_AGENT)
            .post(body).build()
        var status: Int? = null
        try {
            val call = client.newCall(request)
            // Optional preferences overlap the directory fetch. Bound the wait
            // if only this endpoint is unresponsive.
            if (method == "users.prefs.get") call.timeout().timeout(4, TimeUnit.SECONDS)
            call.execute().use { response ->
                status = response.code
                when (response.code) {
                    429 -> throw SlackError("ratelimited", response.header("Retry-After")?.toIntOrNull() ?: 60)
                    401 -> throw SlackError("invalid_auth")
                }
                if (!response.isSuccessful) throw SlackError("http_${response.code}")
                val result = Json.parseToJsonElement(response.body?.string() ?: throw SlackError("invalid_response")) as? JsonObject
                    ?: throw SlackError("invalid_response")
                if ((result["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
                    val code = (result["error"] as? JsonPrimitive)?.contentOrNull
                    throw SlackError(code?.takeIf { it.matches(Regex("[a-z_]{1,60}")) } ?: "invalid_response")
                }
                if (method == "auth.test" && (result["team_id"] as? JsonPrimitive)?.content != session.teamId) {
                    throw SlackError("wrong_workspace")
                }
                result
            }
        } catch (e: SlackError) {
            if (method != "auth.test") throw e
            val reason = if (e.code.startsWith("http_")) "request_rejected" else e.code
            throw LoginError(e.code, LoginDiagnostic(LoginStage.SESSION, reason, status), e.retrySeconds)
        } catch (_: IOException) {
            throw SlackError("offline")
        } catch (_: SerializationException) {
            throw SlackError("invalid_response")
        }
    }
}
