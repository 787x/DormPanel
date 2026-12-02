package com.dormpanel.app.today

import android.content.*
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.dashboard.card.nextWeatherMidnight
import com.dormpanel.app.ha.*
import com.dormpanel.app.icloud.CloudRange
import com.dormpanel.app.productivity.*
import com.dormpanel.app.schedule.*
import org.json.JSONObject
import java.time.*

internal class TodayController(
    private val context: Context,
    private val schedule: ScheduleSource,
    private val agenda: TodayAgenda,
    private val productivity: ProductivitySource,
    private val sharedData: AndroidProductivity,
    private val backend: DashboardBackend,
    private val clock: ScheduleClock = schedule.clock,
) {
    private val main = Handler(Looper.getMainLooper())
    private var queued = false
    private val render = Runnable { queued = false; refresh() }
    private val change: () -> Unit = { if (active && !queued) { queued = true; main.post(render) } }
    private val weather = TodayWeatherFeed(backend, backend.weatherRepository, change)
    private var entitySubscription: AutoCloseable? = null
    private var entityIds = emptySet<String>()
    private val statusChange: (HaStatus) -> Unit = { change() }
    private val timeChange = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { change() }
    }
    private val boundary = Runnable { refresh() }
    private var watching = false
    private var calendarObservation: AutoCloseable? = null
    private var editing = false
    private var owner: Any? = null
    private var sharedSubscription: AutoCloseable? = null
    private var sharedSyncSubscription: AutoCloseable? = null
    private var sharedFacts: SharedSchedulePresentation? = null
    private var sharedGeneration = 0
    private var cachedShared: Result<ProductivityView>? = null
    private var active = false
    private var localOwners = emptySet<String>()
    private var cards = emptyList<PlacedCard>()
    private data class CourseLookahead(val state: ScheduleState, val date: LocalDate, val zone: ZoneId, val course: ClassOccurrence?)
    private var lookahead: CourseLookahead? = null
    private var rules = emptyMap<String, Result<VisibilityRule>>()
    private var configs = emptyMap<String, TodayConfig>()
    private var conditions = emptyList<Condition>()
    private var previewConditions = emptyList<Condition>()
    private var onPreviewChange: (() -> Unit)? = null
    private var onChange: (() -> Unit)? = null
    var snapshot: TodaySnapshot? = null
        private set

    fun bind(owner: Any, cards: List<PlacedCard>, changed: () -> Unit) {
        if (this.owner === owner && this.cards == cards && onChange != null) return
        if (this.owner !== owner) {
            stop()
            active = false
            editing = false
            previewConditions = emptyList()
            onPreviewChange = null
            this.owner = owner
        }
        this.cards = cards
        onChange = changed
        rules = cards.mapNotNull { card -> card.visibilityRuleJson?.let { json ->
            card.id to runCatching { VisibilityRule.decode(JSONObject(json)) }
        } }.toMap()
        configs = cards.filter { it.providerType == TodayCardProvider.TYPE }.associate { card ->
            card.id to runCatching { TodayConfig.decode(JSONObject(card.configurationJson)) }.getOrDefault(TodayConfig())
        }
        conditions = rules.values.flatMap { it.getOrNull()?.conditions.orEmpty() }
        if (configs.isEmpty() && rules.isEmpty() && previewConditions.isEmpty()) {
            snapshot = null
            stop()
        } else if (active) startWatching()
    }

    fun setActive(owner: Any, visible: Boolean, editing: Boolean) {
        if (this.owner !== owner) return
        val editingChanged = this.editing != editing
        this.editing = editing
        if (active == visible) {
            if (active && editingChanged && watching) refresh()
            return
        }
        active = visible
        if (visible && (configs.isNotEmpty() || rules.isNotEmpty() || previewConditions.isNotEmpty())) startWatching()
        else stop()
    }

    fun unbind(owner: Any? = this.owner) {
        if (this.owner !== owner) return
        stop()
        active = false
        editing = false
        this.owner = null
        cards = emptyList()
        rules = emptyMap()
        configs = emptyMap()
        conditions = emptyList()
        previewConditions = emptyList()
        onPreviewChange = null
        entityIds = emptySet()
        onChange = null
    }

    private fun startWatching() {
        if (!watching) {
            watching = true
            schedule.subscribe(change)
            backend.ha.addStatusListener(statusChange)
            entitySubscription = backend.ha.observeSwitchValues { if (it in entityIds) change() }
            ContextCompat.registerReceiver(context, timeChange, IntentFilter().apply {
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_SCREEN_ON)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        refresh()
    }

    private fun stop() {
        if (!watching) return
        watching = false
        schedule.unsubscribe(change)
        calendarObservation?.close()
        calendarObservation = null
        backend.ha.removeStatusListener(statusChange)
        entitySubscription?.close()
        entitySubscription = null
        context.unregisterReceiver(timeChange)
        agenda.watch(this, null)
        localOwners.forEach { productivity.unsubscribe(it, change) }
        localOwners = emptySet()
        stopShared()
        weather.close()
        lookahead = null
        snapshot = null
        cancelCallbacks()
    }

    private fun cancelCallbacks() {
        queued = false
        main.removeCallbacks(render)
        main.removeCallbacks(boundary)
    }

    fun result(card: PlacedCard): Match = when {
        card.visibilityRuleJson == null -> Match.YES
        else -> rules[card.id]?.getOrNull()?.result { snapshot?.evaluate(it) ?: Match.UNKNOWN } ?: Match.UNKNOWN
    }

    fun visibleSnapshot(): TodaySnapshot? = snapshot.takeIf { active && watching }

    fun preview(conditions: List<Condition>, changed: (() -> Unit)?) {
        previewConditions = conditions.toList()
        onPreviewChange = changed
        if (active && (watching || conditions.isNotEmpty())) {
            if (watching) change() else startWatching()
        }
    }

    fun config(card: PlacedCard) = configs[card.id] ?: TodayConfig()

    fun localChoices(): List<Pair<String, String>> = cards.filter { it.providerType == "todo" }.map { card ->
        "local:${card.id}" to "本机待办 · 第 ${card.row + 1} 行 / 第 ${card.column + 1} 列"
    }

    fun todoSourceLabel(source: String?) = todoSourceName(source) ?: "所选清单"

    fun todoSourceName(source: String?): String? =
        localChoices().firstOrNull { it.first == source }?.second
            ?: cachedShared?.getOrNull()?.let { view ->
                val target = source?.let(ProductivityTarget::decode)
                if (target == null || view.version?.datasetId != target.datasetId) null
                else view.content.lists.firstOrNull { it.id == target.recordId }?.let { "共享 · ${it.name}" }
            }

    fun switchChoices(): List<Pair<String, String>> {
        if (!backend.ha.connected) return emptyList()
        return backend.ha.store.entities.values.asSequence()
            .filter { it.value in setOf("on", "off") && Condition.Entity.supports(it.id) }
            .map { it.id to it.attributes.optString("friendly_name").ifBlank { it.id } }
            .sortedBy { it.second }.take(500).toList()
    }

    fun chooseSources(done: (List<Pair<String, String>>) -> Unit) {
        sharedData.load(null) { result ->
            val view = result.getOrNull()
            val shared = view?.version?.datasetId?.let { dataset ->
                view.content.lists.map { "$dataset/${it.id}" to "共享 · ${it.name}" }
            }.orEmpty()
            done(localChoices() + shared)
        }
    }

    private fun refresh() {
        if (!active || !watching) return
        if (configs.isEmpty() && rules.isEmpty() && previewConditions.isEmpty()) {
            stop()
            return
        }
        cancelCallbacks()
        val conditions = this.conditions + previewConditions
        val now = clock.instant()
        val zone = clock.zone()
        val date = now.atZone(zone).toLocalDate()
        val state = schedule.state
        val captured = CourseCardSnapshot(state, now, zone, date, clock.locale())
        val needsCourses = configs.values.any { TodaySection.COURSES in it.sections } || conditions.any { it is Condition.Course }
        val courseIssue = when {
            schedule.error -> "课表读取失败"
            !schedule.ready || schedule.applyingSnapshot -> "课表加载中"
            else -> null
        }
        val courseDays = if (needsCourses && courseIssue == null) CourseCardDays.get(schedule, captured) else emptyList()
        val courses = courseDays.flatMap { it.all }.distinct()
        val showCourses = configs.values.any { TodaySection.COURSES in it.sections }
        val later = if (showCourses && courseIssue == null && courses.none { it.start > now }) nextAfterTomorrow(captured) else null
        val ha = backend.ha.status.state
        val entityConditions = conditions.filterIsInstance<Condition.Entity>()
        entityIds = entityConditions.map { it.id }.toSet()
        val entities = entityConditions.associate {
            (it.scope to it.id) to if (ha == HaConnectionState.CONNECTED && it.scope == backend.haCards.scope)
                when (backend.ha.store.entities[it.id]?.value) { "on" -> true; "off" -> false; else -> null }
            else null
        }
        val requiredTodo = (configs.values.filter { TodaySection.TODO in it.sections }.mapNotNull { it.todo } +
            conditions.filterIsInstance<Condition.Work>().mapNotNull { it.todo } +
            conditions.filterIsInstance<Condition.Deadline>().mapNotNull { it.todo }).toSet()
        val needsAcademic = configs.values.any { TodaySection.ACADEMICS in it.sections } ||
            conditions.any { it is Condition.Work && it.academic || it is Condition.Deadline && it.kind != DeadlineKind.TODO }
        observeWork(requiredTodo, needsAcademic)
        val shared = cachedShared?.getOrNull()
        val academics = WorkWindow(shared?.content?.academics.orEmpty().filterNot { it.completed }
            .map { WorkItem("${it.kind.label} · ${it.title}", it.due, academicKind = it.kind) }, sharedIssue(SharedProductivity.ACADEMIC))
        snapshot = TodaySnapshot(now, zone, courseDays.firstOrNull()?.all.orEmpty(), courses + listOfNotNull(later),
            courseIssue, state.dayAdjustments.firstOrNull { it.date == date.toString() },
            AgendaWindow(emptyList(), emptyList()), requiredTodo.associateWith(::readTodo), academics, ha, entities,
            haScope = backend.haCards.scope)
        val needsAgenda = cards.any { card ->
            configs[card.id]?.sections?.contains(TodaySection.CALENDAR) == true &&
                (editing || result(card) != Match.NO)
        }
        if (needsAgenda) {
            if (calendarObservation == null) calendarObservation = agenda.observe(change, observeSchedule = false)
            agenda.watch(this, CloudRange.between(date, date, zone))
            snapshot = snapshot?.copy(agenda = agenda.read(date, date, zone, now))
        } else {
            calendarObservation?.close()
            calendarObservation = null
            agenda.watch(this, null)
        }
        val weatherCards = cards.filter { card ->
            configs[card.id]?.sections?.contains(TodaySection.WEATHER) == true && result(card) != Match.NO
        }
        val summary = if (weatherCards.isEmpty()) {
            weather.close()
            null
        } else weather.read(now, zone, forecast = weatherCards.any { it.size.rowSpan >= 3 })
        val current = checkNotNull(snapshot).copy(weather = summary)
        snapshot = current
        val next = minOf(current.nextBoundary(conditions),
            summary?.let { nextWeatherMidnight(now, it.zone) } ?: Instant.MAX)
        main.postDelayed(boundary, (next.toEpochMilli() - now.toEpochMilli()).coerceAtLeast(1))
        onChange?.invoke()
        onPreviewChange?.invoke()
    }

    private fun nextAfterTomorrow(snapshot: CourseCardSnapshot): ClassOccurrence? {
        val (state, now, zone, date) = snapshot
        lookahead?.let { previous ->
            if (previous.state === state && previous.date == date && previous.zone == zone &&
                (previous.course == null || previous.course.start > now)) return previous.course
        }
        val fixed = object : ScheduleClock {
            override fun instant() = now
            override fun zone() = zone
            override fun locale() = snapshot.locale
        }
        val next = ScheduleProjection.occurrences(state, fixed).firstOrNull { it.start > now }
        lookahead = CourseLookahead(state, date, zone, next)
        return next
    }

    private fun observeWork(requiredTodo: Set<String>, academics: Boolean) {
        val known = localChoices().map { it.first }.toSet()
        val owners = requiredTodo.filter { it in known }.map { it.removePrefix("local:") }.toSet()
        (localOwners - owners).forEach { productivity.unsubscribe(it, change) }
        (owners - localOwners).forEach { productivity.subscribe(it, change) }
        localOwners = owners
        val needsShared = academics || requiredTodo.any { !it.startsWith("local:") }
        if (needsShared && sharedSubscription == null) {
            val generation = ++sharedGeneration
            fun checkSync() {
                sharedData.syncFacts { facts ->
                    if (generation == sharedGeneration) {
                        sharedFacts = facts.getOrNull()
                        change()
                    }
                }
            }
            sharedSubscription = sharedData.observe(null) { cachedShared = it; change(); checkSync() }
            sharedSyncSubscription = sharedData.observeSync(::checkSync)
        }
        if (!needsShared && sharedSubscription != null) stopShared()
    }

    private fun stopShared() {
        sharedGeneration++
        sharedSubscription?.close()
        sharedSubscription = null
        sharedSyncSubscription?.close()
        sharedSyncSubscription = null
        cachedShared = null
        sharedFacts = null
    }

    private fun readTodo(value: String): WorkWindow {
        if (value.startsWith("local:")) {
            val owner = value.removePrefix("local:")
            if (owner !in localOwners) return WorkWindow(emptyList(), "所选本机待办卡片不可用")
            if (!productivity.writable(owner)) return WorkWindow(emptyList(), if (productivity.error) "本机待办读取失败" else "本机待办暂不可用")
            return WorkWindow(productivity.state(owner).todos.filterNot { it.completed || it.plan.ended }
                .map { WorkItem(it.text, it.plan.due(), it.plan.priority == TodoPriority.HIGH) })
        }
        val target = ProductivityTarget.decode(value)
        val view = cachedShared?.getOrNull()
        if (view == null) return WorkWindow(emptyList(), sharedIssue(SharedProductivity.TASK))
        if (target == null || view.version?.datasetId != target.datasetId || view.content.lists.none { it.id == target.recordId })
            return WorkWindow(emptyList(), "所选共享清单不可用")
        val issue = sharedIssue(SharedProductivity.TASK) ?: sharedIssue(SharedProductivity.PLAN)
        return WorkWindow(view.content.tasks(target.recordId).filterNot { it.completed || view.content.plan(it.id).ended }.map {
            val plan = view.content.plans[it.id] ?: TodoPlan()
            WorkItem(it.text, plan.due(), plan.priority == TodoPriority.HIGH)
        }, issue, sharedIssue(SharedProductivity.LIST))
    }

    private fun sharedIssue(type: String): String? = when {
        cachedShared == null -> "共享数据加载中"
        cachedShared?.isFailure == true -> "共享数据读取失败"
        cachedShared?.getOrNull()?.version == null -> "共享数据未绑定"
        type in cachedShared?.getOrNull()?.content?.unreadableTypes.orEmpty() -> "部分共享记录不可用"
        sharedFacts?.let { it.bindingId == cachedShared?.getOrNull()?.version?.datasetId &&
            (it.result in setOf("NETWORK", "ERROR", "VALIDATION_FAILED") ||
                it.lastSuccess > 0 && clock.instant().toEpochMilli() - it.lastSuccess > 86_400_000L) } == true ->
            "共享数据可能过期 · 显示本机缓存"
        else -> null
    }
}
