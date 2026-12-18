package io.github.tvk.fossslack

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StatusPresetsTest {
    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test fun customSuggestionsUseWorkspaceOrderEmojiAndSlackExpirationTokens() = runTest {
        val profile = Profile(Rpc { method, args ->
            assertEquals("team.prefs.get", method)
            assertTrue(args.isEmpty())
            json("""{"prefs":{"uses_customized_custom_status_presets":true,"custom_status_presets":[
                [":focus_mode:","Planning","Planning","1_hour"],
                [":bus:","On the bus","On the bus","30_minutes"],
                [":wave::skin-tone-4:","Visiting","Visiting","all_day"],
                [":camping:","Camping","Camping","no_expiration"],
                ["","", "Reading", "4_hours"]
            ]}}""")
        })
        assertEquals(
            listOf(
                StatusPreset("Planning", ":focus_mode:", 3600),
                StatusPreset("On the bus", ":bus:", 1800),
                StatusPreset("Visiting", ":wave::skin-tone-4:", StatusPreset.ALL_DAY),
                StatusPreset("Camping", ":camping:", 0),
                StatusPreset("Reading", "", 14_400),
            ),
            profile.presets(),
        )
    }

    @Test fun defaultSuggestionsAndExplicitEmptyListsDoNotTriggerBootstrap() = runTest {
        for (settings in listOf(
            """{"uses_customized_custom_status_presets":false,
                "custom_status_presets":[[":house:","Remote","Remote","all_day"]]}""",
            """{"uses_customized_custom_status_presets":false}""",
            """{"custom_status_presets":[]}""",
        )) {
            val profile = Profile(Rpc { method, _ ->
                assertEquals("team.prefs.get", method)
                json("""{"prefs":$settings}""")
            })
            assertTrue(profile.presets().isEmpty())
        }
    }

    @Test fun skipsMalformedOrInvalidEntriesWithoutChangingAValidDurationToPermanent() {
        val tooLong = "x".repeat(101)
        val settings = json("""{"custom_status_presets":[
            null, false, {}, [], [""], [":x:","Missing duration"],
            [":x:","Unknown","Unknown","some_other_time"], [":x:","Not a number","","999999999999999999999_hours"],
            ["bad emoji","Meeting","","1_hour"], [":x:","$tooLong","","1_hour"], ["","","","1_hour"],
            [":tea:","Tea","Tea","15_minutes"], [":tea:","Tea","Tea","15_minutes"],
            [":ship:","Sailing","Sailing","2_days"]
        ]}""")
        assertEquals(listOf(StatusPreset("Tea", ":tea:", 900), StatusPreset("Sailing", ":ship:", 172_800)),
            settings.statusPresets())
    }

    @Test fun onlyMissingOrUnsupportedPreferencesUseTheTeamSectionOfUserBoot() = runTest {
        for (code in listOf(null, "unknown_method", "not_allowed_token_type", "missing_scope")) {
            val requests = mutableListOf<String>()
            val profile = Profile(Rpc { method, args ->
                assertTrue(args.isEmpty())
                requests.add(method)
                when (method) {
                    "team.prefs.get" -> if (code == null) json("""{"prefs":{}}""") else throw SlackError(code)
                    "client.userBoot" -> json("""{
                        "prefs":{"custom_status_presets":[[":x:","Personal","Personal","all_day"]]},
                        "team":{"prefs":{"custom_status_presets":[[":book:","Reading","Reading","1_hour"]]}}
                    }""")
                    else -> error("Unexpected API method")
                }
            })
            assertEquals(listOf(StatusPreset("Reading", ":book:", 3600)), profile.presets())
            assertEquals(listOf("team.prefs.get", "client.userBoot"), requests)
        }
    }

    @Test fun authenticationFailuresOfflineAndRateLimitsDoNotTriggerMoreRequests() = runTest {
        for (code in listOf("invalid_auth", "account_inactive", "offline", "ratelimited", "no_permission")) {
            val failure = SlackError(code, 45)
            val profile = Profile(Rpc { method, _ ->
                assertEquals("team.prefs.get", method)
                throw failure
            })
            assertSame(failure, runCatching { profile.presets() }.exceptionOrNull())
        }
    }
}
