package com.dormpanel.app.ha

import com.dormpanel.app.R
import android.content.Context
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import okhttp3.Call

/** Low-frequency configuration surface; protocol/state ownership remains in the backend. */
class HaSettingsDialog(private val context: Context, private val backend: DashboardBackend,
    private val openPortal: (() -> Unit)? = null) {
    fun show(): AlertDialog {
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 12, 24, 12) }
        val advanced = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        fun label(text: String, target: LinearLayout = content) {
            target.addView(TextView(context).apply { this.text = text; textSize = 16f })
        }
        fun input(title: String, value: String, target: LinearLayout = content): EditText {
            label(title, target)
            return EditText(context).apply { setText(value); contentDescription = title; isSingleLine = true; target.addView(this) }
        }
        fun choices(title: String, values: List<String>, selected: String, target: LinearLayout = content): Spinner {
            label(title, target)
            return Spinner(context, Spinner.MODE_DROPDOWN).apply {
                contentDescription = title
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, values)
                setSelection(values.indexOf(selected).coerceAtLeast(0)); target.addView(this)
            }
        }
        lateinit var dialog: AlertDialog
        val settings = backend.settings
        var revision = backend.tokenStamp()
        label(if (backend.storageUnavailable) "无法解密 HA 配置，已保留原数据，请解锁后重启应用" else
            "当前服务器 · " + (backend.fleet.current?.name ?: "未配置"))
        if (backend.hasIsolatedToken && !backend.hasToken()) {
            label("旧令牌格式无效，已加密隔离。请填写新的长期访问令牌，不要包含 Bearer 前缀。")
        }
        if (backend.fleet.servers.any { server -> server.keys.isNotEmpty() && server.addresses.none { it.key.isNotEmpty() } }) {
            label("有服务器的凭据尚未绑定。请在服务器管理中核对地址后绑定，或为当前服务器输入新令牌。")
        }
        content.addView(Button(context).apply {
            text = "管理服务器、地址优先级与凭据"
            isEnabled = !backend.storageUnavailable
            setOnClickListener { dialog.dismiss(); HaFleetDialog(context, backend).show() }
        })
        val initialSetup = settings.mode == BackendMode.DEMO && settings.baseUrl.isBlank() && !backend.hasToken()
        val status = TextView(context).apply { textSize = 16f; content.addView(this) }
        val url = input("Home Assistant base URL", settings.baseUrl).apply {
            isEnabled = backend.fleet.current?.addresses.orEmpty().size <= 1
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val token = input("Access token (blank keeps saved token)", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false; importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val diagnostic = TextView(context).apply { textSize = 16f }
        openPortal?.let { open ->
            content.addView(Button(context).apply { text = "扫码配置"; setOnClickListener { dialog.dismiss(); open() } })
        }
        (context as? com.dormpanel.app.MainActivity)?.takeIf { it.needsHaLanPermission() }?.let { activity ->
            content.addView(Button(context).apply {
                setText(R.string.ha_lan_permission)
                setOnClickListener { activity.requestHaLanPermission() }
            })
        }
        label("HTTP sends your token without encryption. Prefer HTTPS on untrusted networks.")
        if (initialSetup) label("Saving a URL and token enables Home Assistant. Backend mode can be changed in Advanced settings.")
        fun entities(domain: String, saved: String) = (listOf("") + backend.ha.store.discovered(domain).map { it.id } + listOf(saved)).distinct()
        val weather = choices("Preferred weather (blank = first discovered)", entities("weather", settings.weatherEntity), settings.weatherEntity)
        content.addView(Button(context).apply {
            text = "Advanced settings ▸"; contentDescription = "Advanced settings"
            setOnClickListener {
                val expanded = advanced.visibility != View.VISIBLE
                advanced.visibility = if (expanded) View.VISIBLE else View.GONE
                text = if (expanded) "Advanced settings ▾" else "Advanced settings ▸"
            }
        })
        content.addView(advanced)
        val mode = choices("Backend", BackendMode.entries.map { it.name }, settings.mode.name, advanced)
        var modeExplicitlyChosen = false
        mode.setOnTouchListener { _, _ -> modeExplicitlyChosen = true; false }
        val relayName = input("DormPanel relay screen name", backend.relayIdentity.displayName, advanced)
        label("Timetable relay: ${backend.relayStatus}", advanced)
        label("Helper 兼容选项 · 原生控制会话可用时自动使用设备实体。", advanced)
        val theme = choices("Theme helper (optional input_select: light / dark)", entities("input_select", settings.themeEntity), settings.themeEntity, advanced)
        val opacity = choices("Opacity helper (optional input_number: 0–100)", entities("input_number", settings.opacityEntity), settings.opacityEntity, advanced)
        val brightness = choices("DormPanel brightness helper (optional input_number: 1–100)", entities("input_number", settings.displayBrightnessEntity), settings.displayBrightnessEntity, advanced)
        val systemBrightness = choices("System brightness helper (manual only, input_number: 1–100)", entities("input_number", settings.systemBrightnessEntity), settings.systemBrightnessEntity, advanced)
        val volume = choices("Media volume helper (optional input_number: 0–100)", entities("input_number", settings.mediaVolumeEntity), settings.mediaVolumeEntity, advanced)
        val blackout = choices("DormPanel Blackout helper (optional input_boolean)", entities("input_boolean", settings.blackoutEntity), settings.blackoutEntity, advanced)
        val systemAutomatic = choices("Automatic system brightness helper (optional input_boolean)", entities("input_boolean", settings.systemAutomaticEntity), settings.systemAutomaticEntity, advanced)
        val followSystem = choices("Follow system helper (optional input_boolean)", entities("input_boolean", settings.followSystemEntity), settings.followSystemEntity, advanced)
        val keepAwake = choices("Keep screen awake helper (optional input_boolean)", entities("input_boolean", settings.keepAwakeEntity), settings.keepAwakeEntity, advanced)
        val startAfterBoot = choices("Start after boot helper (optional input_boolean)", entities("input_boolean", settings.startAfterBootEntity), settings.startAfterBootEntity, advanced)
        label("System helper updates are sent only for local manual changes; automatic ambient changes are not mirrored.", advanced)
        content.addView(diagnostic)
        var call: Call? = null
        var dismissed = false
        val test = Button(context).apply { text = context.getString(R.string.ha_test); content.addView(this) }
        content.addView(Button(context).apply {
            text = "删除凭据或批量换绑"
            setOnClickListener { dialog.dismiss(); HaFleetDialog(context, backend).show() }
        })
        dialog = AlertDialog.Builder(context).setTitle("Home Assistant").setView(ScrollView(context).apply { addView(content) })
            .setNegativeButton("Close", null).setPositiveButton("Save / Reconnect", null).create()
        val listener: (HaStatus) -> Unit = { status.text = context.getString(R.string.ha_status, it.state, backend.routeProblem) + "\n" + backend.liveAddress?.url.orEmpty() }
        dialog.setOnShowListener {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.8).toInt(), (context.resources.displayMetrics.heightPixels * 0.9).toInt())
            (context as? android.app.Activity)?.window?.attributes?.screenBrightness?.let { current ->
                dialog.window?.let { window ->
                    val attributes = window.attributes; attributes.screenBrightness = current; window.attributes = attributes
                }
            }
            backend.ha.addStatusListener(listener)
            test.setOnClickListener {
                try {
                    check(revision == backend.tokenStamp())
                    val endpoint = HaEndpoint.parse(url.text.toString())
                    val access = backend.testToken(endpoint, token.text.toString())
                    call?.cancel(); diagnostic.text = context.getString(R.string.ha_testing)
                    call = backend.rest.test(endpoint, access) { if (!dismissed) diagnostic.text = it }
                } catch (e: HaTokenRequired) {
                    token.error = e.message
                    diagnostic.text = e.message
                } catch (_: Exception) { diagnostic.text = context.getString(R.string.ha_invalid) }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                try {
                    check(revision == backend.tokenStamp())
                    val selectedMode = BackendMode.valueOf(mode.selectedItem.toString())
                    val effectiveMode = if (initialSetup && !modeExplicitlyChosen && selectedMode == BackendMode.DEMO &&
                        url.text.isNotBlank() && token.text.isNotBlank()) BackendMode.HOME_ASSISTANT else selectedMode
                    backend.save(HaConnectionSettings(effectiveMode, url.text.toString(),
                        weather.selectedItem.toString(), theme.selectedItem.toString(), opacity.selectedItem.toString(),
                        brightness.selectedItem.toString(), volume.selectedItem.toString(),
                        systemBrightness.selectedItem.toString(), blackout.selectedItem.toString(),
                        systemAutomatic.selectedItem.toString(), followSystem.selectedItem.toString(),
                        keepAwake.selectedItem.toString(), startAfterBoot.selectedItem.toString()), token.text.toString())
                    revision = backend.tokenStamp()
                    backend.relayIdentity.setDisplayName(relayName.text.toString())
                    token.text.clear(); diagnostic.text = context.getString(R.string.ha_saved)
                } catch (e: HaTokenRequired) {
                    token.error = e.message
                    diagnostic.text = e.message
                } catch (_: Exception) { diagnostic.text = context.getString(R.string.ha_save_failed) }
            }
        }
        dialog.setOnDismissListener {
            dismissed = true; call?.cancel(); backend.ha.removeStatusListener(listener); token.text.clear()
        }
        dialog.show()
        return dialog
    }
}
