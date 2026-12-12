package com.dormpanel.app.today

import android.content.Context
import android.content.SharedPreferences
import com.dormpanel.app.calendar.*
import com.dormpanel.app.f1.F1CalendarService
import com.dormpanel.app.icloud.*
import com.dormpanel.app.schedule.*
import java.time.*

internal data class AgendaWindow(val items: List<CalendarAgendaItem>, val status: List<String>, val loading: Boolean = false)

internal class TodayAgenda(
    context: Context,
    private val schedule: ScheduleSource,
    private val cloud: CloudCalendarService,
    private val imported: ImportedCalendars,
    private val f1: F1CalendarService,
) {
    private val birthdays = BirthdayStore(context)
    private val display = CalendarDisplaySettings(context)

    fun observe(change: () -> Unit, observeSchedule: Boolean = true): AutoCloseable {
        val preference = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> change() }
        if (observeSchedule) schedule.subscribe(change)
        cloud.addListener(change)
        imported.addListener(change)
        f1.addListener(change)
        f1.addStatusListener(change)
        birthdays.listen(preference)
        display.listen(preference)
        return AutoCloseable {
            if (observeSchedule) schedule.unsubscribe(change)
            cloud.removeListener(change)
            imported.removeListener(change)
            f1.removeListener(change)
            f1.removeStatusListener(change)
            birthdays.unlisten(preference)
            display.unlisten(preference)
        }
    }

    fun watch(owner: Any, range: CloudRange?) = cloud.watch(owner, range)

    fun setReminderDemand(enabled: Boolean) = f1.setReminderDemand(enabled)

    fun observeF1(change: () -> Unit): AutoCloseable {
        f1.addStatusListener(change)
        return AutoCloseable { f1.removeStatusListener(change) }
    }

    fun readF1Reminders(first: LocalDate, last: LocalDate, zone: ZoneId): AgendaWindow {
        if (!f1.settings.reminders.active) return AgendaWindow(emptyList(), emptyList())
        val items = f1.reminderEvents().filter { it.session.day(zone) in first..last }
            .map { CalendarAgendaItem.Formula1(it, zone, f1.settings.reminders.lead) }
        return AgendaWindow(items, emptyList(), f1.loadingReminderCache(first.year..last.year))
    }

    fun read(first: LocalDate, last: LocalDate, zone: ZoneId, now: Instant,
        forReminder: Boolean = false,
        localState: ScheduleState? = schedule.state.takeIf { schedule.ready && !schedule.error && !schedule.applyingSnapshot },
    ): AgendaWindow {
        val range = CloudRange.between(first, last, zone)
        val local = localState?.events.orEmpty()
        val imports = imported.window(first, last, zone, reuseCovering = true)
        val showBirthdays = display.shows(CalendarDisplaySettings.Option.BIRTHDAYS)
        val birthdayLoad = if (showBirthdays) birthdays.load() else null
        val birth = birthdayWindow(birthdayLoad?.records.orEmpty(), first, last)
            .map { CalendarAgendaItem.Birthday(it, zone) }.toList()
        val remote = range.months.associate { month ->
            month.month to cloud.events(CloudRange(setOf(month))).map { CalendarAgendaItem.Cloud(it, zone) }
        }
        val races = if (forReminder) f1.reminderEvents().map {
            CalendarAgendaItem.Formula1(it, zone, f1.settings.reminders.lead.takeIf { _ -> f1.settings.reminders.active })
        } else f1.events.map { CalendarAgendaItem.Formula1(it, zone) }
        val days = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.toList()
        val importsForProjection = imports?.events.orEmpty().filterNot {
            forReminder && localState == null && it.event.originalIdentity != null
        }
        val items = projectCalendarPage(days, zone, ScheduleState(events = local), remote, races, importsForProjection,
            overlay = false, birthdays = birth).flatMap { day ->
            day.entries.filterIsInstance<CalendarPageEntry.Event>().map { it.item }
        }.distinctBy { it.identity }.sortedBy { it.start }
        val status = buildList {
            if (schedule.error) add("本机日程读取失败")
            else if (!schedule.ready || schedule.applyingSnapshot) add("本机日程加载中")
            if (imported.loading || imports == null && imported.sources.any { it.visible }) add("导入日历加载中")
            if (imported.loadError != null || imported.webcalLoadError || imports?.unavailable?.isNotEmpty() == true)
                add("部分导入日历不可用")
            if (imported.sources.any { source ->
                source.visible && source.webcal?.let {
                    it.error != null || it.successAt <= 0 ||
                        it.automatic && now.toEpochMilli() - it.successAt > it.minutes * 120_000L
                } == true
            }) add("订阅日历不可用或缓存过期")
            if (cloud.isBusy || cloud.diagnosticIssue != null || cloud.selectionNeedsReview() ||
                cloud.connected && cloud.selected.isNotEmpty() && cloud.hasStaleData(range)) add(cloud.connectionLabel(range))
            if (birthdayLoad != null && birthdayLoad.invalidCount > 0) add("部分生日无法读取")
            if (f1.settings.enabled && (first.year..last.year).any { f1.season(it) == null || f1.stale(it) })
                add("F1 日历不可用或缓存过期")
        }
        return AgendaWindow(items, status, imported.loading || imports == null && imported.sources.any { it.visible } ||
            cloud.isBusy || cloud.loadingReminderCache || f1.loadingReminderCache(first.year..last.year))
    }
}
