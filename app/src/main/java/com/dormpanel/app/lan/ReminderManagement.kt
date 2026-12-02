package com.dormpanel.app.lan

import com.dormpanel.app.today.DeadlineReminder
import com.dormpanel.app.today.ReminderEvent
import com.dormpanel.app.today.ReminderPresentation
import com.dormpanel.app.today.ReminderRuntime
import com.dormpanel.app.today.ReminderSettings
import com.dormpanel.app.today.ReminderTone
import com.dormpanel.app.today.ReminderVolume
import com.dormpanel.app.today.TimeWindow
import com.dormpanel.app.today.TodoReminderAvailability
import com.dormpanel.app.today.parsePanelTime
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalTime

internal class ReminderManagement(
    private val runtime: ReminderRuntime,
    private val previewCard: ((Boolean, String) -> Unit) -> (() -> Unit)? = { done ->
        done(false, "设备暂时无法预览")
        null
    },
) : ManagementSettings(), SourcedManagementModule {
    fun backupSection(): ConfigBackupSection {
        fun deadline(config: DeadlineReminder) = JSONObject().put("enabled", config.enabled).put("lead", config.lead)
            .put("second", config.second ?: -1).put("dateAt", config.dateAt.toString())
        fun readDeadline(data: JSONObject): DeadlineReminder {
            data.requireKeys("enabled", "lead", "second", "dateAt")
            return DeadlineReminder(data.get("enabled") as Boolean, data.get("lead") as Int,
                (data.get("second") as Int).takeUnless { it == -1 }, parsePanelTime(data.get("dateAt") as String))
        }
        fun decode(data: JSONObject): Pair<ReminderSettings, ReminderPresentation> {
            data.requireKeys("enabled", "course", "calendar", "allDay", "quietStart", "quietEnd", "todo", "homework",
                "exam", "visual", "sound", "tone", "volume", "blackoutSound", "mixMedia")
            fun flag(key: String) = data.get(key) as Boolean
            fun lead(key: String) = (data.get(key) as Int).takeUnless { it == -1 }
            fun time(key: String) = (data.get(key) as String).takeIf { it.isNotEmpty() }
                ?.let(::parsePanelTime)
            val start = time("quietStart")
            val end = time("quietEnd")
            portalRequire((start == null) == (end == null), "静默时段不完整")
            return ReminderSettings(flag("enabled"), lead("course"), lead("calendar"), time("allDay"),
                if (start == null) null else TimeWindow(DayOfWeek.entries.toSet(), start, checkNotNull(end)),
                readDeadline(data.getJSONObject("todo")), readDeadline(data.getJSONObject("homework")),
                readDeadline(data.getJSONObject("exam")), runtime.settings().todoSources) to
                ReminderPresentation(flag("visual"), flag("sound"), ReminderTone.valueOf(data.get("tone") as String),
                    ReminderVolume.valueOf(data.get("volume") as String), flag("blackoutSound"), flag("mixMedia"))
        }
        return ConfigBackupSection("提醒策略及声音", "可能开启或关闭提醒、改变静默与提示音音量。保留设备当前待办来源。", {
            val settings = runtime.settings()
            val sound = runtime.presentation()
            JSONObject().put("enabled", settings.enabled).put("course", settings.courseLead ?: -1)
                .put("calendar", settings.calendarLead ?: -1).put("allDay", settings.allDay?.toString().orEmpty())
                .put("quietStart", settings.quiet?.start?.toString().orEmpty()).put("quietEnd", settings.quiet?.end?.toString().orEmpty())
                .put("todo", deadline(settings.todo)).put("homework", deadline(settings.homework)).put("exam", deadline(settings.exam))
                .put("visual", sound.visual).put("sound", sound.sound).put("tone", sound.tone.name).put("volume", sound.volume.name)
                .put("blackoutSound", sound.blackoutSound).put("mixMedia", sound.mixMedia)
        }, { decode(it) }, {
            val (settings, presentation) = decode(it)
            if (runtime.update(settings, presentation)) null else "保存失败"
        })
    }

    override fun read(target: String, done: (Result<JSONObject>) -> Unit) {
        portalRequire(target.isEmpty(), "提醒请求格式无效")
        val selected = runtime.settings().todoSources
        runtime.todoChoices(selected) { sources ->
            done(checkedInput {
                portalRequire(runtime.settings().todoSources == selected, "提醒来源已变化，请重新读取")
                read().put("todoSources", JSONArray(sources.map {
                    JSONObject().put("id", it.id).put("label", it.label).put("status", it.availability.reason)
                        .put("selected", it.id in selected).put("available", it.availability == TodoReminderAvailability.READABLE)
                }))
            })
        }
    }

    override fun prepare(target: String, version: String, key: String, value: String,
        done: (Result<ReviewedPortalOperations.Operation>) -> Unit) {
        portalRequire(target.isEmpty(), "提醒请求格式无效")
        if (key != "todoSources") {
            done(checkedInput { prepare(version, key, value) })
            return
        }
        val expected = runtime.settings()
        val presentation = runtime.presentation()
        val next = checkedInput {
            portalRequire(version == read().getString("version"), "提醒配置已变化，请重新读取")
            val entries = JSONArray(value)
            portalRequire(entries.length() <= 256, "提醒来源数量无效")
            (0 until entries.length()).map { entries.get(it) as String }.toSet().also {
                portalRequire(it.size == entries.length(), "提醒来源重复")
            }
        }.getOrElse { done(Result.failure(it)); return }
        fun current(chosen: Set<String>, verified: (Result<List<String>>) -> Unit) {
            runtime.todoChoices(chosen) { choices ->
                verified(checkedInput {
                    portalRequire(runtime.settings() == expected && runtime.presentation() == presentation,
                        "提醒配置已变化，请重新读取")
                    val available = choices.filter { it.availability == TodoReminderAvailability.READABLE || it.id in expected.todoSources }
                    portalRequire(next.all { id -> available.any { it.id == id } }, "提醒来源已失效，请重新选择")
                    available.filter { it.id in next }.map { it.label }
                })
            }
        }
        current(next) { result ->
            done(result.map { labels ->
                ReviewedPortalOperations.Operation("待办提醒来源", labels.joinToString("\n").ifEmpty { "清除待办提醒来源" }) { finish ->
                    current(next) { verified ->
                        verified.fold({
                            val saved = runtime.update(expected.copy(todoSources = next), presentation)
                            finish(saved, if (saved) "待办提醒来源已保存" else "提醒来源保存失败")
                        }, { finish(false, it.message.orEmpty()) })
                    }
                    null
                }
            })
        }
    }

    override fun detail(): String {
        val diagnostics = runtime.diagnosticStatus()
        return buildList {
            add(if (diagnostics.notificationsEnabled) "系统辅助通知已授权" else "系统辅助通知未授权，可在 X08E 系统设置中调整。")
            if (diagnostics.disabledChannels.isNotEmpty()) add("关闭的辅助渠道：${diagnostics.disabledChannels.joinToString("、")}")
            runtime.journalWarning()?.let(::add)
        }.joinToString("\n")
    }

    override fun read(): JSONObject {
        val records = runtime.records()
        return super<ManagementSettings>.read().put("unread", records?.count { !it.read } ?: JSONObject.NULL)
            .put("journalWarning", runtime.journalWarning().orEmpty())
            .put("records", records?.let { items -> JSONArray(items.take(100).map {
                JSONObject().put("id", it.id).put("kind", it.kind.label).put("title", it.title)
                    .put("detail", it.detail).put("time", it.fired.toEpochMilli()).put("read", it.read)
            }) } ?: JSONObject.NULL)
    }

    override fun versionContext() = JSONArray(runtime.settings().todoSources.sorted()).toString()

    override fun prepare(version: String, key: String, value: String): ReviewedPortalOperations.Operation {
        if (key == "previewCard" || key == "previewSound") {
            return preparePreview(version, key, value)
        }
        if (key !in setOf("acknowledge", "acknowledgeAll", "clearRecord", "retryRecords", "clearSelected", "clearRead", "clearAll")) {
            return super<ManagementSettings>.prepare(version, key, value)
        }
        if (key == "retryRecords") {
            portalRequire(value.isEmpty() && runtime.journalWarning() != null, "当前没有可重试的记录异常")
            return ReviewedPortalOperations.Operation("重试提醒记录存储", "核对并重试提醒记录存储。") { done ->
                runtime.retryJournal()
                val warning = runtime.journalWarning()
                done(warning == null, warning ?: "提醒记录存储已恢复")
                null
            }
        }
        return prepareReminderRecords(key, value, runtime::records) { ids, clear ->
            if (clear) runtime.clearRecords(ids) else runtime.acknowledge(ids)
        }
    }

    private fun preparePreview(version: String, key: String, value: String): ReviewedPortalOperations.Operation {
        portalRequire(read().getString("version") == version, "提醒设置已变化，请重新读取")
        if (key == "previewCard") {
            portalRequire(value.isEmpty(), "预览请求无效")
            return ReviewedPortalOperations.Operation("预览应用内提醒", "显示一张示例卡片。不会产生提醒记录或闹钟。") { done ->
                if (runtime.diagnosticStatus().blackout) {
                    done(false, "黑屏模式下无法预览提醒卡片")
                    null
                } else previewCard { success, message -> done(success, message) }
            }
        }
        val draft = JSONObject(value)
        draft.requireKeys("tone", "volume")
        val saved = runtime.presentation()
        val options = saved.copy(tone = ReminderTone.valueOf(draft.get("tone") as String),
            volume = ReminderVolume.valueOf(draft.get("volume") as String))
        return ReviewedPortalOperations.Operation("试听提醒音效",
            "使用手机当前所选音效 ${options.tone.label}、音量 ${options.volume.label}。沿用设备已保存的声音策略，不保存草稿。") { done ->
            portalRequire(runtime.presentation() == saved, "设备声音策略已变化，请重新核对")
            runtime.previewPortalSound(options) { result ->
                done(result == com.dormpanel.app.today.ReminderAudioResult.COMPLETED, result.label)
            }
            null
        }
    }

    override fun fields(): List<ManagementField> {
        val settings = runtime.settings()
        val presentation = runtime.presentation()
        fun save(next: ReminderSettings = settings, display: ReminderPresentation = presentation): Pair<Boolean, String> {
            val saved = runtime.update(next, display)
            return saved to if (saved) "提醒设置已保存" else "提醒设置保存失败"
        }
        val leads = ReminderSettings.allowedLead.associate { it.toString() to "$it 分钟" }
        val deadlineLeads = DeadlineReminder.allowed.associate { it.toString() to if (it == 0) "准时" else "$it 分钟" }
        return buildList {
            add(ManagementField("enabled", "提醒总开关", settings.enabled.toString(), "checkbox") {
                save(settings.copy(enabled = it.toBooleanStrict()))
            })
            add(ManagementField("course", "课程提前提醒", settings.courseLead?.toString().orEmpty(),
                "select", mapOf("" to "关闭") + leads) {
                save(settings.copy(courseLead = it.toIntOrNull()))
            })
            add(ManagementField("calendar", "日程提前提醒", settings.calendarLead?.toString().orEmpty(),
                "select", mapOf("" to "关闭") + leads) {
                save(settings.copy(calendarLead = it.toIntOrNull()))
            })
            add(ManagementField("allDay", "全天日程提醒时间", settings.allDay?.toString().orEmpty(), "time") {
                save(settings.copy(allDay = it.takeIf(String::isNotEmpty)?.let(LocalTime::parse)))
            })
            fun quiet(start: LocalTime, end: LocalTime) = TimeWindow(DayOfWeek.entries.toSet(), start, end)
            add(ManagementField("quiet", "静默时段", (settings.quiet != null).toString(), "checkbox") {
                save(settings.copy(quiet = if (it.toBooleanStrict()) quiet(LocalTime.of(22, 0), LocalTime.of(7, 0)) else null))
            })
            settings.quiet?.let { current ->
                add(ManagementField("quietStart", "静默开始", current.start.toString(), "time") {
                    portalRequire(it.isNotEmpty() && it != current.end.toString(), "静默开始和结束需要不同时间")
                    save(settings.copy(quiet = quiet(LocalTime.parse(it), current.end)))
                })
                add(ManagementField("quietEnd", "静默结束", current.end.toString(), "time") {
                    portalRequire(it.isNotEmpty() && it != current.start.toString(), "静默开始和结束需要不同时间")
                    save(settings.copy(quiet = quiet(current.start, LocalTime.parse(it))))
                })
            }
            fun deadline(key: String, label: String, option: DeadlineReminder, update: (DeadlineReminder) -> ReminderSettings) {
                add(ManagementField(key, "${label}提醒", option.enabled.toString(), "checkbox") {
                    save(update(option.copy(enabled = it.toBooleanStrict())))
                })
                add(ManagementField(key + "Lead", "${label}提前时间", option.lead.toString(), "select",
                    deadlineLeads - option.second?.toString().orEmpty()) {
                    save(update(option.copy(lead = it.toInt())))
                })
                if (key == "exam") add(ManagementField("examSecond", "考试第二阶段", option.second?.toString().orEmpty(),
                    "select", mapOf("" to "关闭") + (deadlineLeads - option.lead.toString())) {
                    save(update(option.copy(second = it.toIntOrNull())))
                })
                add(ManagementField(key + "Date", "${label}仅日期提醒时间", option.dateAt.toString(), "time") {
                    portalRequire(it.isNotEmpty(), "请选择提醒时间")
                    save(update(option.copy(dateAt = LocalTime.parse(it))))
                })
            }
            deadline("todo", "待办", settings.todo) { settings.copy(todo = it) }
            deadline("homework", "作业", settings.homework) { settings.copy(homework = it) }
            deadline("exam", "考试", settings.exam) { settings.copy(exam = it) }
            fun toggle(key: String, title: String, previous: Boolean, update: (Boolean) -> ReminderPresentation) {
                add(ManagementField(key, title, previous.toString(), "checkbox") {
                    save(display = update(it.toBooleanStrict()))
                })
            }
            toggle("visual", "应用内视觉提示", presentation.visual) { presentation.copy(visual = it) }
            toggle("sound", "提示音", presentation.sound) { presentation.copy(sound = it) }
            toggle("blackoutSound", "黑屏时播放提示音", presentation.blackoutSound) { presentation.copy(blackoutSound = it) }
            toggle("mixMedia", "媒体播放时允许提示音", presentation.mixMedia) { presentation.copy(mixMedia = it) }
            add(ManagementField("tone", "音效", presentation.tone.name, "select",
                ReminderTone.entries.associate { it.name to it.label }) {
                save(display = presentation.copy(tone = ReminderTone.valueOf(it)))
            })
            add(ManagementField("volume", "提示音音量", presentation.volume.name, "select",
                ReminderVolume.entries.associate { it.name to it.label }) {
                save(display = presentation.copy(volume = ReminderVolume.valueOf(it)))
            })
        }
    }
}

