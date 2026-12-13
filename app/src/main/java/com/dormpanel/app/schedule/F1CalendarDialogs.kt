package com.dormpanel.app.schedule

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import com.dormpanel.app.appearance.AppearanceController
import com.dormpanel.app.appearance.AppearanceState
import com.dormpanel.app.appearance.PanelPalette
import com.dormpanel.app.appearance.applyAppearanceTree
import com.dormpanel.app.appearance.matchActivityBrightness
import com.dormpanel.app.f1.F1CalendarService
import com.dormpanel.app.f1.F1Event
import com.dormpanel.app.f1.F1Feed
import com.dormpanel.app.f1.F1GrandPrix
import com.dormpanel.app.f1.F1SessionType
import java.time.Instant
import java.time.ZoneId

internal fun Context.scheduleTime(instant: Instant, zone: ZoneId): String {
    val time = instant.atZone(zone)
    return scheduleTime(time.hour * 60 + time.minute)
}

internal class F1CalendarDialogs(private val context: Context, private val appearance: AppearanceController) {
    private var open: AlertDialog? = null

    fun close() { open?.dismiss() }

    fun settings(service: F1CalendarService, zone: ZoneId) {
        val fields = context.scheduleColumn().apply { setPadding(context.dp(20), 0, context.dp(20), context.dp(12)) }
        val enabled = SwitchCompat(context).apply {
            text = "显示 F1 赛程"
            textSize = 18f
            minHeight = context.dp(48)
            isChecked = service.settings.enabled
            setOnCheckedChangeListener { _, checked -> service.update(service.settings.copy(enabled = checked)) }
        }
        fields.addView(enabled)
        val options = context.scheduleColumn()
        fields.addView(options)
        val years = (service.currentYear - 1..service.currentYear + 1).toList()
        var year = service.currentYear
        val season = Spinner(context).apply {
            contentDescription = "F1 赛季"
            minimumHeight = context.dp(48)
            adapter = object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_dropdown_item, years.map { "$it 赛季" }) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                    style(super.getView(position, convertView, parent))

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                    style(super.getDropDownView(position, convertView, parent))

                private fun style(view: View): View = (view as TextView).apply {
                    setTextColor(PanelPalette.forMode(appearance.state.themeMode).text)
                    minHeight = context.dp(48)
                }
            }
            setSelection(years.indexOf(year))
        }
        val status = context.scheduleLabel("", 16f)
        val refresh = context.scheduleButton("立即刷新") { service.refresh(year) }
        options.addView(LinearLayout(context).apply {
            addView(season, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(refresh)
        })
        options.addView(status)
        options.addView(context.scheduleLabel("场次", 18f))
        F1SessionType.entries.forEach { type ->
            options.addView(checkBox(type.label, type in service.settings.types) { checked ->
                val value = service.settings
                service.update(value.copy(types = if (checked) value.types + type else value.types - type))
            })
        }
        options.addView(context.scheduleLabel("大奖赛分站", 18f))
        val modes = RadioGroup(context)
        val all = radio("全部分站")
        val custom = radio("只显示选中的分站")
        modes.addView(all)
        modes.addView(custom)
        options.addView(modes)
        val stations = context.scheduleColumn()
        val buttons = LinearLayout(context).apply {
            addView(context.scheduleButton("全选") { service.selectAllRounds(year) })
            addView(context.scheduleButton("清空") { service.setRoundSelection(year, emptySet()) })
        }
        options.addView(buttons)
        options.addView(stations)
        var drawnYear: Int? = null
        var drawnRounds: List<F1GrandPrix>? = null
        var updating = false
        val checks = mutableListOf<Pair<String, CheckBox>>()
        val update: () -> Unit = {
            val snapshot = service.season(year)
            val rounds = snapshot?.rounds.orEmpty()
            val canSelect = rounds.isNotEmpty()
            val picked = service.settings.selections[year]
            val loading = service.loading(year)
            options.isVisible = service.settings.enabled
            refresh.isEnabled = service.canRefresh(year)
            status.text = service.refreshStatus(year)?.label ?: when {
                snapshot == null && loading -> "正在获取赛程，暂不可选择分站"
                snapshot == null && service.unavailable(year) -> "数据源暂未公布该赛季赛程，暂不可选择分站"
                snapshot == null && service.failed(year) -> "赛程获取失败，暂不可选择分站"
                snapshot == null -> "赛程尚未加载，暂不可选择分站"
                else -> buildString {
                    append(if (service.stale(year)) "缓存可能过期 · " else "更新于 ")
                    append(scheduleDate(snapshot.updatedAt.atZone(zone).toLocalDate()))
                    append(" ")
                    append(context.scheduleTime(snapshot.updatedAt, zone))
                    if (snapshot.feed == F1Feed.CALENDAR_F1) append("\n仅有分站日期，场次时间待定")
                    if (loading) append(" · 刷新中")
                }
            }
            updating = true
            modes.check(if (picked == null) all.id else custom.id)
            all.isEnabled = canSelect
            custom.isEnabled = canSelect
            buttons.isVisible = canSelect && picked != null
            if (drawnYear != year || drawnRounds != rounds) {
                drawnYear = year
                drawnRounds = rounds
                checks.clear()
                stations.removeAllViews()
                rounds.sortedBy { it.race.day(zone) }.forEach { gp ->
                    val row = checkBox("${scheduleDate(gp.race.day(zone))}  ${gp.label}${if (gp.provisional) "（暂定）" else ""}", false) { checked ->
                        if (!updating) {
                            val ids = service.settings.selections[gp.season].orEmpty()
                            service.setRoundSelection(gp.season, if (checked) ids + gp.id else ids - gp.id)
                        }
                    }
                    checks += gp.id to row
                    stations.addView(row)
                }
                applyAppearanceTree(stations, appearance.state)
            }
            checks.forEach { (id, row) ->
                row.isEnabled = picked != null
                row.isChecked = picked == null || id in picked
            }
            updating = false
        }
        modes.setOnCheckedChangeListener { _, chosen ->
            if (!updating) {
                val saved = if (chosen == all.id) service.setRoundSelection(year, null) else service.selectAllRounds(year)
                if (!saved) update()
            }
        }
        season.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                year = years[position]
                service.showSeason(year)
                update()
            }
        }
        show(AlertDialog.Builder(context).setTitle("F1 赛程")
            .setView(ScrollView(context).apply { addView(fields) })
            .setPositiveButton("关闭", null), decorate = { state ->
                val palette = PanelPalette.forMode(state.themeMode)
                season.backgroundTintList = ColorStateList.valueOf(palette.secondary)
                season.setPopupBackgroundDrawable(ColorDrawable(palette.surface))
            }) {
            service.removeStatusListener(update)
            service.showSeason(null)
        }
        service.addStatusListener(update)
        service.showSeason(year)
        update()
    }

    fun details(event: F1Event, zone: ZoneId, stale: Boolean, openCenter: (() -> Unit)? = null) {
        val session = event.session
        val time = session.start?.let { context.scheduleTime(it, zone) } ?: "时间待定"
        val fields = context.scheduleColumn().apply { setPadding(context.dp(16), 0, context.dp(16), context.dp(12)) }
        fields.addView(context.scheduleLabel(session.type.label))
        fields.addView(context.scheduleLabel("${scheduleDate(session.day(zone))}  $time", 18f))
        fields.addView(context.scheduleLabel("${event.gp.circuit}\n${event.gp.location}", 18f))
        fields.addView(context.scheduleLabel("数据来源 · ${event.feed.label}", 16f))
        if (event.gp.provisional) fields.addView(context.scheduleLabel("日期暂定", 16f))
        if (stale) fields.addView(context.scheduleLabel("缓存可能过期", 16f))
        show(AlertDialog.Builder(context).setTitle("F1 · ${event.gp.label}")
            .setView(ScrollView(context).apply { addView(fields) })
            .setPositiveButton("关闭", null).apply {
                openCenter?.let { setNeutralButton("F1 中心") { _, _ -> it() } }
            })
    }

    private fun checkBox(label: String, checked: Boolean, onChange: (Boolean) -> Unit) = CheckBox(context).apply {
        text = label
        minHeight = context.dp(48)
        textSize = 16f
        isChecked = checked
        setOnCheckedChangeListener { _, value -> onChange(value) }
    }

    private fun radio(label: String) = RadioButton(context).apply {
        id = android.view.View.generateViewId()
        text = label
        minHeight = context.dp(48)
        textSize = 16f
    }

    private fun show(
        builder: AlertDialog.Builder,
        decorate: (AppearanceState) -> Unit = {},
        dismiss: () -> Unit = {},
    ) {
        close()
        val dialog = builder.create()
        val theme: (AppearanceState) -> Unit = { state ->
            dialog.window?.decorView?.let {
                it.setBackgroundColor(PanelPalette.forMode(state.themeMode).surface)
                applyAppearanceTree(it, state)
            }
            decorate(state)
        }
        dialog.setOnDismissListener {
            appearance.removeListener(theme)
            if (open === dialog) open = null
            dismiss()
        }
        dialog.show()
        open = dialog
        dialog.matchActivityBrightness()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).minHeight = context.dp(48)
        appearance.addListener(theme)
    }
}
