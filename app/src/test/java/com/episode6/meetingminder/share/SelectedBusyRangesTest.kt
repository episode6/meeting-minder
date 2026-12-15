package com.episode6.meetingminder.share

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import com.episode6.meetingminder.model.BusyRange
import com.episode6.meetingminder.model.testCalendarEvent
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Test

class SelectedBusyRangesTest {

    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 12, 14)

    private fun at(day: LocalDate, hour: Int, minute: Int = 0): Instant = day.atTime(hour, minute).atZone(zone).toInstant()
    private fun at(hour: Int, minute: Int = 0) = at(today, hour, minute)

    @Test
    fun sortsByStartTime_whateverOrderThePicksCameIn() {
        val late = testCalendarEvent(1, at(16, 30), at(17, 30))
        val early = testCalendarEvent(2, at(11, 45), at(12, 45))
        val middle = testCalendarEvent(3, at(13), at(13, 30))
        val picks = listOf(late, early, middle).associate { it.key to BusyRange(it.begin, it.end) }

        val ranges = selectedBusyRanges(today, zone, picks, listOf(late, early, middle))

        assertThat(ranges).containsExactly(
            BusyRange(at(11, 45), at(12, 45)),
            BusyRange(at(13), at(13, 30)),
            BusyRange(at(16, 30), at(17, 30)),
        )
    }

    @Test
    fun leavesOutAPickWhoseStoredTimeIsOnAnotherDay() {
        val stays = testCalendarEvent(1, at(14), at(14, 55))
        val moved = testCalendarEvent(2, at(14), at(14, 30))
        val tomorrow = today.plusDays(1)
        val picks = mapOf(
            stays.key to BusyRange(stays.begin, stays.end),
            moved.key to BusyRange(at(tomorrow, 14), at(tomorrow, 14, 30)),
        )

        val ranges = selectedBusyRanges(today, zone, picks, listOf(stays))

        assertThat(ranges).containsExactly(BusyRange(at(14), at(14, 55)))
    }

    @Test
    fun leavesOutAFreshTimeOnAnotherDay() {
        val tomorrow = today.plusDays(1)
        val event = testCalendarEvent(1, at(14), at(14, 30))
        val movedTomorrow = event.copy(begin = at(tomorrow, 14), end = at(tomorrow, 14, 30))
        val picks = mapOf(event.key to BusyRange(event.begin, event.end))

        assertThat(selectedBusyRanges(today, zone, picks, listOf(movedTomorrow))).isEmpty()
    }

    @Test
    fun leavesOutARangeEndingAtTheDaysMidnight() {
        val yesterday = today.minusDays(1)
        val endsAtMidnight = testCalendarEvent(1, at(yesterday, 23), at(today, 0))
        val picks = mapOf(endsAtMidnight.key to BusyRange(endsAtMidnight.begin, endsAtMidnight.end))

        assertThat(selectedBusyRanges(today, zone, picks, listOf(endsAtMidnight))).isEmpty()
    }

    @Test
    fun keepsARangeCrossingMidnightIntoTheDay_whole() {
        val yesterday = today.minusDays(1)
        val overnight = testCalendarEvent(1, at(yesterday, 23), at(today, 1))
        val picks = mapOf(overnight.key to BusyRange(overnight.begin, overnight.end))

        assertThat(selectedBusyRanges(today, zone, picks, emptyList())).containsExactly(BusyRange(at(yesterday, 23), at(today, 1)))
    }
}
