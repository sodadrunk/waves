package io.waves.shows

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShowCadenceTest {
    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour
    private val now = 1_000 * day

    @Test
    fun theUsualGapIsTheMedianOfTheNewestTen() {
        assertEquals(1.0, ShowCadence.usualGapDays((0..30).map { now - it * day }))
        assertEquals(7.0, ShowCadence.usualGapDays((0..5).map { now - it * 7 * day }))
        // Weekdays: mostly a day apart.
        assertEquals(1.0, ShowCadence.usualGapDays(listOf(0, 1, 2, 3, 4, 7, 8, 9, 10, 11).map { now - it * day }))
        // Older episodes say nothing of today's rhythm: once monthly, now daily.
        assertEquals(1.0, ShowCadence.usualGapDays((0..10).map { now - it * day } + (1..20).map { now - 10 * day - it * 30 * day }))
    }

    @Test
    fun tooFewEpisodesOrOnesPutOutTogetherTellNothing() {
        assertEquals(7.0, ShowCadence.usualGapDays(listOf(now, now - day)))
        assertEquals(7.0, ShowCadence.usualGapDays(listOf(now, now - 60_000, now - 120_000)))
        assertEquals(listOf(day), ShowCadence.gaps(listOf(now, now - 60_000, now - day - 60_000)))
    }

    @Test
    fun aShowHasEndedAfterHalfAYearOrTwentyOfItsGaps() {
        assertFalse(ShowCadence.hasEnded(now - 170 * day, 7.0, now))
        assertTrue(ShowCadence.hasEnded(now - 190 * day, 7.0, now))
        assertFalse(ShowCadence.hasEnded(now - 190 * day, 30.0, now))
        assertTrue(ShowCadence.hasEnded(now - 601 * day, 30.0, now))
    }
}
