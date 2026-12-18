package io.github.tvk.fossslack

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomNotificationsTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun channelCanOverrideAndReturnToItsSlackSetting() {
        var channel by mutableStateOf(Room("C1", "team", false, slackNotifyMode = NotifyMode.MUTED))
        val changes = mutableListOf<NotifyMode?>()
        ui.setContent {
            RoomNotifications(channel) {
                changes.add(it)
                channel = channel.copy(notifyOverride = it)
            }
        }
        val bell = ui.onNodeWithTag("room-notifications")
        val slack = ui.onNodeWithTag("room-notify-slack")
        val muted = ui.activity.getString(R.string.chat_notify_muted)
        bell.assertContentDescriptionContains(muted, substring = true).performClick()
        slack.assertIsSelected().assertTextContains(muted)
        for (tag in listOf("all", "mentions", "muted", "slack")) {
            val option = ui.onNodeWithTag("room-notify-$tag")
            option.performScrollTo().performClick()
            option.assertDoesNotExist()
            bell.performClick()
            option.performScrollTo().assertIsSelected()
            slack.assertTextContains(muted)
        }
        ui.onNodeWithText(ui.activity.getString(R.string.cancel)).performClick()
        slack.assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(NotifyMode.ALL, NotifyMode.MENTIONS, NotifyMode.MUTED, null), changes)
            assertEquals(NotifyMode.MUTED, channel.notifyMode)
        }
    }

    @Test fun directMessagesCanBeMutedAndHaveNoMentionsOnlyChoice() {
        val dm = Room("D1", "Sam", true)
        val changes = mutableListOf<NotifyMode?>()
        ui.setContent { RoomNotifications(dm) { changes.add(it) } }
        ui.onNodeWithTag("room-notifications").performClick()
        ui.onNodeWithTag("room-notify-mentions").assertDoesNotExist()
        ui.onNodeWithTag("room-notify-muted").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(NotifyMode.MUTED), changes) }
    }
}
