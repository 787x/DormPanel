package com.dormpanel.app.today

import android.app.*
import android.content.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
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
import java.io.File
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
    private var playingForBroadcast = false
    private val finishAfterAudio = mutableListOf<() -> Unit>()
    private var alarmFailure = false
    private var armed: Pair<Instant, String?>? = null
    private var verifyingDelivery: Any? = null
    private var readingLocal: Any? = null
    private var generation = 0L
    private val sources = ReminderSources(context)
    private val journal = ReminderJournal(AtomicFile(File(context.filesDir, "reminder-journal.json"))) {
        history.all.mapNotNull { (id, value) ->
            if (id.startsWith("event:") && value is Long) id to value else null
        }.toMap()
    }
    private val audio = ReminderAudio(context)
    private val recordListeners = linkedSetOf<() -> Unit>()
    private var popup: ((List<ReminderEvent>) -> Boolean)? = null
    private var blackout = false
    private var lastAudioBatch: Long? = null

    fun setPopup(listener: ((List<ReminderEvent>) -> Boolean)?) { popup = listener }

    fun setBlackout(value: Boolean) {
        blackout = value
        if (value && !presentation().blackoutSound) audio.stop()
    }

    fun previewSound(options: ReminderPresentation, done: (ReminderAudioResult) -> Unit) = audio.play(options, done)

    fun observeRecords(listener: () -> Unit): AutoCloseable {
        recordListeners.add(listener)
        return AutoCloseable { recordListeners.remove(listener) }
    }

    fun records() = runCatching { journal.records() }.onFailure(::logJournalFailure).getOrNull()

    fun acknowledge(ids: Set<String>) = updateRecords(ids) { it.copy(read = true) }
    fun clearRecords(ids: Set<String>) = updateRecords(ids) { null }

    private fun updateRecords(ids: Set<String>, update: (ReminderEvent) -> ReminderEvent?): Boolean {
        val saved = runCatching { journal.update(ids, update) }.onFailure(::logJournalFailure).isSuccess
        if (saved) recordsChanged()
        return saved
    }

    private fun recordsChanged() = recordListeners.toList().forEach { listener ->
        runCatching(listener).onFailure { Log.w(TAG, "刷新提醒记录失败", it) }
    }

    private fun logJournalFailure(error: Throwable) { Log.w(TAG, "提醒记录暂不可用", error) }

    fun presentation() = ReminderPresentation(
        prefs.getBoolean("visual", true), prefs.getBoolean("sound", true),
        ReminderTone.entries.firstOrNull { it.name == prefs.getString("tone", null) } ?: ReminderTone.SOFT,
        ReminderVolume.entries.firstOrNull { it.name == prefs.getString("volume", null) } ?: ReminderVolume.LOW,
        prefs.getBoolean("blackoutSound", false), prefs.getBoolean("mixMedia", false),
    )

    fun todoChoices(selected: Set<String>, done: (List<TodoReminderSource>) -> Unit) {
        val schedule = live?.schedule
        if (schedule == null) sources.choices(null, selected, done)
        else schedule.readExportSnapshot { sources.choices(it.getOrNull(), selected, done) }
    }

    private val todoChoiceListeners = linkedSetOf<() -> Unit>()

    fun observeTodoChoices(listener: () -> Unit): AutoCloseable {
        val schedule = live?.schedule
        todoChoiceListeners.add(listener)
        schedule?.subscribe(listener)
        return AutoCloseable {
            todoChoiceListeners.remove(listener)
            schedule?.unsubscribe(listener)
        }
    }

    fun schedulingUnavailable() = alarmFailure

    fun disabledChannels(): List<String> = ReminderKind.entries.filter {
        notices.getNotificationChannel(channel(it))?.importance == NotificationManager.IMPORTANCE_NONE
    }.map { it.label }

    fun localDataChanged() {
        main.post {
            todoChoiceListeners.toList().forEach { it() }
            if (settings().let { it.enabled && it.todo.enabled }) changed()
        }
    }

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
        fun deadline(key: String, default: DeadlineReminder) = DeadlineReminder(
            prefs.getBoolean("$key.enabled", false), prefs.getInt("$key.lead", default.lead),
            prefs.getInt("$key.second", default.second ?: -1).takeUnless { it == -1 }, time("$key.dateAt") ?: default.dateAt)
        val defaults = ReminderSettings()
        return runCatching {
            val quietStart = time("quietStart")
            val quietEnd = time("quietEnd")
            ReminderSettings(prefs.getBoolean("enabled", false), lead("course"), lead("calendar"), time("allDay"),
                if (quietStart != null && quietEnd != null) TimeWindow(DayOfWeek.entries.toSet(), quietStart, quietEnd) else null,
                deadline("todo", defaults.todo), deadline("homework", defaults.homework), deadline("exam", defaults.exam),
                prefs.getStringSet("todo.sources", emptySet()).orEmpty().toSet())
        }.getOrDefault(ReminderSettings())
    }

    fun update(settings: ReminderSettings, presentation: ReminderPresentation = presentation()): Boolean {
        val editor = prefs.edit()
        fun saveDeadline(key: String, value: DeadlineReminder) {
            editor.putBoolean("$key.enabled", value.enabled).putInt("$key.lead", value.lead)
                .putInt("$key.second", value.second ?: -1).putString("$key.dateAt", value.dateAt.toString())
        }
        saveDeadline("todo", settings.todo)
        saveDeadline("homework", settings.homework)
        saveDeadline("exam", settings.exam)
        val saved = editor.putBoolean("visual", presentation.visual).putBoolean("sound", presentation.sound)
            .putString("tone", presentation.tone.name).putString("volume", presentation.volume.name)
            .putBoolean("blackoutSound", presentation.blackoutSound).putBoolean("mixMedia", presentation.mixMedia)
            .putStringSet("todo.sources", settings.todoSources).putBoolean("enabled", settings.enabled)
            .putInt("course", settings.courseLead ?: -1).putInt("calendar", settings.calendarLead ?: -1)
            .putString("allDay", settings.allDay?.toString())
            .putString("quietStart", settings.quiet?.start?.toString()).putString("quietEnd", settings.quiet?.end?.toString()).commit()
        if (saved) {
            if (!settings.enabled || !presentation.sound || blackout && !presentation.blackoutSound ||
                settings.quiet?.contains(ZonedDateTime.now()) == true) audio.stop()
            cancelAlarm()
            if (!settings.enabled) {
                lastAudioBatch = null
                main.removeCallbacks(request)
                finishCold()
            }
            runCatching { cancelDisabled(settings) }.onFailure { Log.w(TAG, "取消系统通知失败", it) }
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
        generation++
        main.removeCallbacks(request)
        main.postDelayed(request, 250)
    }

    fun committed() {
        main.post {
            if (!settings().enabled && todoChoiceListeners.isEmpty()) return@post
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
        var finished = false
        val hardLimit = Runnable {
            if (!finished) {
                finished = true
                done()
            }
        }
        main.postDelayed(hardLimit, 8500)
        completeBroadcasts += {
            main.removeCallbacks(hardLimit)
            hardLimit.run()
        }
        val schedule = live?.schedule
        if (schedule != null && !schedule.applyingSnapshot) schedule.reload { changed() }
        changed()
    }

    private fun reconcile(expiredWait: Boolean = false, verified: Result<ScheduleState>? = null,
        local: List<TodoReminderSource>? = null) {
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
        val localSelected = settings.todo.enabled && settings.todoSources.any { it.startsWith("local:") }
        if (localSelected && local == null && !expiredWait) {
            if (readingLocal != null) return
            val ticket = Any()
            val requestedGeneration = generation
            readingLocal = ticket
            sources.local(settings.todoSources, discover = false) { result ->
                if (readingLocal !== ticket) return@local
                readingLocal = null
                if (generation == requestedGeneration) reconcile(verified = verified, local = result) else changed()
            }
            return
        }
        val localItems = local.orEmpty().flatMap { it.items }
        val localUnavailable = localSelected && (local == null || local.any { it.availability == TodoReminderAvailability.TEMPORARY })
        if (localUnavailable) android.util.Log.w("DormPanelReminder", "本机待办来源读取失败")
        val dueItems = if (settings.productivityEnabled) localItems + sharedDeadlineItems(data, settings) else emptyList()
        val candidates = (reminderCandidates(settings, data, agenda.items, now, zone, through) +
            deadlineCandidates(settings, dueItems, now, zone, through) { item, reason ->
                android.util.Log.i("DormPanelReminder", "${item.kind.name}: $reason")
            }).sortedBy { it.trigger }
        val mayDeliver = settings.quiet?.contains(now.atZone(zone)) != true
        val eligible = if (mayDeliver) candidates else candidates.filter { it.trigger > now }
        val duePlan = runCatching { planReminders(eligible, ::wasDelivered, now, zone, canDeliver = mayDeliver) }
            .onFailure(::logJournalFailure).getOrNull()
        if (duePlan == null) {
            arm(now.plusSeconds(60))
            finishCold()
            return
        }
        if (duePlan.due.isNotEmpty() && live === feed && checked == null) {
            verifyDelivery(feed, local)
            return
        }
        val next = if (duePlan.due.isEmpty() || deliver(duePlan.due, now, zone)) duePlan.next
            else now.plusSeconds(60)
        val day = today.toString()
        val retry = now.plusSeconds(900)
        if ((data == null || agenda.loading || localUnavailable) && retry < next && history.getString(RETRY_DAY, null) != day) arm(retry, day)
        else arm(next)
        finishCold()
    }

    private fun verifyDelivery(feed: Feed, local: List<TodoReminderSource>?) {
        if (verifyingDelivery != null) return
        val ticket = Any()
        verifyingDelivery = ticket
        val requestedGeneration = generation
        feed.schedule.readExportSnapshot { result ->
            if (verifyingDelivery !== ticket) return@readExportSnapshot
            verifyingDelivery = null
            if (live === feed && generation == requestedGeneration) reconcile(verified = result, local = local) else changed()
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
        readingLocal = null
        verifyingDelivery = null
        main.removeCallbacks(timeout)
        cold?.close()
        cold = null
        val pending = completeBroadcasts
        completeBroadcasts = mutableListOf()
        if (playingForBroadcast) finishAfterAudio += pending
        else pending.forEach { it() }
    }

    private fun alarm(flags: Int, retryDay: String? = null) = PendingIntent.getBroadcast(context, 0,
        Intent(context, ScheduleReminderReceiver::class.java).setAction(ALARM).putExtra(RETRY_DAY, retryDay),
        flags or PendingIntent.FLAG_IMMUTABLE)

    private fun arm(next: Instant, retryDay: String? = null) {
        val plan = next to retryDay
        if (armed == plan) return
        val pending = alarm(PendingIntent.FLAG_UPDATE_CURRENT, retryDay) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), pending)
            } else {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), pending)
            }
            armed = plan
            alarmFailure = false
        }.onFailure {
            alarmFailure = true
            android.util.Log.w("DormPanelReminder", "系统闹钟调度失败", it)
        }
    }

    private fun cancelAlarm() {
        armed = null
        alarm(PendingIntent.FLAG_NO_CREATE)?.let { alarms.cancel(it); it.cancel() }
    }

    private fun wasDelivered(value: ReminderCandidate): Boolean {
        return journal.delivered(key(value.key), value.legacyKey?.let(::key))
    }

    private fun key(identity: List<String?>) = "event:" + MessageDigest.getInstance("SHA-256")
        .digest(JSONArray(identity).toString().toByteArray()).joinToString("") { "%02x".format(it) }

    internal fun deliver(
        values: List<ReminderCandidate>,
        now: Instant,
        zone: ZoneId,
        postNotice: (ReminderEvent, ZoneId, Boolean) -> Boolean = ::notify,
        playSound: (ReminderPresentation, (ReminderAudioResult) -> Unit) -> Unit = audio::play,
    ): Boolean {
        val incoming = values.map { value ->
            val identity = value.key
            val (item, dataset) = when (value.kind) {
                ReminderKind.COURSE -> identity.lastOrNull() to identity.getOrNull(1)
                ReminderKind.CALENDAR -> JSONArray(identity.drop(1).take(4)).toString() to null
                ReminderKind.TODO -> identity.getOrNull(3) to null
                ReminderKind.HOMEWORK, ReminderKind.EXAM -> identity.getOrNull(3) to value.target
            }
            ReminderEvent(key(identity), value.kind, value.title.take(240), value.detail.take(240), value.day,
                value.start, value.trigger, now, value.allDay, value.target, item, dataset)
        }
        val events = runCatching { journal.append(incoming) }.onFailure(::logJournalFailure).getOrNull() ?: return false
        if (events.isEmpty()) return true
        val options = presentation()
        val visible = options.visual && !blackout && runCatching { popup?.invoke(events) == true }.getOrDefault(false)
        val elapsed = SystemClock.elapsedRealtime()
        val grouped = lastAudioBatch?.let { elapsed - it < 10_000 } == true
        var audibleNotice = false
        val notified = events.filter { event ->
            val silent = options.sound || blackout || grouped || audibleNotice
            runCatching { postNotice(event, zone, silent) }
                .onFailure { Log.w(TAG, "系统通知投递失败", it) }.getOrDefault(false)
                .also { if (it && !silent) audibleNotice = true }
        }.mapTo(hashSetOf()) { it.id }
        val ids = events.mapTo(hashSetOf()) { it.id }
        updateRecords(ids) { it.copy(visual = visible, notification = it.id in notified) }
        fun audioResult(result: ReminderAudioResult) { updateRecords(ids) { it.copy(audio = result.name) } }
        if (audibleNotice) lastAudioBatch = elapsed
        when {
            !options.sound || blackout && !options.blackoutSound -> audioResult(ReminderAudioResult.MUTED)
            grouped -> audioResult(ReminderAudioResult.GROUPED)
            else -> {
                lastAudioBatch = elapsed
                // Keep an alarm-started process alive for this short cue. The broadcast also
                // has an independent deadline, including time already spent loading the feed.
                playingForBroadcast = popup == null && completeBroadcasts.isNotEmpty()
                fun completeAudio(result: ReminderAudioResult) {
                    try {
                        audioResult(result)
                    } finally {
                        playingForBroadcast = false
                        val waiting = finishAfterAudio.toList()
                        finishAfterAudio.clear()
                        waiting.forEach { it() }
                    }
                }
                runCatching { playSound(options, ::completeAudio) }
                    .onFailure { completeAudio(ReminderAudioResult.FAILED) }
            }
        }
        return true
    }

    private fun notify(value: ReminderEvent, zone: ZoneId, silent: Boolean): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val channel = channel(value.kind)
        if (notices.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val target = Intent(context, MainActivity::class.java)
            .setAction(OPEN)
            .setData(android.net.Uri.Builder().scheme("dormpanel-reminder").authority("event").appendPath(value.id).build())
            .putExtra("kind", value.kind.name).putExtra("day", value.day.toString()).putExtra("target", value.target)
            .putExtra("item", value.itemId).putExtra("dataset", value.dataset)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val action = PendingIntent.getActivity(context, 0, target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_schedule_reminder)
            .setContentTitle(value.title).setContentText(value.timing(zone)).setContentIntent(action).setAutoCancel(true)
            .setSilent(silent)
            .setWhen(value.start.toEpochMilli()).setTimeoutAfter(3_600_000L)
            .setExtras(android.os.Bundle().apply { putBoolean(ALL_DAY, value.allDay) })
            .build()
        notices.notify(value.id, 0, notification)
        return true
    }

    private fun cancelDisabled(settings: ReminderSettings) {
        notices.activeNotifications.forEach {
            val cancel = when (it.notification.channelId) {
                channel(ReminderKind.COURSE) -> !settings.enabled || settings.courseLead == null
                channel(ReminderKind.CALENDAR) -> !settings.enabled ||
                    (if (it.notification.extras.getBoolean(ALL_DAY)) settings.allDay == null else settings.calendarLead == null)
                channel(ReminderKind.TODO) -> !settings.enabled || !settings.todo.enabled
                channel(ReminderKind.HOMEWORK) -> !settings.enabled || !settings.homework.enabled
                channel(ReminderKind.EXAM) -> !settings.enabled || !settings.exam.enabled
                else -> false
            }
            if (cancel) notices.cancel(it.tag, it.id)
        }
    }

    fun ensureChannels() {
        runCatching {
            for (kind in ReminderKind.entries) notices.createNotificationChannel(
                NotificationChannel(channel(kind), "${kind.label}提醒", NotificationManager.IMPORTANCE_DEFAULT))
        }.onFailure { Log.w(TAG, "建立系统通知渠道失败", it) }
    }

    private fun channel(kind: ReminderKind) = "schedule-reminders-${kind.name.lowercase(java.util.Locale.ROOT)}"

    companion object {
        private const val TAG = "DormPanelReminder"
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
        reminders.changed()
    }
}
