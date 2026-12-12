package com.dormpanel.app.today

import android.app.*
import android.content.*
import android.media.RingtoneManager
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

internal enum class ReminderRecordState { UNOBSERVED, READABLE, READ_FAILED, WRITE_FAILED }

internal data class ReminderDiagnostics(
    val settings: ReminderSettings,
    val presentation: ReminderPresentation,
    val blackout: Boolean,
    val alarmFailure: Boolean,
    val nextAlarm: Instant?,
    val alarmAttemptAt: Long,
    val records: ReminderRecordState,
    val recordsReadable: Boolean,
    val recordsCheckedAt: Long,
    val notificationsEnabled: Boolean,
    val disabledChannels: List<String>,
)

internal class ReminderRuntime internal constructor(
    private val context: Context,
    journalFile: AtomicFile = AtomicFile(File(context.filesDir, "reminder-journal.json")),
) {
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
    private var alarmAttemptAt = 0L
    private var armed: Pair<Instant, String?>? = null
    private var verifyingDelivery: Any? = null
    private var readingLocal: Any? = null
    private var generation = 0L
    private val sources = ReminderSources(context)
    private val journal = ReminderJournal(journalFile) {
        history.all.mapNotNull { (id, value) ->
            if (id.startsWith("event:") && value is Long) id to value else null
        }.toMap()
    }
    private val audio = ReminderAudio(context)
    private val recordListeners = linkedSetOf<() -> Unit>()
    private var popup: ((List<ReminderEvent>) -> Boolean)? = null
    private var blackout = false
    private var lastAudioBatch: Long? = null
    private var activeAudioBatch: Any? = null
    private val failedTriggers = linkedMapOf<Instant, Long>()
    private enum class JournalIssue(val message: String) {
        READ("提醒记录读取失败，提醒暂不可用。"),
        WRITE("提醒记录保存失败，提醒暂不可用。"),
    }
    private var journalIssue: JournalIssue? = null
    private var journalFailureAt = 0L

    /** Observes runtime evidence without loading the journal or triggering reconciliation. */
    fun diagnosticStatus() = ReminderDiagnostics(
        settings(), presentation(), blackout, alarmFailure, armed?.first, alarmAttemptAt,
        when (journalIssue) {
            JournalIssue.READ -> ReminderRecordState.READ_FAILED
            JournalIssue.WRITE -> ReminderRecordState.WRITE_FAILED
            null -> if (journal.hasReadableSnapshot) ReminderRecordState.READABLE else ReminderRecordState.UNOBSERVED
        }, journal.hasReadableSnapshot, maxOf(journal.checkedAt, journalFailureAt),
        notices.areNotificationsEnabled(), disabledChannels(),
    )

    fun journalWarning() = journalIssue?.message

    fun retryJournal() {
        val issue = journalIssue ?: return
        runCatching { journal.verify(writable = issue == JournalIssue.WRITE) }
            .onSuccess { journalSaved() }.onFailure(::logJournalFailure)
    }

    fun setPopup(listener: ((List<ReminderEvent>) -> Boolean)?) { popup = listener }

    fun setBlackout(value: Boolean) {
        blackout = value
        if (value && (if (agentPlaying) !agentBlackoutSound else !presentation().blackoutSound)) audio.stop()
    }

    private var agentPlaying = false
    private var agentBlackoutSound = false

    private var agentPlayback: Any? = null

    suspend fun playAgentSound(options: ReminderPresentation, allowed: () -> Boolean, started: () -> Unit) =
        kotlinx.coroutines.suspendCancellableCoroutine<ReminderAudioResult> { continuation ->
            if (!allowed() || activeAudioBatch != null || !audio.canAlertSafely()) {
                continuation.resumeWith(Result.success(ReminderAudioResult.OCCUPIED))
                return@suspendCancellableCoroutine
            }
            val playback = Any()
            agentPlayback = playback
            agentPlaying = true
            agentBlackoutSound = options.blackoutSound
            continuation.invokeOnCancellation {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (agentPlayback === playback) stopAgentSound()
                }
            }
            var began = false
            audio.play(options, started = {
                began = true
                started()
                if (continuation.isActive) continuation.resumeWith(Result.success(ReminderAudioResult.PLAYING))
            }, done = { result ->
                agentPlayback = null
                agentPlaying = false
                if (!began && continuation.isActive) continuation.resumeWith(Result.success(result))
            }, allowStart = { continuation.isActive && allowed() })
        }

    fun stopAgentSound() { if (agentPlaying) audio.stop() }

    fun previewSound(options: ReminderPresentation, done: (ReminderAudioResult) -> Unit) = audio.play(options, done)

    fun previewPortalSound(options: ReminderPresentation, done: (ReminderAudioResult) -> Unit) {
        when {
            !options.sound -> done(ReminderAudioResult.MUTED)
            blackout && !options.blackoutSound -> done(ReminderAudioResult.BLACKOUT)
            else -> previewSound(options, done)
        }
    }

    fun observeRecords(listener: () -> Unit): AutoCloseable {
        recordListeners.add(listener)
        return AutoCloseable { recordListeners.remove(listener) }
    }

    fun records() = if (journalIssue == JournalIssue.READ) null
        else runCatching { journal.records() }.onFailure(::logJournalFailure).getOrNull()

    fun acknowledge(ids: Set<String>) = updateRecords(ids) { it.copy(read = true) }
    fun clearRecords(ids: Set<String>) = updateRecords(ids) { null }

    private fun updateRecords(ids: Set<String>, update: (ReminderEvent) -> ReminderEvent?): Boolean {
        val saved = runCatching { journal.update(ids, update) }.onFailure(::logJournalFailure)
        if (saved.isSuccess) {
            if (saved.getOrThrow()) journalSaved()
            recordsChanged()
        }
        return saved.isSuccess
    }

    private fun recordsChanged() = recordListeners.toList().forEach { listener ->
        runCatching(listener).onFailure { Log.w(TAG, "刷新提醒记录失败", it) }
    }

    private fun journalSaved() {
        if (journalIssue == null) return
        journalIssue = null
        main.post { recordsChanged() }
        changed()
    }

    private fun logJournalFailure(error: Throwable) {
        val issue = if (error is ReminderJournal.ReadFailure) JournalIssue.READ else JournalIssue.WRITE
        if (issue == journalIssue) return
        journalIssue = issue
        journalFailureAt = System.currentTimeMillis()
        main.removeCallbacks(request)
        runCatching { cancelAlarm() }
        Log.w(TAG, issue.message, error)
        main.post { recordsChanged() }
    }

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
            val f1 = agenda?.observeF1(change)
            return AutoCloseable { schedule.unsubscribe(change); f1?.close() }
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
                failedTriggers.clear()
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
                live?.agenda?.setReminderDemand(false)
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
        live?.agenda?.setReminderDemand(options.enabled)
        observation = if (options.enabled) live?.observe(options.calendarEnabled, ::changed) else null
        if (observation == null) live?.agenda?.watch(this, null)
    }

    fun changed() {
        if (!settings().enabled || journalIssue != null) return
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
        if (!settings().enabled || journalIssue != null) { cancelAlarm(); done(); return }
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
        if (!settings.enabled || journalIssue != null) { finishCold(); return }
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
            ?: feed.agenda?.readF1Reminders(today, through, zone) ?: AgendaWindow(emptyList(), emptyList())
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
            finishCold()
            return
        }
        if (duePlan.due.isNotEmpty() && live === feed && checked == null) {
            verifyDelivery(feed, local)
            return
        }
        if ((duePlan.due.isNotEmpty() && !deliver(duePlan.due, now, zone)) || journalIssue != null) {
            finishCold()
            return
        }
        val next = duePlan.next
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
        val active = if (settings().calendarEnabled || F1CalendarService.independentReminders(context)) {
            val cloud = CloudCalendarService(context, cacheOnly = true)
            val imported = ImportedCalendars.cacheOnly(context)
            val f1 = F1CalendarService.create(context)
            val agenda = TodayAgenda(context, schedule, cloud, imported, f1)
            val feed = Feed(schedule, agenda)
            val observe = feed.observe(calendar = true, ::changed)
            if (settings().calendarEnabled) cloud.loadReminderCache(range)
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
        alarmAttemptAt = System.currentTimeMillis()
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
        playSound: (ReminderPresentation, () -> Unit, (ReminderAudioResult) -> Unit) -> Unit = audio::play,
        safeToAlert: () -> Boolean = audio::canAlertSafely,
        channelCanAlert: (ReminderEvent) -> Boolean = ::channelAllowsSound,
    ): Boolean {
        if (journalIssue != null) return false
        val settingsAtStart = settings()
        if (settingsAtStart.quiet?.contains(now.atZone(zone)) == true) return true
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
        stopAgentSound()
        val options = presentation()
        val visible = options.visual && !blackout && runCatching { popup?.invoke(events) == true }.getOrDefault(false)
        val ids = events.mapTo(hashSetOf()) { it.id }
        fun finish(result: ReminderAudioResult, allowAlert: Boolean = false) {
            var mayAlert = allowAlert
            val notified = events.mapNotNullTo(hashSetOf()) { event ->
                val alert = mayAlert && event.trigger !in failedTriggers &&
                    runCatching { channelCanAlert(event) }.getOrDefault(false)
                val posted = runCatching { postNotice(event, zone, !alert) }
                    .onFailure {
                        if (alert) mayAlert = false // An IPC failure may have occurred after posting.
                        Log.w(TAG, "系统通知投递失败", it)
                    }.getOrDefault(false)
                if (posted) {
                    if (alert) mayAlert = false
                    event.id
                } else null
            }
            updateRecords(ids) { it.copy(visual = visible, audio = result.name, notification = it.id in notified) }
        }
        val elapsed = SystemClock.elapsedRealtime()
        failedTriggers.entries.removeAll { elapsed - it.value >= SOUND_WINDOW }
        when {
            !options.sound -> finish(ReminderAudioResult.MUTED)
            blackout && !options.blackoutSound -> finish(ReminderAudioResult.BLACKOUT)
            activeAudioBatch != null || lastAudioBatch?.let { elapsed - it < SOUND_WINDOW } == true ||
                events.all { it.trigger in failedTriggers } ->
                finish(ReminderAudioResult.GROUPED)
            else -> {
                val batch = Any()
                activeAudioBatch = batch
                updateRecords(ids) { it.copy(visual = visible, audio = ReminderAudioResult.PREPARING.name) }
                // The existing hard broadcast deadline includes the cue and its fallback.
                playingForBroadcast = popup == null && completeBroadcasts.isNotEmpty()
                fun completeAudio(result: ReminderAudioResult) {
                    if (activeAudioBatch !== batch) return
                    if (result == ReminderAudioResult.COMPLETED) lastAudioBatch = SystemClock.elapsedRealtime()
                    try {
                        val current = settings()
                        val failed = result == ReminderAudioResult.FAILED || result == ReminderAudioResult.TIMED_OUT
                        val mayFallback = failed && !blackout && current == settingsAtStart &&
                            presentation().sound && current.quiet?.contains(ZonedDateTime.now()) != true &&
                            runCatching(safeToAlert).getOrDefault(false)
                        finish(result, mayFallback)
                        if (failed) {
                            val finishedAt = SystemClock.elapsedRealtime()
                            events.forEach { failedTriggers[it.trigger] = finishedAt }
                            while (failedTriggers.size > MAX_FAILED_TRIGGERS) failedTriggers.remove(failedTriggers.keys.first())
                        }
                    } finally {
                        activeAudioBatch = null
                        playingForBroadcast = false
                        val waiting = finishAfterAudio.toList()
                        finishAfterAudio.clear()
                        waiting.forEach { it() }
                    }
                }
                runCatching {
                    playSound(options, {
                        if (activeAudioBatch === batch) updateRecords(ids) { it.copy(audio = ReminderAudioResult.PLAYING.name) }
                    }, ::completeAudio)
                }
                    .onFailure { completeAudio(ReminderAudioResult.FAILED) }
            }
        }
        return true
    }

    private fun channelAllowsSound(event: ReminderEvent): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val channel = notices.getNotificationChannel(channel(event.kind)) ?: return false
        if (channel.importance < NotificationManager.IMPORTANCE_DEFAULT) return false
        val sound = channel.sound ?: return false
        return !RingtoneManager.isDefault(sound) ||
            RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.getDefaultType(sound)) != null
    }

    private fun notify(value: ReminderEvent, zone: ZoneId, silent: Boolean): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val channel = channel(value.kind)
        val configuration = notices.getNotificationChannel(channel) ?: return false
        if (configuration.importance == NotificationManager.IMPORTANCE_NONE) return false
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
            .setExtras(android.os.Bundle().apply {
                putBoolean(ALL_DAY, value.allDay)
                putBoolean("f1_event", value.kind == ReminderKind.CALENDAR && value.target?.startsWith("[\"FORMULA_1\",") == true)
            })
            .build()
        notices.notify(value.id, 0, notification)
        return true
    }

    private fun cancelDisabled(settings: ReminderSettings) {
        val independentF1 = F1CalendarService.independentReminders(context)
        notices.activeNotifications.forEach {
            val cancel = when (it.notification.channelId) {
                channel(ReminderKind.COURSE) -> !settings.enabled || settings.courseLead == null
                channel(ReminderKind.CALENDAR) -> !settings.enabled ||
                    (if (it.notification.extras.getBoolean(ALL_DAY)) settings.allDay == null
                    else settings.calendarLead == null &&
                        !(it.notification.extras.getBoolean("f1_event") && independentF1))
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
        private const val SOUND_WINDOW = 10_000L
        private const val MAX_FAILED_TRIGGERS = 64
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
