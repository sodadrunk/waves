package io.waves.refresh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RefreshPlanTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private val now = 1_000 * day

    /** Twelve episodes [gap] apart, the newest [newestAgo] before now. */
    private fun every(gap: Long, newestAgo: Long) = (0..11).map { now - newestAgo - it * gap }

    private fun wait(dates: List<Long>) = RefreshPlan.nextCheckAt(dates, now) - now

    @Test
    fun aDailyShowIsLookedAtHourlyAroundItsHourAndEverySixHoursOtherwise() {
        assertEquals(6 * hour, wait(every(day, newestAgo = hour)))
        // The next look isn't put off past the start of the time its episode is expected in.
        assertEquals(96 * minute, wait(every(day, newestAgo = 20 * hour)))
        assertEquals(hour, wait(every(day, newestAgo = 22 * hour)))
        assertEquals(hour, wait(every(day, newestAgo = 29 * hour)))
        // Well overdue, it is no longer expected any minute.
        assertEquals(6 * hour, wait(every(day, newestAgo = 31 * hour)))
    }

    @Test
    fun aWeeklyShowIsLookedAtEveryThreeHoursAroundItsDayAndTwiceADayOtherwise() {
        assertEquals(12 * hour, wait(every(7 * day, newestAgo = 2 * day)))
        assertEquals(3 * hour, wait(every(7 * day, newestAgo = 7 * day - 6 * hour)))
        assertEquals(3 * hour, wait(every(7 * day, newestAgo = 8 * day)))
        assertEquals(12 * hour, wait(every(7 * day, newestAgo = 9 * day)))
    }

    @Test
    fun aWeekdayShowIsExpectedTheNextDayAndAfterTheWeekend() {
        // Monday to Friday: four gaps of a day, then three days from Friday's to Monday's.
        val gaps = listOf(1, 1, 1, 1, 3, 1, 1, 1, 1, 3).map { it * day }
        fun fridayAgo(ago: Long): List<Long> {
            var date = now - ago
            return listOf(date) + gaps.map { gap -> (date - gap).also { date = it } }
        }
        // Saturday at its hour: might a weekend one come? Hourly.
        assertEquals(hour, wait(fridayAgo(day)))
        // Sunday: no; a look every six hours until Monday's is near.
        assertEquals(6 * hour, wait(fridayAgo(2 * day)))
        // Monday at its hour: every three hours, as for any gap of three days.
        assertEquals(3 * hour, wait(fridayAgo(3 * day)))
    }

    @Test
    fun aShowGoneSilentIsLookedAtOnceADayAndOneTooNewToTellEveryThreeHours() {
        assertEquals(24 * hour, wait(every(7 * day, newestAgo = 200 * day)))
        // A monthly show isn't silent at half a year: twenty of its gaps.
        assertTrue(wait(every(30 * day, newestAgo = 200 * day)) < 24 * hour)
        assertEquals(3 * hour, wait(listOf(now - day, now - 2 * day)))
        assertEquals(3 * hour, wait(emptyList()))
        // Episodes put out together leave no gap to go by.
        assertEquals(3 * hour, wait(listOf(now - day, now - day, now - day - minute)))
    }

    @Test
    fun aDateStillToComeCountsAsNow() {
        // A premiere announced for tomorrow: as if its episode had just come out.
        assertEquals(6 * hour, wait(every(day, newestAgo = 0)))
        assertEquals(6 * hour, wait(listOf(now + day) + every(day, newestAgo = day)))
    }

    @Test
    fun aFailingFeedIsRetriedAfterAQuarterOfAnHourThenTwiceAsLongUpToSixHours() {
        assertEquals(listOf(15 * minute, 30 * minute, hour, 2 * hour, 4 * hour, 6 * hour, 6 * hour), (1..7).map { RefreshPlan.retryAt(it, now) - now })
        assertEquals(6 * hour, RefreshPlan.retryAt(500, now) - now)
    }
}
