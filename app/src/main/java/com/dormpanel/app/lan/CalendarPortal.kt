package com.dormpanel.app.lan

import android.content.Context
import com.dormpanel.app.calendar.Birthday
import com.dormpanel.app.calendar.BirthdayCalendar
import com.dormpanel.app.calendar.BirthdayStore
import com.dormpanel.app.calendar.CalendarDisplaySettings
import com.dormpanel.app.calendar.ChineseLunarDates
import com.dormpanel.app.f1.*
import com.dormpanel.app.calendar.sha256
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Reads and writes on the same thread as the native calendar editors and F1 service. */
internal class CalendarPortal(
    context: Context,
    private val f1: F1CalendarService?,
    private val date: LocalDate,
    private val sources: CalendarSourcesPortal = CalendarSourcesPortal(context, null, null) { true },
) {
    private val display = CalendarDisplaySettings(context)
    private val birthdays = BirthdayStore(context)
    private val options = CalendarDisplaySettings.Option.entries
    private val types = F1SessionType.entries

    fun read(): JSONObject {
        val loaded = birthdays.load()
        val today = LocalDate.now()
        return JSONObject().put("display", displayJson())
            .put("icloud", sources.icloudState()).put("webcal", sources.webcalState())
            .put("f1", f1?.let(::f1Json) ?: JSONObject.NULL)
            .put("date", JSONObject().put("month", date.monthValue).put("day", date.dayOfMonth))
            .put("lunar", ChineseLunarDates.fromGregorian(date)?.let {
                JSONObject().put("month", it.month).put("day", it.day).put("leap", it.leap)
            } ?: JSONObject.NULL)
            .put("warning", loaded.warning.orEmpty())
            .put("birthdays", JSONArray(loaded.records.map { record ->
                val last = today.plusYears(2).withYear(maxOf(today.year + 2, record.birthYear ?: 0))
                birthdayJson(record).put("label", record.dateLabel)
                    .put("next", record.occurrences(today, last).firstOrNull()?.date?.toString().orEmpty())
            }))
    }

    private fun displayJson(): JSONObject {
        val current = display.display()
        return JSONObject().put("week", current.week).put("courses", current.courses).apply {
            options.forEach { put(it.key, it in current.options) }
        }.stamped()
    }

    private fun f1Prefs(service: F1CalendarService) = JSONObject()
        .put("enabled", service.settings.enabled)
        .put("types", JSONArray(types.filter { it in service.settings.types }.map { it.name }))
        .stamped()

    private fun roundPrefs(service: F1CalendarService, year: Int): JSONObject = JSONObject()
        .put("selected", service.settings.selections[year]?.let { JSONArray(it.sorted()) } ?: JSONObject.NULL)
        .put("available", JSONArray(service.season(year)?.rounds.orEmpty().map { it.id }.sorted())).stamped()

    private fun centerPrefs(service: F1CalendarService) = service.settings.center.json(includeRevealed = false)
        .put("reminders", service.settings.reminders.json()).stamped()

    private fun f1Json(service: F1CalendarService): JSONObject = f1Prefs(service)
        .put("center", centerPrefs(service))
        .put("people", JSONObject().apply {
            listOf(F1Kind.DRIVERS, F1Kind.TEAMS).forEach { kind ->
                val key = if (kind == F1Kind.DRIVERS) "driverId" else "constructorId"
                val rows = service.repository.state(F1Query(kind, service.currentYear)).rows
                put(kind.endpoint, JSONArray(rows.mapNotNull { item ->
                    item.data.f1Text(key)?.let {
                        JSONObject().put("id", it).put("label", if (key == "driverId") item.data.driverLabel()
                            else item.data.f1Text("name") ?: it)
                    }
                }))
            }
        })
        .put("api", service.repository.diagnostics.let {
            JSONObject().put("online", service.repository.online).put("success", it.lastSuccess?.toString())
                .put("error", it.lastError).put("cacheBytes", it.cacheBytes)
                .put("retry", maxOf(f1JolpicaBudget.retryAt, it.retryAt ?: java.time.Instant.MIN)
                    .takeIf { time -> time > java.time.Instant.now() }?.toString())
        })
        .put("currentYear", service.currentYear)
        .put("labels", JSONObject(types.associate { it.name to it.shortLabel }))
        .put("seasons", JSONArray(years(service).map { year ->
            val season = service.season(year)
            val zone = ZoneId.systemDefault()
            roundPrefs(service, year).put("year", year)
                .put("refresh", service.canRefresh(year))
                .put("loading", service.loading(year))
                .put("refreshStatus", service.refreshStatus(year)?.label)
                .put("failed", service.failed(year))
                .put("unavailable", service.unavailable(year))
                .put("stale", service.stale(year))
                .put("updated", season?.updatedAt?.atZone(zone)?.toLocalDateTime()?.toString()?.replace('T', ' ').orEmpty())
                .put("feed", season?.feed?.label.orEmpty())
                .put("rounds", JSONArray(season?.rounds.orEmpty().sortedBy { it.race.day(zone) }.map {
                    JSONObject().put("id", it.id).put("name", it.label).put("date", it.race.day(zone).toString())
                        .put("provisional", it.provisional)
                }))
        }))

    private fun years(service: F1CalendarService) = service.currentYear - 1..service.currentYear + 1

    private fun birthdayJson(record: Birthday) = JSONObject()
        .put("id", record.id).put("name", record.name).put("calendar", record.calendar.name)
        .put("month", record.month).put("day", record.day).put("leap", record.leapMonth)
        .put("year", record.birthYear ?: JSONObject.NULL).put("notes", record.notes).stamped()

    fun prepare(values: Map<String, String>): ReviewedPortalOperations.Operation {
        val form = CalendarPortalForm(values)
        return when (values["kind"]) {
            "display" -> {
                form.fields("week", "courses", *options.map { it.key }.toTypedArray())
                val next = CalendarDisplaySettings.Display(form.flag("week"), form.flag("courses"),
                    options.filterTo(mutableSetOf()) { form.flag(it.key) })
                form.version(displayJson())
                val message = listOf(if (next.week) "周视图" else "月视图",
                    "课表叠加 · ${enabled(next.courses)}") + options.map { "${it.label} · ${enabled(it in next.options)}" }
                save("保存日历显示", message.joinToString("\n")) {
                    form.version(displayJson())
                    display.save(next)
                }
            }
            "f1_settings" -> {
                form.fields("f1_enabled", "f1_types")
                val service = needF1()
                form.version(f1Prefs(service))
                val names = form.set("f1_types", types.map { it.name }.toSet())
                val picked = types.filterTo(mutableSetOf()) { it.name in names }
                val on = form.flag("f1_enabled")
                save("保存 F1 显示设置", "F1 赛程 · ${enabled(on)}\n场次 · " +
                    picked.joinToString("、") { it.shortLabel }.ifEmpty { "无" }) {
                    form.version(f1Prefs(service))
                    service.update(service.settings.copy(enabled = on, types = picked))
                }
            }
            "f1_center" -> {
                form.fields("f1_drivers", "f1_teams", "f1_favorites", "f1_time", "f1_policy", "f1_target",
                    "f1_spoilers", "f1_remind_mode", "f1_remind_types", "f1_remind_lead")
                val service = needF1()
                form.version(centerPrefs(service))
                val drivers = form.f1Ids("f1_drivers")
                val teams = form.f1Ids("f1_teams")
                val favorites = form.f1Ids("f1_favorites")
                val time = F1TimeMode.valueOf(form.one("f1_time", F1TimeMode.entries.map { it.name }.toSet()))
                val policy = F1RefreshMode.valueOf(form.one("f1_policy", F1RefreshMode.entries.map { it.name }.toSet()))
                val target = F1Target.valueOf(form.one("f1_target", F1Target.entries.filter { it != F1Target.FIXED }.map { it.name }.toSet()))
                val spoilers = form.flag("f1_spoilers")
                val mode = F1ReminderMode.valueOf(form.one("f1_remind_mode", F1ReminderMode.entries.map { it.name }.toSet()))
                val names = form.set("f1_remind_types", types.map { it.name }.toSet())
                val lead = form.one("f1_remind_lead", F1ReminderOptions.leads.map(Int::toString).toSet()).toInt()
                val reminders = F1ReminderOptions(mode, types.filter { it.name in names }.toSet(), lead)
                val summary = listOf("关注车手 · ${drivers.joinToString().ifBlank { "无" }}",
                    "关注车队 · ${teams.joinToString().ifBlank { "无" }}", "收藏分站 · ${favorites.joinToString().ifBlank { "无" }}",
                    "时间 · ${time.label}", "刷新 · ${policy.label}", "倒计时 · ${target.label}", "防剧透 · ${enabled(spoilers)}",
                    "赛事提醒 · ${mode.label} · 提前 $lead 分钟 · ${reminders.types.joinToString("、") { it.shortLabel }}")
                save("保存 F1 中心偏好", summary.joinToString("\n")) {
                    form.version(centerPrefs(service))
                    val prefs = service.settings.center.copy(drivers = drivers, teams = teams, grandsPrix = favorites,
                        time = time, refresh = policy, target = target, spoilers = spoilers)
                    service.repository.updateSettings(service.settings.copy(center = prefs, reminders = reminders))
                }
            }
            "f1_rounds" -> {
                form.fields("f1_year", "f1_mode", "f1_rounds")
                val service = needF1()
                val year = form.int("f1_year", years(service))
                val rounds = service.season(year)?.rounds.orEmpty()
                requireField(rounds.isNotEmpty(), "f1_year", "该赛季暂无可用分站，已保留原有筛选")
                form.version(roundPrefs(service, year))
                val mode = form.one("f1_mode", setOf("all", "custom"))
                val available = rounds.mapTo(mutableSetOf()) { it.id }
                val picked = form.set("f1_rounds", available + service.settings.selections[year].orEmpty())
                requireField(mode == "custom" || picked.isEmpty(), "f1_mode", "全部分站模式无需提交分站")
                val description = when {
                    mode == "all" -> "显示全部分站（含将来新增分站）"
                    picked.isEmpty() -> "不显示任何分站"
                    else -> rounds.filter { it.id in picked }.joinToString("、") { it.label } +
                        (picked - available).size.takeIf { it > 0 }?.let { "\n另保留 ${it} 个暂不可用分站" }.orEmpty()
                }
                save("保存 $year 年 F1 分站", description) {
                    form.version(roundPrefs(service, year))
                    service.setRoundSelection(year, picked.takeIf { mode == "custom" })
                }
            }
            "f1_refresh" -> {
                form.fields("f1_year")
                val service = needF1()
                val year = form.int("f1_year", years(service))
                form.version(f1Prefs(service))
                requireField(service.canRefresh(year), "f1_year", "该赛季当前没有使用场景")
                ReviewedPortalOperations.Operation("刷新 $year 年 F1 赛程", "通过现有赛程服务获取更新，保留筛选和有效缓存。") { done ->
                    form.version(f1Prefs(service))
                    if (!service.refresh(year)) {
                        done(false, "刷新目标已取消")
                        null
                    } else {
                        val listener: () -> Unit = {
                            val status = service.refreshStatus(year)
                            if (status in setOf(F1RefreshStatus.SUCCESS, F1RefreshStatus.FAILED, F1RefreshStatus.CANCELLED)) {
                                val failed = status != F1RefreshStatus.SUCCESS
                                done(!failed && service.season(year) != null, when {
                                    service.unavailable(year) -> "数据源暂未发布该赛季赛程"
                                    failed && service.season(year) != null -> "刷新失败，继续使用已有缓存"
                                    failed -> "刷新失败，请检查网络或稍后重试"
                                    service.season(year) != null -> "F1 赛程已刷新"
                                    else -> "暂未取得该赛季赛程"
                                })
                            }
                        }
                        val stop = { service.removeStatusListener(listener) }
                        service.addStatusListener(listener)
                        stop
                    }
                }
            }
            "birthday_save", "birthday_delete" -> birthday(form, values["kind"] == "birthday_delete")
            else -> sources.prepare(form, values["kind"].orEmpty())
        }
    }

    private fun birthday(form: CalendarPortalForm, delete: Boolean): ReviewedPortalOperations.Operation {
        if (delete) form.fields("birthday_id")
        else form.fields("birthday_id", "birthday_name", "birthday_calendar", "birthday_month",
            "birthday_day", "birthday_leap", "birthday_year", "birthday_notes")
        val id = form.text("birthday_id", 128)
        fun existing() = birthdays.load().records.firstOrNull { it.id == id }
        val old = existing()
        if (id.isNotEmpty() || delete) requireField(old != null, "", "生日已变化，请读取设备状态")
        fun validate() {
            if (id.isEmpty()) form.version(null)
            else form.version(existing()?.let(::birthdayJson) ?: throw SettingsEntryError("", "生日已变化，请读取设备状态"))
        }
        validate()
        if (delete) return save("删除生日", "移除「${checkNotNull(old).name}」及其在日历中的所有生日提醒。") {
            validate()
            birthdays.delete(id)
        }
        val name = form.text("birthday_name", 80).trim()
        requireField(name.isNotBlank(), "birthday_name", "请输入姓名")
        val calendar = BirthdayCalendar.valueOf(form.one("birthday_calendar", BirthdayCalendar.entries.map { it.name }.toSet()))
        val month = form.int("birthday_month", 1..12)
        val day = form.int("birthday_day", 1..31)
        val leap = form.flag("birthday_leap")
        requireField(!leap || calendar == BirthdayCalendar.LUNAR, "birthday_leap", "只有农历可选择闰月")
        val year = form.text("birthday_year", 4).takeIf { it.isNotEmpty() }?.let { form.int("birthday_year", 1..9999) }
        val notes = form.text("birthday_notes", 500)
        val dateChecked = try {
            Birthday(old?.id ?: UUID.randomUUID().toString(), name, calendar, month, day, leap, notes = notes)
        } catch (invalid: IllegalArgumentException) {
            throw SettingsEntryError("birthday_day", invalid.message.orEmpty())
        }
        val next = try {
            if (year == null) dateChecked else dateChecked.copy(birthYear = year)
        } catch (invalid: IllegalArgumentException) {
            throw SettingsEntryError("birthday_year", invalid.message.orEmpty())
        }
        return save(if (old == null) "添加生日" else "编辑生日",
            "${old?.let { "原记录 · ${it.name} · ${it.dateLabel}\n" }.orEmpty()}${next.name} · ${next.dateLabel}" +
                (year?.let { "\n出生年份 · $it" } ?: "") + (if (notes.isEmpty()) "" else "\n备注 · $notes")) {
            validate()
            requireField(old != null || !birthdays.contains(next.id), "", "生日身份已被使用，请重试")
            birthdays.save(next)
        }
    }

    private fun save(title: String, impact: String, apply: () -> Boolean) =
        ReviewedPortalOperations.Operation(title, impact) { done ->
            if (apply()) done(true, "已完成 · $title") else done(false, "设备存储写入失败，请重试")
            null
        }

    private fun enabled(value: Boolean) = if (value) "开启" else "关闭"
    private fun needF1() = f1 ?: throw SettingsEntryError("", "设备暂不支持 F1 赛程")
}

