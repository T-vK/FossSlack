package io.github.tvk.fossslack

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * One authenticated workspace. The caller supplies this installation's push
 * address and random ID. Only SlackRpc handles Slack credentials.
 */
internal class SlackPushApi(private val rpc: Rpc) {
    // Slack uses this protocol value to route to Android. The client
    // description and HTTP user agent both identify FossSlack.
    private fun destination(token: String): Map<String, String> {
        if (token.length !in 1..4096 || token.any { it !in '!'..'~' } ||
            credential.containsMatchIn(token)
        ) {
            throw SlackError("invalid_push_token")
        }
        return mapOf("app_id" to "slackandroid", "push_token" to token)
    }

    private fun installation(token: String, deviceId: String): Map<String, String> {
        if (!installationId.matches(deviceId) || credential.containsMatchIn(deviceId)) throw SlackError("invalid_device_id")
        return destination(token) + ("device_id" to deviceId)
    }

    /** Call only when the user has enabled notifications for FossSlack. */
    suspend fun add(token: String, deviceId: String, workProfile: Boolean?) {
        rpc.call("push.add", installation(token, deviceId) + buildMap {
            put("desc", SLACK_USER_AGENT)
            put("os_notifs_off", "0")
            put("payload_version", "15")
            if (workProfile != null) put("is_work_profile", workProfile.toString())
        })
    }

    /** Success accepts the request. Only the incoming test push verifies delivery. */
    suspend fun test(token: String, challenge: java.util.UUID): String? {
        val result = rpc.call("push.test", destination(token) + ("message" to challenge.toString()))
        val id = result["test_id"]?.takeUnless { it is JsonNull } ?: result["unique_id"]
        if (id == null || id is JsonNull) return null
        if (id !is JsonPrimitive || (!id.isString && !id.content.all { it in '0'..'9' }) ||
            !testIdentifier.matches(id.content) || credential.containsMatchIn(id.content)
        ) throw SlackError("invalid_response")
        return id.content
    }

    /** FCM calls this field test_id. Slack expects the same value as unique_id. */
    suspend fun acknowledge(testId: String) {
        if (!testIdentifier.matches(testId) || credential.containsMatchIn(testId)) throw SlackError("invalid_test_id")
        rpc.call("push.ack", mapOf("unique_id" to testId))
    }

    suspend fun remove(token: String, deviceId: String) {
        rpc.call("push.remove", installation(token, deviceId))
    }

    private companion object {
        val credential = Regex("^(?:xox[a-z]*[-.]|d=)", RegexOption.IGNORE_CASE)
        val installationId = Regex("[A-Za-z0-9._:-]{1,128}")
        val testIdentifier = Regex("[A-Za-z0-9._:/+=-]{1,256}")
    }
}
