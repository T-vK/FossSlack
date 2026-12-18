package io.github.tvk.fossslack

import org.junit.Assert.*
import org.junit.Test

class ArchiveTest {
    private val me = Account("Northwind", "T1", "Sam", "U1")
    private val room = Room("C1", "design", false, slackNotifyMode = NotifyMode.MENTIONS)

    @Test fun delayedPreviewCorrectsCountOnlySnapshotWithoutPromotingSubsequentChatter() {
        val archive = Archive()
        val first = archive.apply(me, room.copy(latest = "12", mentions = 1, unread = 3), null)
        assertEquals("12", first.regular()!!.latest)
        val resolved = archive.apply(me, first.copy(lastMention = "10.000003"), first)
        assertEquals("10.000003", resolved.regular()!!.latest)
        val more = archive.apply(me, room.copy(latest = "23", mentions = 1, unread = 14), resolved)
        assertEquals("10.000003", more.regular()!!.latest)
        assertEquals(1, more.regular()!!.unread)
        assertEquals("23", more.latest)
        assertEquals(14, more.unread)
        val another = archive.apply(me, room.copy(latest = "29", mentions = 2, unread = 16), more)
        assertEquals("29", another.regular()!!.latest)
        val corrected = archive.apply(me, another.copy(lastMention = "27.000003"), another)
        assertEquals("27.000003", corrected.regular()!!.latest)
    }

    @Test fun mutedDmCanBeRestoredLocallyAndThenReturnedToSlackControl() {
        val archive = Archive()
        val dm = Room("D1", "Kai", true, slackNotifyMode = NotifyMode.MUTED)
        val unmuted = archive.update(me, dm, dm, NotifyMode.ALL)
        assertNotNull(unmuted.regular())
        val refreshed = archive.apply(me, dm.copy(unread = 1), unmuted)
        assertEquals(1, refreshed.regular()!!.unread)
        assertNull(archive.update(me, refreshed, refreshed, null).regular())
    }
}
