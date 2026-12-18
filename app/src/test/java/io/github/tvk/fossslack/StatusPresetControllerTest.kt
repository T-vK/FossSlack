package io.github.tvk.fossslack

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StatusPresetControllerTest {
    private val winter = Json.parseToJsonElement("""{"prefs":{
        "uses_customized_custom_status_presets":true,
        "custom_status_presets":[
            [":snowflake:","Winterdienst","Winterdienst","1_hour"],
            [":team-cocoa:","Heiße Schokolade","Heiße Schokolade","30_minutes"],
            [":christmas_tree:","Weihnachtsfeier","Weihnachtsfeier","all_day"],
            [":ski:","Winterurlaub","Winterurlaub","no_expiration"]
        ]
    }}""").jsonObject
    private val summer = Json.parseToJsonElement("""{"prefs":{"custom_status_presets":[
        [":sunny:","Sommerfest","Sommerfest","4_hours"]
    ]}}""").jsonObject

    /** Only substitute the transport and unrelated account/inbox calls. */
    private class Workspace(val team: String = "T1") : Rpc {
        var fetches = 0
        var preferences: suspend () -> JsonObject = { error("Unexpected preferences request") }
        val original = ProfileStatus("Writing", ":memo:")
        val writes = mutableListOf<ProfileStatus>()
        var saveGate: CompletableDeferred<Unit>? = null

        override suspend fun call(method: String, args: Map<String, String>): JsonObject = when (method) {
            "team.prefs.get" -> {
                fetches++
                preferences()
            }
            "users.profile.get" -> buildJsonObject { put("profile", original.payload()) }
            "users.profile.set" -> {
                val payload = Json.parseToJsonElement(args.getValue("profile")).jsonObject
                writes.add(payload.toStatus())
                saveGate?.await()
                buildJsonObject { put("profile", payload) }
            }
            "conversations.history" -> buildJsonObject { putJsonArray("messages") {} }
            "auth.test" -> buildJsonObject { put("team_id", team); put("user_id", "U1") }
            else -> error("Unexpected request $method")
        }

        private val client = SlackClient(this)
        val slack = object : Slack by client {
            override suspend fun account() = Account(team, team, "Lin", "U1")
            override suspend fun inbox(forcePresence: Boolean) = Inbox(emptyList(), Presence.AUTO, false)
        }
    }

    private fun TestScope.controller(workspace: Workspace) = Controller(
        backgroundScope, post = { _, _ -> }, clear = {}, rememberAlerts = {}, clearAlert = {},
        clock = { testScheduler.currentTime },
    ).apply { restore(workspace.slack) }

    @Test fun coalescesInFlightReadsAndCachesSeasonalSuggestionsForFiveMinutesFromCompletion() = runTest {
        val first = CompletableDeferred<JsonObject>()
        val workspace = Workspace().apply { preferences = { first.await() } }
        val controller = controller(workspace)
        runCurrent()
        assertEquals(0, workspace.fetches)
        controller.loadStatusPresets()
        assertTrue(controller.state.value.loadingPresets)
        controller.loadStatusPresets()
        advanceTimeBy(2_000)
        controller.loadStatusPresets()
        runCurrent()
        assertEquals(1, workspace.fetches)
        first.complete(winter)
        runCurrent()
        assertFalse(controller.state.value.loadingPresets)
        assertEquals(listOf(
            StatusPreset("Winterdienst", ":snowflake:", 3600),
            StatusPreset("Heiße Schokolade", ":team-cocoa:", 1800),
            StatusPreset("Weihnachtsfeier", ":christmas_tree:", StatusPreset.ALL_DAY),
            StatusPreset("Winterurlaub", ":ski:", 0),
        ), controller.state.value.statusPresets)

        workspace.preferences = { summer }
        advanceTimeBy(299_999)
        controller.loadStatusPresets()
        runCurrent()
        assertFalse(controller.state.value.loadingPresets)
        assertEquals(1, workspace.fetches)
        advanceTimeBy(1)
        controller.loadStatusPresets()
        runCurrent()
        assertEquals(2, workspace.fetches)
        assertEquals(StatusPreset("Sommerfest", ":sunny:", 14_400), controller.state.value.statusPresets.single())
    }

    @Test fun failedRefreshKeepsCachedRowsAndHonorsBothDefaultAndServerRetryDelays() = runTest {
        val workspace = Workspace().apply { preferences = { winter } }
        val controller = controller(workspace)
        controller.loadStatusPresets()
        runCurrent()
        val cached = controller.state.value.statusPresets
        assertTrue(cached.isNotEmpty())
        advanceTimeBy(300_000)
        for ((failure, wait) in listOf(SlackError("offline") to 30_000L, SlackError("ratelimited", 72) to 72_000L)) {
            val before = workspace.fetches
            workspace.preferences = { throw failure }
            controller.loadStatusPresets()
            runCurrent()
            assertEquals(before + 1, workspace.fetches)
            assertFalse(controller.state.value.loadingPresets)
            assertEquals(cached, controller.state.value.statusPresets)
            assertNull(controller.state.value.error)
            advanceTimeBy(wait - 1)
            controller.loadStatusPresets()
            runCurrent()
            assertEquals(before + 1, workspace.fetches)
            advanceTimeBy(1)
        }
        workspace.preferences = { summer }
        controller.loadStatusPresets()
        runCurrent()
        assertEquals(4, workspace.fetches)
        assertEquals("Sommerfest", controller.state.value.statusPresets.single().text)
    }

    @Test fun lateCancelledReplyCannotReplaceNewWorkspaceRowsOrClearItsLoadingIndicator() = runTest {
        var cancellationObserved = false
        val previous = Workspace("T1").apply {
            preferences = {
                // Simulate a transport that already has a response when cancellation arrives.
                withContext(NonCancellable) { delay(500) }
                cancellationObserved = !currentCoroutineContext().isActive
                winter
            }
        }
        val current = Workspace("T2").apply { preferences = { delay(1_000); summer } }
        val controller = controller(previous)
        controller.loadStatusPresets()
        runCurrent()
        assertEquals(1, previous.fetches)
        controller.restore(current.slack)
        assertFalse(controller.state.value.loadingPresets)
        controller.loadStatusPresets()
        advanceTimeBy(500)
        runCurrent()
        assertTrue(cancellationObserved)
        assertEquals("T2", controller.state.value.account?.teamId)
        assertTrue(controller.state.value.loadingPresets)
        assertTrue(controller.state.value.statusPresets.isEmpty())
        advanceTimeBy(500)
        runCurrent()
        assertEquals("Sommerfest", controller.state.value.statusPresets.single().text)
        assertFalse(controller.state.value.loadingPresets)

        controller.logout()
        controller.loadStatusPresets()
        runCurrent()
        assertTrue(controller.state.value.statusPresets.isEmpty())
        assertEquals(1, current.fetches)
        previous.preferences = { winter }
        controller.restore(previous.slack)
        controller.loadStatusPresets()
        runCurrent()
        assertEquals(2, previous.fetches)
        assertEquals("Winterdienst", controller.state.value.statusPresets.first().text)
    }

    @Test fun presetReadsDoNotBlockProfileUpdatesOrOverwriteAnUnrelatedMessageDraft() = runTest {
        val presets = CompletableDeferred<JsonObject>()
        val save = CompletableDeferred<Unit>()
        val workspace = Workspace().apply {
            preferences = { presets.await() }
            saveGate = save
        }
        val controller = controller(workspace)
        runCurrent()
        controller.open(Room("D2", "Sam", direct = true))
        controller.draft("Unsent draft")
        controller.loadStatusPresets()
        controller.loadStatus()
        runCurrent()
        assertEquals(workspace.original, controller.state.value.status)
        val updated = ProfileStatus("Lunch", ":sandwich:")
        controller.saveStatus(updated, 0)
        runCurrent()
        assertEquals(listOf(updated), workspace.writes)
        assertTrue(controller.state.value.loadingPresets)
        assertTrue(controller.state.value.savingStatus)
        presets.complete(winter)
        runCurrent()
        assertFalse(controller.state.value.loadingPresets)
        assertTrue(controller.state.value.savingStatus)
        assertEquals(workspace.original, controller.state.value.status)
        assertEquals("Unsent draft", controller.state.value.draft)
        save.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.savingStatus)
        assertEquals(updated, controller.state.value.status)
        assertEquals(4, controller.state.value.statusPresets.size)
        assertEquals("Unsent draft", controller.state.value.draft)
        assertNull(controller.state.value.error)
    }
}
