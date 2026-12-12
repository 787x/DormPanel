package com.dormpanel.app.f1

import android.content.Context
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette

internal fun showF1CardConfiguration(
    context: Context, appearance: AppearanceState, type: F1CardType, raw: String,
    repository: F1Repository, save: (String, (Boolean) -> Unit) -> Boolean,
): AlertDialog {
    val ui = F1Ui(context, PanelPalette.forMode(appearance.themeMode))
    val fields = ui.column().apply { setPadding(ui.dp(18), 0, ui.dp(18), ui.dp(12)) }
    val calendar = repository.calendar
    var config = F1CardConfig.read(raw)
    lateinit var subscription: F1Subscriptions
    lateinit var dialog: AlertDialog
    val children = mutableSetOf<AlertDialog>()
    fun track(child: AlertDialog) {
        children += child
        child.setOnDismissListener { children -= child }
    }
    fun pick(title: String, labels: List<String>, action: (Int) -> Unit) = track(ui.choose(title, labels, action))

    fun render(): Unit = with(ui) {
        fields.removeAllViews()
        val year = config.year ?: calendar.currentYear
        if (config.needsBindingYear) fields.addView(text("旧配置缺少固定赛季，请选择原赛季后重新绑定。", 15f, true))
        val queries = linkedSetOf<F1Query>()
        if (type != F1CardType.LINK) fields.addView(button(config.year?.let { "$it 赛季 ▾" } ?: "跟随当前赛季 ▾") {
            val years = (1950..calendar.currentYear + 1).toList().asReversed()
            pick("绑定赛季", listOf("跟随当前赛季") + years.map { "$it 赛季" }) {
                config = config.copy(year = years.getOrNull(it - 1), event = null)
                render()
            }
        }, LinearLayout.LayoutParams(-1, -2))
        if (type in setOf(F1CardType.COUNTDOWN, F1CardType.OVERVIEW)) {
            val targets = F1Target.entries
            fields.addView(button("目标 · ${config.target?.label ?: "跟随 F1 设置"} ▾") {
                pick("倒计时目标", listOf("跟随 F1 设置") + targets.map(F1Target::label)) {
                    config = config.copy(target = targets.getOrNull(it - 1), event = null)
                    render()
                }
            })
        }
        if (config.target == F1Target.FIXED || type == F1CardType.WEEKEND) {
            val rounds = calendar.season(year)?.rounds.orEmpty()
            val current = rounds.firstOrNull { it.id == config.event && !config.needsBindingYear }
            config.bindingProblem(calendar.season(year))?.let { fields.addView(text(it, 13f, true)) }
            fields.addView(button("分站 · ${current?.label ?: config.event ?: "跟随下一站"} ▾") {
                pick("选择分站", listOf("跟随下一站") + rounds.map { it.label }) {
                    val gp = rounds.getOrNull(it - 1)
                    config = if (gp == null) config.copy(event = null, year = null,
                        target = if (config.target == F1Target.FIXED) F1Target.ANY else config.target)
                    else config.bindEvent(gp)
                    render()
                }
            })
            if (rounds.isEmpty()) fields.addView(text("分站尚未加载，现有绑定会保留。", 13f, true))
            if (config.target == F1Target.FIXED) {
                val options = current?.sessions?.map(F1Session::type) ?: F1SessionType.entries
                fields.addView(button("固定场次 · ${config.session.shortLabel} ▾") {
                    pick("选择场次", options.map(F1SessionType::label)) {
                        config = config.copy(session = options[it])
                        render()
                    }
                })
            }
            if (type == F1CardType.WEEKEND) fields.addView(button("显示场次 · ${config.sessions.size} 项 ▾") {
                val options = F1SessionType.entries
                val checked = options.map { it in config.sessions }.toBooleanArray()
                track(AlertDialog.Builder(context).setTitle("周末时间表场次")
                    .setMultiChoiceItems(options.map { it.label }.toTypedArray(), checked) { _, index, value -> checked[index] = value }
                    .setPositiveButton("应用") { _, _ -> config = config.copy(sessions = options.filterIndexed { index, _ -> checked[index] }.toSet()); render() }
                    .setNegativeButton("取消", null).show())
            })
        }
        if (type in setOf(F1CardType.DRIVER, F1CardType.TEAM)) {
            val drivers = type == F1CardType.DRIVER
            val key = if (drivers) "driverId" else "constructorId"
            val query = F1Query(if (drivers) F1Kind.DRIVERS else F1Kind.TEAMS, year)
            queries += query
            val state = repository.state(query)
            val options = state.rows.mapNotNull { row ->
                row.data.f1Text(key)?.let { it to (if (drivers) row.data.driverLabel() else row.data.f1Text("name") ?: it) }
            }.sortedBy { it.second }
            val label = options.firstOrNull { it.first == config.objectId }?.second ?: config.objectId ?: "尚未绑定"
            fields.addView(button("${type.title} · $label ▾") {
                pick("选择对象", listOf("清除绑定") + options.map { it.second }) {
                    config = config.copy(objectId = options.getOrNull(it - 1)?.first)
                    render()
                }
            })
            fields.addView(text(status(state), 13f, true))
        }
        if (type == F1CardType.RESULTS) fields.addView(button("结果 · ${config.result?.resultLabel ?: "自动"} ▾") {
            pick("最近有成绩的场次", listOf("自动") + f1ResultKinds.map(F1Kind::resultLabel)) {
                config = config.copy(result = f1ResultKinds.getOrNull(it - 1)); render()
            }
        })
        if (type in setOf(F1CardType.DRIVERS, F1CardType.TEAMS)) {
            fields.addView(button("积分差 · ${if (config.leaderGap) "距榜首" else "距上一名"}") {
                config = config.copy(leaderGap = !config.leaderGap)
                render()
            })
        }
        if (type == F1CardType.LINK) fields.addView(button("打开 · ${config.section.label} ▾") {
            pick("快捷入口目标", F1Section.entries.map(F1Section::label)) {
                config = config.copy(section = F1Section.entries[it]); render()
            }
        })
        if (type != F1CardType.LINK) fields.addView(button("刷新可选数据") {
            subscription.refresh()
            render()
        })
        subscription.refreshSummary()?.let { fields.addView(text(it, 13f, true)) }
        subscription.bind(setOf(year).takeUnless { type == F1CardType.LINK }.orEmpty(), queries)
    }
    subscription = F1Subscriptions(repository, ::render)
    dialog = AlertDialog.Builder(context).setTitle(type.nameForDisplay).setView(ui.scroll(fields))
        .setNegativeButton("取消", null).setPositiveButton("保存", null).create()
    dialog.setOnDismissListener { children.toList().forEach(AlertDialog::dismiss); subscription.release() }
    dialog.show()
    subscription.activate()
    render()
    val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    fun complete(saved: Boolean) {
        if (!dialog.isShowing) return
        if (saved) dialog.dismiss()
        else {
            confirm.isEnabled = true
            Toast.makeText(context, "保存失败，请重新打开卡片配置", Toast.LENGTH_SHORT).show()
        }
    }
    confirm.setOnClickListener {
        val problem = config.bindingProblem(config.year?.let(calendar::season))
        if (config.needsBindingYear || config.target == F1Target.FIXED && config.event == null ||
            problem?.contains("请重选") == true) {
            Toast.makeText(context, problem, Toast.LENGTH_SHORT).show()
        } else {
            confirm.isEnabled = false
            if (!save(config.json().toString(), ::complete)) complete(false)
        }
    }
    return dialog
}