internal class CalendarPortalForm(private val values: Map<String, String>) {
    fun fields(vararg names: String) = requireField(
        values.keys == names.toSet() + setOf("_action", "_revision", "_operation", "kind", "version"), "", "提交字段不完整或无效")
    fun version(current: JSONObject?) = requireField(
        values["version"] == (current?.getString("version") ?: ""), "", "设备配置已变化，请放弃相应草稿并读取设备状态")
    fun text(key: String, max: Int) = (values[key] ?: throw SettingsEntryError(key, "提交字段不完整")).also {
        requireField(it.length <= max, key, "输入超出长度限制")
    }
    fun f1Ids(key: String): Set<String> {
        val items = text(key, 4096).split(',').map(String::trim).filter(String::isNotEmpty)
        requireField(items.size <= 50 && items.size == items.distinct().size &&
            items.all { it.matches(Regex("[a-zA-Z0-9_-]{1,80}")) }, key, "请填写最多 50 个互不重复的稳定 ID")
        return items.toSet()
    }
    fun flag(key: String) = one(key, setOf("true", "false")) == "true"
    fun int(key: String, range: IntRange): Int {
        val parsed = values[key]?.toIntOrNull()
        requireField(parsed != null && parsed in range, key, "请输入 ${range.first}–${range.last} 范围内的整数")
        return checkNotNull(parsed)
    }
    fun one(key: String, allowed: Set<String>) = values.getValue(key).also {
        requireField(it in allowed, key, "请选择有效选项")
    }
    fun set(key: String, allowed: Set<String>): Set<String> {
        val items = values.getValue(key).takeIf { it.isNotEmpty() }?.split(',').orEmpty()
        requireField(items.size == items.toSet().size && allowed.containsAll(items), key, "包含无效或重复选项，请重新读取")
        return items.toSet()
    }
}

internal fun requireField(condition: Boolean, field: String, message: String) {
    if (!condition) throw SettingsEntryError(field, message)
}

internal fun JSONObject.stamped() = put("version", toString().toByteArray(Charsets.UTF_8).sha256())
