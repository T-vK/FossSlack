package io.github.tvk.fossslack

/** Slack emoji shortcode including both colons. Expiration is in epoch seconds, or zero for no expiry. */
data class ProfileStatus(val text: String = "", val emoji: String = "", val expiresAt: Long = 0)

/** One upcoming status for this workspace. Both timestamps use epoch seconds. */
data class ScheduledStatus(val status: ProfileStatus, val startsAt: Long)

// Work with the local calendar day, including 23- and 25-hour days.
internal fun endOfStatusDay(start: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Long =
    java.time.Instant.ofEpochSecond(start).atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toEpochSecond()
