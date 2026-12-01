package com.dormpanel.app.today

import android.app.*
import android.content.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.dormpanel.app.MainActivity
import com.dormpanel.app.R
import com.dormpanel.app.calendar.ImportedCalendars
import com.dormpanel.app.f1.F1CalendarService
import com.dormpanel.app.icloud.CloudCalendarService
import com.dormpanel.app.icloud.CloudRange
import com.dormpanel.app.schedule.*
import org.json.JSONArray
import java.security.MessageDigest
import java.time.*

internal class ReminderRuntime private constructor(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("schedule-reminders", Context.MODE_PRIVATE)
    private val history = context.getSharedPreferences("schedule-reminder-receipts", Context.MODE_PRIVATE)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val notices = context.getSystemService(NotificationManager::class.java)
    private val request = Runnable { reconcile() }
    private var live: Feed? = null
    private var observation: AutoCloseable? = null
    private var cold: ColdFeed? = null
    private var completeBroadcasts = mutableListOf<() -> Unit>()
    private var armed: Pair<Instant, String?>? = null
    private var verifyingDelivery: Any? = null

    private data class Feed(val schedule: ScheduleSource, val agenda: TodayAgenda?) {
        fun observe(calendar: Boolean, change: () -> Unit): AutoCloseable {
            if (calendar && agenda != null) return agenda.observe(change)
            schedule.subscribe(change)
            return AutoCloseable { schedule.unsubscribe(change) }
        }
    }

    private class ColdFeed(val feed: Feed, val range: CloudRange, val stop: AutoCloseable) : AutoCloseable {
        override fun close() { stop.close(); feed.schedule.close() }
    }

    fun settings(): ReminderSettings {
        fun lead(key: String) = prefs.getInt(key, 15).takeIf { it in ReminderSettings.allowedLead }
        fun time(key: String) = prefs.getString(key, null)?.let(::parsePanelTime)
        return runCatching {
            val quietStart = time("quietStart")
            val quietEnd = time("quietEnd")
            ReminderSettings(prefs.getBoolean("enabled", false), lead("course"), lead("calendar"), time("allDay"),
                if (quietStart != null && quietEnd != null) TimeWindow(DayOfWeek.entries.toSet(), quietStart, quietEnd) else null)
        }.getOrDefault(ReminderSettings())
    }

    fun update(settings: ReminderSettings): Boolean {
        val saved = prefs.edit().putBoolean("enabled", settings.enabled)
            .putInt("course", settings.courseLead ?: -1).putInt("calendar", settings.calendarLead ?: -1)
            .putString("allDay", settings.allDay?.toString())
            .putString("quietStart", settings.quiet?.start?.toString()).putString("quietEnd", settings.quiet?.end?.toString()).commit()
        if (saved) {
            cancelAlarm()
            if (!settings.enabled) {
                main.removeCallbacks(request)
                finishCold()
            }
            cancelDisabled(settings)
            updateObservation()
            changed()
        }
        return saved
    }

    fun attach(schedule: ScheduleSource, agenda: TodayAgenda): AutoCloseable {
        val feed = Feed(schedule, agenda)
        live?.agenda?.watch(this, null)
        cold?.close()
        cold = null
        live = feed
        verifyingDelivery = null
        updateObservation()
        changed()
        return AutoCloseable {
            if (live === feed) {
                live?.agenda?.watch(this, null)
                live = null
                verifyingDelivery = null
                updateObservation()
                if (completeBroadcasts.isNotEmpty()) changed()
            }
        }
    }

    private fun updateObservation() {
        observation?.close()
        val options = settings()
        observation = if (options.enabled) live?.observe(options.calendarEnabled, ::changed) else null
        if (observation == null) live?.agenda?.watch(this, null)
    }

    fun changed() {
        if (!settings().enabled) return
        main.removeCallbacks(request)
        main.postDelayed(request, 250)
    }

    fun committed() {
        main.post {
            if (!settings().enabled) return@post
            val schedule = live?.schedule
            if (schedule == null) {
                // The existing sync job may have started this process. Recheck the durable store.
                changed()
            } else if (!schedule.applyingSnapshot) {
                schedule.reload { changed() }
            }
        }
    }

    fun broadcast(intent: Intent, done: () -> Unit) {
        armed = null
        if (intent.action == ALARM) {
            intent.getStringExtra(RETRY_DAY)?.let { history.edit().putString(RETRY_DAY, it).apply() }
        }
        if (!settings().enabled) { cancelAlarm(); done(); return }
        if (completeBroadcasts.isEmpty()) main.postDelayed(timeout, 6500)
        completeBroadcasts += done
        val schedule = live?.schedule
        if (schedule != null && !schedule.applyingSnapshot) schedule.reload { changed() }
        changed()
    }

    private fun reconcile(expiredWait: Boolean = false, verified: Result<ScheduleState>? = null) {
        val settings = settings()
        if (!settings.enabled) { finishCold(); return }
        val now = Instant.now()
        val zone = ZoneId.systemDefault()
        val today = now.atZone(zone).toLocalDate()
        val through = today.plusDays(1)
        val range = CloudRange.between(today, through, zone)
        if (cold?.let { it.range != range } == true) {
            cold?.close()
            cold = null
        }
        val feed = live ?: cold?.feed ?: startCold(range, today, through)
        if (live === feed) feed.agenda?.watch(this, range.takeIf { settings.calendarEnabled })
        val checked = verified ?: if (expiredWait && live === feed) Result.failure(ScheduleLocalReadFailed()) else null
        val data = if (checked != null) checked.getOrNull() else feed.schedule.state.takeIf {
            feed.schedule.ready && !feed.schedule.error && !feed.schedule.applyingSnapshot
        }
        val agenda = feed.agenda?.takeIf { settings.calendarEnabled }
            ?.read(today, through, zone, now, forReminder = true, localState = data)
            ?: AgendaWindow(emptyList(), emptyList())
        if (live == null && !expiredWait && (!feed.schedule.ready && !feed.schedule.error || agenda.loading)) return
        if (live != null && completeBroadcasts.isNotEmpty() && !expiredWait && (feed.schedule.applyingSnapshot || !feed.schedule.ready && !feed.schedule.error)) return
        val candidates = reminderCandidates(settings, data, agenda.items, now, zone, through)
        val canNotify = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val duePlan = planReminders(candidates, ::wasDelivered, now, zone, canDeliver = true)
        val mayNotify = canNotify && settings.quiet?.contains(now.atZone(zone)) != true
        if (mayNotify && duePlan.due.isNotEmpty() && live === feed && checked == null) {
            verifyDelivery(feed)
            return
        }
        if (mayNotify)
            duePlan.due.forEach { deliver(it, zone) }
        val next = if (mayNotify)
            planReminders(candidates, { wasDelivered(it) || it in duePlan.due }, now, zone, false).next
        else planReminders(candidates.filter { it.trigger > now }, ::wasDelivered, now, zone, false).next
        val day = today.toString()
        val retry = now.plusSeconds(900)
        if ((data == null || agenda.loading) && retry < next && history.getString(RETRY_DAY, null) != day) arm(retry, day)
        else arm(next)
        finishCold()
    }

    private fun verifyDelivery(feed: Feed) {
        if (verifyingDelivery != null) return
        val ticket = Any()
        verifyingDelivery = ticket
        feed.schedule.readExportSnapshot { result ->
            if (verifyingDelivery !== ticket) return@readExportSnapshot
            verifyingDelivery = null
            if (live === feed) reconcile(verified = result) else changed()
        }
    }

    private val timeout = Runnable { reconcile(expiredWait = true) }

    private fun startCold(range: CloudRange, first: LocalDate, last: LocalDate): Feed {
        val profiles = TermScheduleProfileStore(context)
        val store = ScheduleStores.create(context, profiles)
        val reader = object : ScheduleStore by store {
            override fun load(callback: (Result<ScheduleState>) -> Unit) = store.loadPresentation(callback)
        }
        val schedule = ScheduleSource(reader, profileResolver = profiles::get)
        val active = if (settings().calendarEnabled) {
            val cloud = CloudCalendarService(context, cacheOnly = true)
            val imported = ImportedCalendars.cacheOnly(context)
            val f1 = F1CalendarService.create(context)
            val agenda = TodayAgenda(context, schedule, cloud, imported, f1)
            val feed = Feed(schedule, agenda)
            val observe = feed.observe(calendar = true, ::changed)
            cloud.loadReminderCache(range)
            f1.loadReminderCache(first.year..last.year)
            ColdFeed(feed, range, AutoCloseable {
                observe.close()
                cloud.close()
                imported.close()
                f1.close()
            })
        } else {
            val feed = Feed(schedule, null)
            ColdFeed(feed, range, feed.observe(calendar = false, ::changed))
        }
        cold = active
        if (completeBroadcasts.isEmpty()) main.postDelayed(timeout, 6500)
        return active.feed
    }

    private fun finishCold() {
        verifyingDelivery = null
        main.removeCallbacks(timeout)
        cold?.close()
        cold = null
        val pending = completeBroadcasts
        completeBroadcasts = mutableListOf()
        pending.forEach { it() }
    }

    private fun alarm(flags: Int, retryDay: String? = null) = PendingIntent.getBroadcast(context, 0,
        Intent(context, ScheduleReminderReceiver::class.java).setAction(ALARM).putExtra(RETRY_DAY, retryDay),
        flags or PendingIntent.FLAG_IMMUTABLE)

    private fun arm(next: Instant, retryDay: String? = null) {
        val plan = next to retryDay
        if (armed == plan) return
        val pending = alarm(PendingIntent.FLAG_UPDATE_CURRENT, retryDay) ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), pending)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), pending)
        }
        armed = plan
    }

    private fun cancelAlarm() {
        armed = null
        alarm(PendingIntent.FLAG_NO_CREATE)?.let { alarms.cancel(it); it.cancel() }
    }

    private fun wasDelivered(value: ReminderCandidate): Boolean {
        val current = key(value.key)
        if (history.contains(current)) return true
        val legacy = value.legacyKey?.let(::key) ?: return false
        if (!history.contains(legacy)) return false
        // Pin the old receipt once. Later edits can reorder siblings within the same series and date.
        val sequence = history.getLong(legacy, 0)
        history.edit().putLong(current, sequence).remove(legacy).commit()
        return true
    }

    private fun key(identity: List<String?>) = "event:" + MessageDigest.getInstance("SHA-256")
        .digest(JSONArray(identity).toString().toByteArray()).joinToString("") { "%02x".format(it) }

    private fun deliver(value: ReminderCandidate, zone: ZoneId) {
        val channel = channel(value.kind)
        if (notices.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val key = key(value.key)
        // Persist the receipt first so a process exit cannot duplicate a delivered instance.
        val sequence = history.getLong(RECEIPT_SEQUENCE, 0) + 1
        val receipt = history.edit().putLong(RECEIPT_SEQUENCE, sequence).putLong(key, sequence)
        val events = history.all.filterKeys { it.startsWith("event:") }
        if (events.size >= MAX_RECEIPTS) {
            events.entries.sortedBy { it.value as? Long ?: 0 }.take(events.size - MAX_RECEIPTS + 1)
                .forEach { receipt.remove(it.key) }
        }
        if (!receipt.commit()) return
        val target = Intent(context, MainActivity::class.java)
            .setAction(OPEN)
            .setData(android.net.Uri.Builder().scheme("dormpanel-reminder").authority("event").appendPath(key).build())
            .putExtra("kind", value.kind.name).putExtra("day", value.day.toString())
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val action = PendingIntent.getActivity(context, 0, target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val time = value.start.atZone(zone).toLocalTime().withSecond(0).withNano(0)
        val detail = listOf("${value.kind.label} · $time", value.detail).filter { it.isNotBlank() }.joinToString("  ")
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_schedule_reminder)
            .setContentTitle(value.title).setContentText(detail).setContentIntent(action).setAutoCancel(true)
            .setWhen(value.start.toEpochMilli()).setTimeoutAfter(3_600_000L)
            .setExtras(android.os.Bundle().apply { putBoolean(ALL_DAY, value.allDay) })
            .build()
        runCatching { notices.notify(key, 0, notification) }
    }

    private fun cancelDisabled(settings: ReminderSettings) {
        notices.activeNotifications.forEach {
            val cancel = when (it.notification.channelId) {
                channel(ReminderKind.COURSE) -> !settings.enabled || settings.courseLead == null
                channel(ReminderKind.CALENDAR) -> !settings.enabled ||
                    (if (it.notification.extras.getBoolean(ALL_DAY)) settings.allDay == null else settings.calendarLead == null)
                else -> false
            }
            if (cancel) notices.cancel(it.tag, it.id)
        }
    }

    fun ensureChannels() {
        for (kind in ReminderKind.entries) notices.createNotificationChannel(
            NotificationChannel(channel(kind), "${kind.label}提醒", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun channel(kind: ReminderKind) = "schedule-reminders-${kind.name.lowercase(java.util.Locale.ROOT)}"

    companion object {
        private const val RECEIPT_SEQUENCE = "deliverySequence"
        private const val MAX_RECEIPTS = 2048
        private const val ALL_DAY = "scheduleAllDay"
        private const val RETRY_DAY = "retryDay"
        const val ALARM = "com.dormpanel.app.SCHEDULE_REMINDER"
        const val OPEN = "com.dormpanel.app.OPEN_SCHEDULE_REMINDER"
        private var instance: ReminderRuntime? = null
        fun get(context: Context) = instance ?: ReminderRuntime(context.applicationContext).also { instance = it }
    }
}

class ScheduleReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(ReminderRuntime.ALARM, Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) return
        val pending = goAsync()
        ReminderRuntime.get(context).apply { ensureChannels(); broadcast(intent) { pending.finish() } }
    }
}

class ReminderApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val reminders = ReminderRuntime.get(this)
        ScheduleCommitSignals.changed = reminders::committed
    }
}
