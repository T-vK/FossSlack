package io.github.tvk.fossslack

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class StatusDayTest {
    @Test fun allDayExpiresAtTheNextLocalMidnightAcrossClockChanges() {
        val zone = ZoneId.of("Europe/Berlin")
        for ((date, length) in listOf("2026-03-29" to 23L, "2026-10-25" to 25L)) {
            val start = LocalDate.parse(date).atStartOfDay(zone).toEpochSecond()
            assertEquals(start + length * 3600, endOfStatusDay(start + 14 * 3600, zone))
        }
    }
}
