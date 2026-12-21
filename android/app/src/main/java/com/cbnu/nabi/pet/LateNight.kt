package com.cbnu.nabi.pet

import java.time.LocalTime

/**
 * "Still up this late?" check for the overlay cat. When the phone is turned on late at night, 나비
 * asks what's keeping the user up, and tapping 나비 opens the chat on that question.
 *
 * Late = 23:00–04:00, or from an evening target bedtime (마이페이지 › 수면 목표) until 04:00.
 */
object LateNight {
    private val NIGHT_START: LocalTime = LocalTime.of(23, 0)
    private val NIGHT_END: LocalTime = LocalTime.of(4, 0)

    /** At most one question per this many minutes, however often the screen is turned on. */
    const val COOLDOWN_MS = 30 * 60 * 1000L

    fun isLate(now: LocalTime, goalBedtime: LocalTime?): Boolean {
        if (now < NIGHT_END || now >= NIGHT_START) return true
        // An evening bedtime goal (e.g. 22:30) that has already passed. A goal after midnight is
        // already inside the 23:00–04:00 window.
        val bed = goalBedtime ?: return false
        return bed >= LocalTime.NOON && now >= bed
    }

    fun parseGoal(s: String?): LocalTime? = s?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
}
