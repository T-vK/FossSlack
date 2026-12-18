package io.github.tvk.fossslack

import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeModeTest {
    @Test fun onlySystemFollowsChangesToAndroidNightMode() {
        for (systemDark in listOf(false, true)) {
            assertEquals(false, ThemeMode.BRIGHT.isDark(systemDark))
            assertEquals(true, ThemeMode.DARK.isDark(systemDark))
            assertEquals(systemDark, ThemeMode.SYSTEM.isDark(systemDark))
        }
    }
}