internal fun prepareReminderRecords(
    key: String,
    value: String,
    readRecords: () -> List<ReminderEvent>?,
    writeRecords: (Set<String>, Boolean) -> Boolean,
): ReviewedPortalOperations.Operation {
    val records = readRecords() ?: throw SettingsEntryError("", "提醒记录暂不可读取")
    val clear = key.startsWith("clear")
    val items = when (key) {
        "clearSelected" -> {
            val entries = JSONArray(value)
            portalRequire(entries.length() in 1..100, "请选择有效的提醒记录")
            val ids = (0 until entries.length()).map { entries.get(it) as String }.toSet()
            val picked = records.filter { it.id in ids }
            portalRequire(picked.size == entries.length(), "所选提醒已变化，请重新读取")
            picked
        }
        "clearRead", "clearAll", "acknowledgeAll" -> {
            portalRequire(value.isEmpty(), "记录范围无效")
            when (key) {
                "clearRead" -> records.filter { it.read }
                "acknowledgeAll" -> records.filterNot { it.read }
                else -> records
            }
        }
        else -> records.filter { it.id == value }
    }
    portalRequire(items.isNotEmpty(), "提醒记录已变化，请重新读取")
    val ids = items.mapTo(linkedSetOf()) { it.id }
    val action = if (clear) "清理提醒记录" else "标记提醒已读"
    return ReviewedPortalOperations.Operation(action, "$action · ${items.size} 条") { done ->
        val latest = readRecords()
        portalRequire(latest != null && items.all { it in latest }, "提醒记录已变化，请重新读取")
        val saved = writeRecords(ids, clear)
        done(saved, if (saved) "提醒记录已更新" else "提醒记录未能保存")
        null
    }
}
