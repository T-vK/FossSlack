package io.github.tvk.fossslack
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit opt-in only. A real verification run can fail if Slack disallows this session type. */
@RunWith(AndroidJUnit4::class)
class LiveRegistrationCheck {
    @Test fun testSignedInWorkspace() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("liveSlack") == "true")
        val app = ApplicationProvider.getApplicationContext<FossSlackApp>()
        val session = requireNotNull(SessionStore(app).load()) { "No signed-in test workspace" }
        check(app.cloud?.state == PushState.OFF && !app.controller.state.value.alerts) {
            "Use a signed-in test workspace with background alerts disabled"
        }
        val rpc = SlackRpc(session)
        val gms = GmsRegistration(app, SLACK_SENDER)
        var stage = "start"
        val api = SlackPushApi(Rpc { method, args ->
            if (method != "push.remove") stage = method
            try {
                rpc.call(method, args)
            } catch (e: SlackError) {
                if (method != "push.remove") stage = method + " " + e.code
                throw e
            }
        })
        val result = CompletableDeferred<PushState>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val push = CloudPush(scope, session.teamId, api, gms::available, gms::register, { false }, {}, {}, {
            if (it != PushState.TESTING) result.complete(it)
        })
        runBlocking {
            val previous = app.cloud
            try {
                withContext(Dispatchers.Main) { app.cloud = push; push.enable() }
                val state = withTimeout(110_000) { result.await() }
                assertEquals(stage, PushState.VERIFIED, state)
            } finally {
                withContext(Dispatchers.Main) { push.disable(); app.cloud = previous }
                withTimeoutOrNull(28000) { scope.coroutineContext[Job]?.children?.toList()?.joinAll() }
                scope.cancel()
            }
        }
    }
}
