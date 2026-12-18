package io.github.tvk.fossslack

import org.junit.Assert.*
import org.junit.Test

class BrowserHandoffTest {
    @Test fun onlySlackLaunchPagesCanContinueAutomatically() {
        assertTrue(isLaunchPage("https://example.slack.com/ssb/redirect?entry_point=signin"))
        assertTrue(isLaunchPage("https://slack.com/ssb/redirect/"))
        listOf(
            "https://example.slack.com/", "https://example.slack.com/sign_in_with_password",
            "https://app.slack.com/ssb/redirect", "https://example.slack.com/ssb/redirect-me",
            "https://example.slack.com/ssb%2fredirect", "https://example.slack.com:444/ssb/redirect",
            "https://example.slack.com.other.org/ssb/redirect", "https://example.slack.com@other.org/ssb/redirect",
            "http://example.slack.com/ssb/redirect", "slack://open?team=T1", "about:blank",
        ).forEach { assertFalse(it, isLaunchPage(it)) }
    }
}
