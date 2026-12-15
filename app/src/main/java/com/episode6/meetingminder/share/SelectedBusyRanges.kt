package com.episode6.meetingminder.share

import com.episode6.meetingminder.model.BusyRange
import com.episode6.meetingminder.model.CalendarEvent
import com.episode6.meetingminder.model.EventKey
import java.time.LocalDate
import java.time.ZoneId

/**
 * The merged busy ranges a share of [date]'s [selections] says (TODO.md §4.2), sorted by
 * start time whatever order the meetings were picked in: each selected event at its freshly
 * loaded time when [events] still has it — same re-timing rule as the alarm reconcile, so a
 * meeting moved after it was selected shares where it is now — and at its stored time (the
 * map's value) otherwise. Used for the share itself and to tell whether the selection still
 * matches what was shared.
 *
 * A range that doesn't reach into [date] (in [zone]) is left out. `AlarmMaintainer` reads a
 * pick's day with the days either side and re-times the pick to wherever its meeting went,
 * so a meeting moved to another day leaves the pick holding that day's time; shared under
 * [date] it would list another day's meeting, out of order, as if it were on this one. A
 * range that only crosses midnight into [date] still counts and is shared whole.
 */
fun selectedBusyRanges(
    date: LocalDate,
    zone: ZoneId,
    selections: Map<EventKey, BusyRange>,
    events: List<CalendarEvent>,
): List<BusyRange> {
    val fresh = events.associateBy { it.key }
    val dayBegin = date.atStartOfDay(zone).toInstant()
    val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant()
    return ScheduleTextFormatter.merge(
        selections.map { (key, stored) -> fresh[key]?.let { BusyRange(it.begin, it.end) } ?: stored }
            .filter { it.begin < dayEnd && it.end > dayBegin },
    )
}
