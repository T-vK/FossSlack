package io.github.tvk.fossslack

import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Read-only live diagnostics on an isolated, already signed-in debug install. */
@RunWith(AndroidJUnit4::class)
class LiveNativeSessionCheck {
    private fun session(): Session {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSlack") == "true")
        val app = ApplicationProvider.getApplicationContext<FossSlackApp>()
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val store = SessionStore(app)
        check(!store.alerts && !store.keepActive && store.scheduled() == null) {
            "Use a test install without alerts, forced Active or scheduled status changes"
        }
        val session = requireNotNull(store.load()) { "No signed-in test workspace" }
        check(session.isNative) { "A native test session is required" }
        return session
    }

    private fun client(session: Session): SlackClient {
        val transport = SlackRpc(session)
        val reads = setOf(
            "auth.test", "users.list", "client.userBoot", "users.getPresence", "users.prefs.get",
            "client.counts", "conversations.info", "conversations.history",
        )
        val rpc = Rpc { method, args ->
            check(method in reads) { "Unexpected API call in read-only check" }
            transport.call(method, args)
        }
        return SlackClient(rpc, notificationPrefs = SlackNotificationPrefs(rpc), nativeDirectory = session.isNative)
    }

    // Transport errors can contain URLs. Never pass exception messages, causes or account data to JUnit.
    private suspend fun <T> verify(stage: String, block: suspend () -> T): T = try {
        withTimeout(90_000) { block() }
    } catch (e: SlackError) {
        val reason = when (e.code) {
            "offline", "ratelimited", "not_allowed_token_type", "invalid_auth", "missing_scope",
            "wrong_workspace", "invalid_response", "token_revoked", "no_permission" -> e.code
            else -> "Slack error"
        }
        throw AssertionError("$stage failed ($reason)")
    } catch (_: Exception) {
        throw AssertionError("$stage failed")
    }

    @Test fun nativeAccountAndInbox() {
        val session = session()
        val slack = client(session)
        runBlocking {
            val me = verify("Account lookup") { slack.account() }
            check(me.teamId == session.teamId && me.userId.isNotBlank())
            val inbox = verify("Inbox sync") { slack.inbox(forcePresence = true) }
            // An empty workspace is valid. Even then the member directory must include self.
            check(inbox.contacts.any { it.id == me.userId })
            check(inbox.rooms.map { it.id }.toSet().size == inbox.rooms.size)
            check(inbox.rooms.all { it.id.isNotBlank() && it.unread >= 0 })
        }
    }

    // Optional transport capability. Run separately from inbox support and FCM registration.
    @Test fun optionalDirectGatewayHello() {
        val session = session()
        runBlocking {
            verify("Account lookup") { client(session).account() }
            val connected = verify("Direct WebSocket handshake") {
                val socket = SlackPresence(session)
                socket.foreground(false) // No focus, activity, forced presence or subscriptions.
                withTimeoutOrNull(20_000) {
                    val listener = launch { socket.connect {} }
                    try {
                        socket.connected.first { it } // Slack hello, not just HTTP upgrade.
                        // Reject a gateway that immediately closes after hello.
                        withTimeoutOrNull(1_000) { socket.connected.first { !it } } == null
                    } finally {
                        listener.cancelAndJoin()
                    }
                }
            }
            check(connected == true) { "No stable Slack hello on the optional direct WebSocket" }
        }
    }
}
