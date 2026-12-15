package com.episode6.meetingminder.store.sideeffects

import android.util.Log
import com.episode6.meetingminder.data.calendar.CalendarFilter
import com.episode6.meetingminder.data.calendar.CalendarRepository
import com.episode6.meetingminder.data.calendar.ShareMode
import com.episode6.meetingminder.data.calendar.effectiveCalendarFilter
import com.episode6.meetingminder.data.calendar.excludeDeclined
import com.episode6.meetingminder.data.calendar.excludeOwnBlocks
import com.episode6.meetingminder.data.calendar.shareMode
import com.episode6.meetingminder.data.db.BusyBlockDao
import com.episode6.meetingminder.data.db.ChangeSnapshotDao
import com.episode6.meetingminder.data.db.ChangeSnapshotEntity
import com.episode6.meetingminder.data.db.DayPlanDao
import com.episode6.meetingminder.data.db.decodeBusyRanges
import com.episode6.meetingminder.data.db.decodeScheduleChanges
import com.episode6.meetingminder.data.db.encodeBusyRanges
import com.episode6.meetingminder.data.db.encodeChangeSnapshotEvents
import com.episode6.meetingminder.data.settings.BusySync
import com.episode6.meetingminder.data.settings.SettingsRepository
import com.episode6.meetingminder.model.BusyRange
import com.episode6.meetingminder.model.CalendarEvent
import com.episode6.meetingminder.monitor.ChangeMonitor
import com.episode6.meetingminder.share.BusyCalendarSyncer
import com.episode6.meetingminder.share.ScheduleTextFormatter
import com.episode6.meetingminder.share.selectedBusyRanges
import com.episode6.meetingminder.store.AppState
import com.episode6.meetingminder.store.MarkNotShared
import com.episode6.meetingminder.store.PendingShare
import com.episode6.meetingminder.store.PermissionsMaybeChanged
import com.episode6.meetingminder.store.SetPendingShare
import com.episode6.meetingminder.store.ShareFinished
import com.episode6.meetingminder.store.ShareDay
import com.episode6.meetingminder.store.SyncBusyCalendar
import com.episode6.redux.Action
import com.episode6.redux.sideeffects.SideEffect
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

private const val TAG = "MeetingMinderShare"

/**
 * "Share schedule" / "Share again" / "Re-share" / "Share update" / "Mark as not shared"
 * (TODO.md §4.2/§4.3). [ShareDay] formats the day's *selected* events into busy-range text
 * with [ScheduleTextFormatter] ([selectedBusyRanges]: each selection's freshly loaded
 * begin/end when the provider still has the event, its stored `selected_event` times
 * otherwise, and neither when that time doesn't reach into the day: a pick whose meeting
 * moved to another day is re-timed there by `AlarmMaintainer`), records `day_plan.shared_at`/`shared_snapshot` (the merged ranges) and the
 * `change_snapshot` baseline (every event on the day — selected or not, meeting or not —
 * that `monitor/ChangeDetector` compares a fresh read against), restarts monitoring
 * ([ChangeMonitor.onShareChanged], which also cancels the day's notification), then hands
 * the text to `Navigation.kt` via [SetPendingShare]: `ShareCompat` needs a real Activity
 * context and must never launch from a receiver (§4.2), so the chooser call happens in the
 * UI layer, not here. [MarkNotShared] clears that bookkeeping back out, stops monitoring
 * and deletes the day's busy blocks.
 *
 * With busy-calendar sync on (§4.7), the share also fans out [SyncBusyCalendar] with the
 * ranges it just formatted — **after** [SetPendingShare], so the chooser never waits on
 * provider IO, and after the baseline was written, so the blocks the sync then inserts
 * can't be read back as changes (`BusyCalendarSyncSideEffects` does the writing; the
 * baseline comes from an already `excludeOwnBlocks`-filtered read either way). That order
 * is load-bearing; keep it. In [ShareMode.SYNC_ONLY] (the sync is effective and Settings'
 * "Also send a schedule text" is off) there is no chooser: the day's bookkeeping is recorded
 * the same way, the share ends at once ([ShareFinished]) and the [SyncBusyCalendar] it fans
 * out carries the `shared_at` it recorded: the sync announces its success (the only visible
 * outcome) and, if it writes nothing, undoes that record, since here the sync *is* the share.
 *
 * The selection and plan are read from Room and the day's events from the store only when
 * they are loaded (otherwise straight from the provider, with the same calendar filter and
 * "show declined" toggle `LoadDayEventsSideEffects`/`monitor.ChangeMonitor` apply — TODO.md
 * §5 PR-12 — so a cold-process "Share update" writes the same baseline a warm one would),
 * because "Share update" can arrive from a notification into a cold process whose store
 * hasn't loaded anything yet. A day that was already shared and has changed since (recorded
 * changes, or busy ranges that no longer match the last share) gets the `Update:` text,
 * minus the meetings that have already ended (the baseline, `shared_snapshot` and the busy
 * blocks still get every range). If
 * the day can't be read at all, the share still goes out but no baseline is kept, rather
 * than one that would report every meeting as new.
 *
 * We can't know whether the user actually sent anything from the chooser (§4.2), so
 * "shared" is recorded as soon as the tap is handled, same moment the text is handed off
 * to be shown — there is no later confirmation to wait for.
 */
@ContributesTo(AppScope::class)
interface ShareDaySideEffects {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Provides @IntoSet
    fun shareDay(
        dayPlanDao: DayPlanDao,
        changeSnapshotDao: ChangeSnapshotDao,
        repository: CalendarRepository,
        changeMonitor: ChangeMonitor,
        busyBlockDao: BusyBlockDao,
        settings: SettingsRepository,
        clock: Clock,
    ): SideEffect<AppState> = sideEffect {
        actions.filterIsInstance<ShareDay>().flatMapMerge { action ->
            flow {
                val date = action.date
                try {
                    val prefs = settings.current()
                    val events = currentState().eventsByDay[date]?.events ?: run {
                        // computed only when an override exists, same as ChangeMonitor.runCheck
                        val filter = if (prefs.calendarOverrides.isEmpty()) {
                            CalendarFilter.Visible
                        } else {
                            effectiveCalendarFilter(repository.calendars(), prefs.calendarOverrides)
                        }
                        repository.readDay(date, filter, prefs.showDeclined, busyBlockDao.eventIds())
                    }
                    val selections = dayPlanDao.selectedEventsOn(date)
                    val busyRanges = selectedBusyRanges(
                        date,
                        clock.zone,
                        selections.associate { it.key to BusyRange(Instant.ofEpochMilli(it.beginMillis), Instant.ofEpochMilli(it.endMillis)) },
                        events.orEmpty(),
                    )
                    val plan = dayPlanDao.dayPlanOn(date)
                    val isUpdate = plan?.sharedAt != null && (
                        changeSnapshotDao.forDate(date)?.let { decodeScheduleChanges(date, it.changesJson) }.orEmpty().isNotEmpty() ||
                            plan.sharedSnapshot?.let(::decodeBusyRanges) != busyRanges
                        )
                    val shareTime = clock.instant()
                    val text = ScheduleTextFormatter.format(date, busyRanges, clock.zone, now = shareTime, isUpdate = isUpdate)
                    val now = shareTime.toEpochMilli()

                    dayPlanDao.markShared(date, now, encodeBusyRanges(busyRanges))
                    if (events != null) {
                        changeSnapshotDao.upsert(
                            ChangeSnapshotEntity(
                                date = date,
                                takenAt = now,
                                eventsJson = encodeChangeSnapshotEvents(events, selections.mapTo(mutableSetOf()) { it.key }),
                            ),
                        )
                    } else {
                        changeSnapshotDao.delete(date)
                    }
                    changeMonitor.onShareChanged(date)
                    if (repository.shareModeFor(prefs.busySync) == ShareMode.SYNC_ONLY) {
                        emit(ShareFinished)
                        emit(SyncBusyCalendar(date, busyRanges, syncOnlySharedAt = now))
                    } else {
                        emit(SetPendingShare(PendingShare.next(date, text, ScheduleTextFormatter.subject(date))))
                        // the chooser is on its way; the provider writes happen alongside it
                        // (TODO.md §4.7), never before it, and never when the feature is off
                        if (prefs.busySync.enabled) emit(SyncBusyCalendar(date, busyRanges))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // nothing was handed to the UI, so nothing will close a sheet: end the
                    // share in flight here or the FAB stays dead until the process dies
                    Log.w(TAG, "could not share $date", e)
                    emit(ShareFinished)
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Provides @IntoSet
    fun markNotShared(
        dayPlanDao: DayPlanDao,
        changeSnapshotDao: ChangeSnapshotDao,
        changeMonitor: ChangeMonitor,
        busyCalendarSyncer: BusyCalendarSyncer,
    ): SideEffect<AppState> = sideEffect {
        actions.filterIsInstance<MarkNotShared>().flatMapMerge { action ->
            flow<Action> {
                dayPlanDao.clearShared(action.date)
                changeSnapshotDao.delete(action.date)
                changeMonitor.onShareChanged(action.date)
                // the day's busy blocks go with its bookkeeping, from inside this effect
                // rather than a second one listening for the same action, so they are
                // cleared in one order (and never half-way through a sync: every pass takes
                // the syncer's lock, and a sync that arrives after this sees shared_at
                // already null and skips — see BusyCalendarSyncer.sync)
                try {
                    busyCalendarSyncer.clear(action.date)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SecurityException) {
                    Log.w(TAG, "could not clear ${action.date}'s busy blocks", e)
                    emit(PermissionsMaybeChanged)
                } catch (e: Exception) {
                    Log.w(TAG, "could not clear ${action.date}'s busy blocks", e)
                }
            }
        }
    }
}

/**
 * [shareMode] over a fresh calendar list, read only when the sync is on at all. A list that
 * can't be read is [ShareMode.TEXT]: the chooser still opens, and the fanned-out sync
 * reports its own failure.
 */
private suspend fun CalendarRepository.shareModeFor(busySync: BusySync): ShareMode {
    if (!busySync.enabled) return ShareMode.TEXT
    return try {
        shareMode(busySync, calendars())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "could not read the calendars to pick the share mode", e)
        ShareMode.TEXT
    }
}

/**
 * The whole day from the provider with the current calendar filter and "show declined"
 * toggle applied (the same read `LoadDayEventsSideEffects`/`monitor.ChangeMonitor` do), or
 * null when it can't be read (calendar access revoked).
 */
private suspend fun CalendarRepository.readDay(
    date: LocalDate,
    filter: CalendarFilter,
    showDeclined: Boolean,
    ownBlocks: Set<Long>,
): List<CalendarEvent>? = try {
    eventsOn(date, filter).excludeDeclined(showDeclined).excludeOwnBlocks(ownBlocks)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w(TAG, "could not read $date to share it", e)
    null
}
