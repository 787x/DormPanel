package com.dormpanel.app.lan

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.dormpanel.app.calendar.sha256
import com.dormpanel.app.ha.BackendMode
import com.dormpanel.app.ha.DashboardBackend
import com.dormpanel.app.ha.HaEndpoint
import com.dormpanel.app.ha.HaTokenRequired
import com.dormpanel.app.ha.requireHaToken
import com.dormpanel.app.schedule.WebDavClient
import com.dormpanel.app.schedule.WebDavCredentials
import com.dormpanel.app.schedule.WebDavSettings
import com.dormpanel.app.schedule.WebDavSyncController
import com.dormpanel.app.schedule.saveImportAccount
import com.dormpanel.app.weather.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

internal class SettingsPortal(
    private val context: Context,
    private val backend: DashboardBackend,
    private val dav: WebDavSettings,
    private val sync: WebDavSyncController,
    localAddress: () -> String? = LanAddress::deviceAddress,
    private val weather: WeatherServices = backend.weatherServices,
    private val cloudCalendar: com.dormpanel.app.icloud.CloudCalendarService? = null,
    private val importedCalendars: com.dormpanel.app.calendar.ImportedCalendars? = null,
    private val f1Calendar: com.dormpanel.app.f1.F1CalendarService? = null,
    private val localCalendar: com.dormpanel.app.schedule.ScheduleSource? = null,
    private val backup: com.dormpanel.app.dashboard.DashboardBackupService? = null,
    private val diagnostics: ((Boolean) -> String)? = null,
    private val diagnosticSnapshot: (() -> com.dormpanel.app.diagnostics.DiagnosticSnapshot)? = null,
    private val management: ManagementPortal? = null,
    private val incomingFiles: (() -> IncomingManagementFiles)? = null,
) {
    private val main = Handler(Looper.getMainLooper())
    private val phone = PhoneEntryUi(context, localAddress)
    private var generation = 0

    fun isActive() = phone.isActive()

    fun close() {
        generation++
        phone.close()
    }

    fun show(onSaved: () -> Unit = {}) = open(null, onSaved)

    fun showCalendar(date: LocalDate) = open(date) {}

    private fun open(calendarDate: LocalDate?, onSaved: () -> Unit) {
        close()
        val session = Session(calendarDate, onSaved)
        fun asset(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }
        val scripts = asset("jsQR.js") + "\n;" + asset("settings-console.js")
            .replace("{{MANAGEMENT_SCRIPT}}", listOf("settings-management.js", "settings-productivity.js",
                "settings-dashboard.js", "settings-agent.js", "settings-files.js", "settings-courses.js").joinToString("\n", transform = ::asset))
            .replace("{{CALENDAR_SCRIPT}}", asset("settings-calendar.js"))
            .replace("{{LAYOUT_SCRIPT}}", asset("settings-layout-files.js")) + "\n;" + asset("settings-ha.js")
        val template = asset("settings-portal.html").replace("{{PORTAL_SCRIPT}}", scripts)
            .replace("{{EXTRA_SECTIONS}}", asset("settings-management.html"))
        phone.start({ nonce, remaining ->
            val json = session.pageModel()
            template.replace("{{NONCE}}", nonce).replace("{{REMAINING}}", remaining.toString())
                .replace("{{MODEL}}", json.replace("<", "\\u003c"))
        }, session::post, onClosed = session::close, files = session.files, layouts = session.layouts,
            streams = session.incoming, configs = session.backups) { values ->
            if (values["_action"] == "cancel") toast("已关闭扫码会话，已确认的保存仍然有效")
        }
    }

    private fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    private sealed class ChangeOutcome(val message: String) {
        class Applied(message: String) : ChangeOutcome(message)
        class Failed(message: String) : ChangeOutcome(message)
        class Cancelled(message: String) : ChangeOutcome(message)
        class Unknown(message: String) : ChangeOutcome(message)
    }

    private class Change(val title: String, val description: String, val apply: ((ChangeOutcome) -> Unit) -> Unit)

    private fun outcome(error: String?) =
        if (error == null) ChangeOutcome.Applied("已保存") else ChangeOutcome.Failed(error)

    private fun immediate(title: String, description: String, apply: () -> Unit) =
        immediateResult(title, description) { apply(); "已保存" }

    private fun immediateResult(title: String, description: String, apply: () -> String) =
        Change(title, description) { done ->
            val result = try { ChangeOutcome.Applied(apply()) } catch (_: Exception) {
                ChangeOutcome.Failed("未能保存，请检查当前配置或存储后重试")
            }
            done(result)
        }

    private data class PortalWeather(val config: QWeatherConfig?, val pendingKey: QWeatherSigningKey?, val public: JSONObject)
    private data class WeatherStep(
        val revision: Int = 0, val kind: String = "", val state: String = "ready", val message: String = "",
        val saveApplied: Boolean = false,
    )
    private val credentialFields = setOf("qw_host", "qw_auth", "qw_kid", "qw_iss", "qw_sub", "qw_key", "qw_api")

    private inner class Session(private val calendarDate: LocalDate?, private val onSaved: () -> Unit) {
        val files = importedCalendars?.let { CalendarFilePortal(context, it, localCalendar,
            calendarDate ?: LocalDate.now(), main) }
        private val sources = CalendarSourcesPortal(context, cloudCalendar, importedCalendars, ::active)
        private val calendar = CalendarPortal(context, f1Calendar, calendarDate ?: LocalDate.now(), sources)
        val layouts = backup?.let(::LayoutFilePortal)
        val incoming = incomingFiles?.invoke()
        val backups = ConfigBackupPortal(standardBackupSections(context, weather, f1Calendar) + management?.backupSections().orEmpty())
        private val operations = ReviewedPortalOperations(context, ::active)
        private val sessionGeneration = generation
        private val browserScope = UUID.randomUUID().toString()
        private var davConfirmation: AlertDialog? = null
        @Volatile private var step = WeatherStep()
        private fun active() = sessionGeneration == generation && phone.isActive()

        fun close() {
            operations.close()
            davConfirmation?.cancel()
            davConfirmation = null
            layouts?.close()
            files?.close()
            incoming?.close()
            backups.close()
        }

        private var ha = backend.settings
        private var hasToken = backend.hasToken()
        private var tokenStamp = backend.tokenStamp()
        private var oldAccount = dav.account()
        private var davPublic = dav.publicAccount()
        private var refresh = weather.refreshPolicy
        private var limit = weather.budget.stats().limit
        @Volatile private var snapshot = captureWeather()
        private var savedPlaces = weather.places.places.filterNot { weather.places.isTemporary(it.id) }.associateBy { it.id }
        private val cityIds = mutableSetOf<String>()
        private var searches = 0

        private val model: JSONObject get() {
            val status = stateJson()
            return publicModel().put("qw", status.getJSONObject("qw"))
                .put("step", status.getJSONObject("step")).put("calendarOperation", operations.status())
                .put("sessionId", browserScope)
                .put("initialTab", if (calendarDate == null) "home" else "calendar")
        }

        fun pageModel(): String = onMain {
            if (!operations.busy) refreshConfiguration()
            SettingsEntryReply(200, model.toString())
        }.let { if (it.code == 200) it.text else "{}" }

        private var configVersion = 0
        private val configBases = linkedMapOf("include_ha" to 0, "include_dav" to 0, "include_qw" to 0,
            "include_refresh" to 0, "places" to 0)

        private fun bumpConfig(vararg groups: String) {
            if (groups.isEmpty()) return
            configVersion++
            groups.forEach { configBases[it] = configVersion }
        }

        private fun checkConfigBases(raw: String?, legacy: String?, values: Map<String, String>) {
            if (raw == null) {
                expect(legacy == configVersion.toString(), "", "配置已变化，请重新读取设备配置")
                return
            }
            val expected = buildSet {
                if (values.keys.any { it.startsWith("ha_") }) add("include_ha")
                if (values.keys.any { it.startsWith("dav_") }) add("include_dav")
                if (values.keys.any { it in credentialFields }) add("include_qw")
                if ("mode" in values || "budget" in values) add("include_refresh")
                if ("places" in values) add("places")
            }
            val bases = checked("", "配置版本无效") { JSONObject(raw) }
            expect(bases.keys().asSequence().toSet() == expected && expected.all { bases.opt(it) == configBases[it] },
                "", "所选配置已变化，请重新读取设备配置并核对草稿")
        }

        private fun refreshConfiguration() {
            val nextHa = backend.settings
            val nextToken = backend.tokenStamp()
            val nextDav = dav.account()
            val nextDavPublic = dav.publicAccount()
            val nextRefresh = weather.refreshPolicy
            val nextLimit = weather.budget.stats().limit
            val nextPlaces = weather.places.places.filterNot { weather.places.isTemporary(it.id) }.associateBy { it.id }
            val nextWeather = captureWeather(nextRefresh, nextLimit)
            val davChanged = oldAccount?.let { !WebDavCredentials.sameConfiguration(it, nextDav) } ?: (nextDav != null)
            val credentialsChanged = nextWeather.config !== snapshot.config || nextWeather.pendingKey !== snapshot.pendingKey
            bumpConfig(*buildList {
                if (nextHa != ha || nextToken != tokenStamp) add("include_ha")
                if (davChanged || nextDavPublic != davPublic) add("include_dav")
                if (nextRefresh != refresh || nextLimit != limit) add("include_refresh")
                if (nextPlaces != savedPlaces) add("places")
                if (credentialsChanged) add("include_qw")
            }.toTypedArray())
            if (credentialsChanged) step = WeatherStep(step.revision + 1)
            ha = nextHa
            tokenStamp = nextToken
            hasToken = backend.hasToken()
            oldAccount = nextDav
            davPublic = nextDavPublic
            refresh = nextRefresh
            limit = nextLimit
            savedPlaces = nextPlaces
            snapshot = nextWeather
        }

        private fun publicModel() = JSONObject().put("configVersion", configVersion)
            .put("bases", JSONObject(configBases)).put("qw", snapshot.public)
            .put("ha", JSONObject().put("url", ha.baseUrl.takeIf(String::isNotBlank)
                ?.let { runCatching { HaEndpoint.parse(it).base }.getOrNull() }.orEmpty())
                .put("configured", hasToken && ha.baseUrl.isNotEmpty())
                .put("mode", if (!hasToken && ha.baseUrl.isBlank() && ha.mode == BackendMode.DEMO) "" else ha.mode.name)
                .put("weather", ha.weatherEntity)
                .put("fleet", backend.fleet.json()).put("live", backend.liveAddress?.url.orEmpty())
                .put("state", backend.ha.status.state.name).put("problem", backend.routeProblem))
            .put("dav", JSONObject().put("url", runCatching { WebDavClient().url(davPublic.first).toString() }.getOrDefault(""))
                .put("username", davPublic.second).put("configured", oldAccount != null))
            .put("places", JSONArray(savedPlaces.values.map { place ->
                val source = place.sources.filterIsInstance<WeatherSourceRef.QWeather>().firstOrNull()
                JSONObject().put("id", place.id).put("name", place.name).put("zone", place.zone.id)
                    .put("lat", source?.coordinates?.latitude?.toPlainString().orEmpty())
                    .put("lon", source?.coordinates?.longitude?.toPlainString().orEmpty())
                    .put("locationId", source?.locationId.orEmpty())
                    .put("sources", place.sources.joinToString(" · ") {
                        when (it) {
                            is WeatherSourceRef.HomeAssistant -> "Home Assistant · ${it.entityId}"
                            is WeatherSourceRef.QWeather -> "和风坐标"
                            is WeatherSourceRef.QWeatherCity -> "和风公开地点 ${it.locationId}"
                        }
                    })
            }))

        private fun captureWeather(refresh: WeatherRefreshPolicy = this.refresh, limit: Int = this.limit): PortalWeather {
            val qw = weather.settings.config
            val pendingKey = weather.settings.pendingKey
            val jwt = qw?.auth as? QWeatherAuth.Jwt
            val public = JSONObject().put("host", weather.settings.host).put("status", weather.credentialStatus)
                .put("auth", if (qw?.auth is QWeatherAuth.ApiKey) "api" else "jwt")
                .put("budget", limit).put("mode", refresh.mode.name)
                .put("modes", JSONObject(WeatherRefreshMode.entries.associate { it.name to it.title }))
                .put("kid", jwt?.kid.orEmpty()).put("iss", jwt?.issuer.orEmpty()).put("sub", jwt?.subject.orEmpty())
                .put("keys", JSONArray(listOfNotNull(
                    jwt?.key?.let { publicKey("active", "当前凭据密钥", it) },
                    pendingKey?.let { publicKey("pending", "待注册的新密钥", it) })))
                .put("guide", QWEATHER_CREDENTIAL_GUIDE)
                .put("configured", qw != null)
            return PortalWeather(qw, pendingKey, public)
        }

        private fun stateJson(): JSONObject {
            val current = step
            return JSONObject().put("qw", snapshot.public).put("calendarOperation", operations.status())
                .put("configVersion", configVersion)
                .put("step", JSONObject().put("revision", current.revision).put("kind", current.kind)
                    .put("state", current.state).put("message", current.message).put("saveApplied", current.saveApplied))
        }

        private fun status() = SettingsEntryReply(200, stateJson().toString())

        private fun weatherRequest(values: Map<String, String>): SettingsEntryReply {
            val kind = values.getValue("_action")
            val id = values["_operation"]
            expect(id?.matches(Regex("[a-f0-9]{32}")) == true, "", "天气操作标识无效")
            val operationId = checkNotNull(id)
            return onMain {
                if (!active()) return@onMain response("会话已结束", code = 404)
                if (kind == "weather_status") {
                    expect(values.keys == setOf("_action", "_operation"), "", "状态请求格式无效")
                } else {
                    val fingerprint = JSONObject(values.toSortedMap()).toString().toByteArray().sha256()
                    operations.submit(operationId, fingerprint, values["_revision"]) {
                        refreshConfiguration()
                        val generate = kind == "generate_key"
                        val fields = if (generate) emptySet() else credentialFields
                        expect(values.keys == fields + setOf("_action", "_operation", "_revision", "weatherVersion") + values.keys.intersect(setOf("weatherBase")),
                            "", "和风表单格式无效")
                        expect(values["weatherVersion"] == step.revision.toString(), "", "天气配置已变化，请检查设备状态")
                        values["weatherBase"]?.let {
                            expect(it == configBases["include_qw"].toString(), "", "和风凭据已变化，请重新核对当前配置")
                        }
                        if (generate) expect(snapshot.pendingKey == null, "qw_key",
                            "已有待注册密钥。请在 X08E 的和风服务配置中管理。")
                        val change = if (generate) null else prepare(values - setOf("_operation", "weatherVersion", "weatherBase")).single()
                        prepareWeatherReview(kind, change, snapshot)
                    }
                }
                SettingsEntryReply(200, stateJson().put("config", publicModel()).put("weatherReceipt", operations.receipt(operationId)).toString())
            }
        }

        private fun prepareWeatherReview(kind: String, change: Change?, previous: PortalWeather): ReviewedPortalOperations.Operation {
            val current = step
            val generate = kind == "generate_key"
            fun complete(state: String, message: String, saveApplied: Boolean = false) {
                snapshot = captureWeather()
                if (snapshot.config !== previous.config || snapshot.pendingKey !== previous.pendingKey) bumpConfig("include_qw")
                step = WeatherStep(current.revision + 1, kind, state, message, saveApplied)
                if (!generate && active()) toast(message)
            }
            fun save(test: Boolean, done: (Boolean?, String) -> Unit): (() -> Unit)? {
                var stop: (() -> Unit)? = null
                checkNotNull(change).apply { saved ->
                    when {
                        saved is ChangeOutcome.Failed || saved is ChangeOutcome.Unknown -> {
                            val message = "凭据保存失败。${saved.message}"
                            complete("save_failed", message)
                            done(false, message)
                        }
                        !test -> {
                            val message = "${saved.message}。此次未验证连接。"
                            complete("saved_unverified", message, saveApplied = true)
                            done(true, message)
                        }
                        else -> {
                            snapshot = captureWeather()
                            step = WeatherStep(current.revision, kind, "testing", "${saved.message}，正在测试连接", true)
                            stop = weather.test { verification ->
                                val state = when (verification) {
                                    WeatherConnectionTest.Verified -> "saved_verified"
                                    WeatherConnectionTest.NoWeather -> "saved_no_weather"
                                    is WeatherConnectionTest.Failed -> "saved_test_failed"
                                    is WeatherConnectionTest.NotRun -> "saved_test_not_run"
                                    WeatherConnectionTest.Cancelled -> "saved_test_cancelled"
                                }
                                val message = "${saved.message}。${verification.message}"
                                complete(state, message, saveApplied = true)
                                done(true, message)
                            }
                        }
                    }
                }
                return stop
            }
            step = WeatherStep(current.revision, kind, "pending", "请在 X08E 上核对并确认")
            return ReviewedPortalOperations.Operation(
                if (generate) "生成和风待注册密钥？" else "保存和风天气凭据？",
                change?.description ?: "手机请求生成 Ed25519 密钥。私钥保留在 X08E，门户会显示公钥。",
                onCancelled = { complete("cancelled", "已在 X08E 取消，可修改后重试") },
                confirmLabel = if (generate) "确认生成" else "保存并测试",
                alternativeLabel = if (generate) null else "仅保存",
                executeAlternative = if (generate) null else { done -> save(false, done) },
            ) { done ->
                if (!generate) save(true, done) else {
                    val created = runCatching {
                        check(weather.settings.config === previous.config && weather.settings.pendingKey == null)
                        weather.settings.generateKey()
                    }.isSuccess
                    val message = if (created) "已生成待注册密钥。请复制公钥并到和风控制台创建 JWT 凭据。"
                        else "无法生成待注册密钥，请检查设备上的天气设置"
                    complete(if (created) "success" else "failed", message)
                    done(created, message)
                    null
                }
            }
        }

        private fun publicKey(slot: String, title: String, key: QWeatherSigningKey) = JSONObject()
            .put("id", key.spkiSha256).put("slot", slot).put("title", title).put("pem", key.publicPem).put("spkiSha256", key.spkiSha256).put("qWeatherPemSha256", key.qWeatherPemSha256)

        fun post(values: Map<String, String>): SettingsEntryReply = try {
            when (values["_action"]) {
                "cancel" -> {
                    expect(values.keys == setOf("_action"), "", "取消请求格式无效")
                    response("已关闭扫码会话。此前已在 X08E 确认的保存仍然有效。", terminal = true)
                }
                "status" -> {
                    expect(values.keys == setOf("_action"), "", "状态请求格式无效")
                    status()
                }
                "calendar_state", "calendar_status", "calendar_submit" -> calendarRequest(values)
                "layout_state", "layout_status", "layout_submit", "diagnostics" -> deviceRequest(values)
                "generate_key", "save_weather", "weather_status" -> weatherRequest(values)
                "search" -> search(values)
                "submit", "config_status", "config_state" -> configRequest(values)
                "management_state" -> readManagement(values)
                "transfer_preview", "transfer_discard", "transfer_submit", "transfer_status" -> transferRequest(values)
                "management_submit", "management_status" -> onMain {
                    if (!active()) return@onMain response("会话已结束", code = 404)
                    val module = management ?: throw SettingsEntryError("", "设备暂不支持此管理分区")
                    val output = module.request(values, operations)
                    SettingsEntryReply(200, output.put("calendarOperation", operations.status()).toString())
                }
                else -> throw SettingsEntryError("", "操作无效")
            }
        } catch (error: SettingsEntryError) {
            val details = if (values["_action"] == "search") stateJson() else JSONObject()
            SettingsEntryReply(422, details.put("field", error.field).put("message", error.message).toString())
        }

        private fun transferRequest(values: Map<String, String>): SettingsEntryReply {
            val action = values.getValue("_action")
            val id = values["_operation"]
            expect(id?.matches(Regex("[a-f0-9]{32}")) == true, "", "传输标识无效")
            val operationId = checkNotNull(id)
            val kind = values["kind"]
            val base = setOf("_action", "_operation")
            val keys = when (action) {
                "transfer_preview", "transfer_discard" -> base + "kind"
                "transfer_submit" -> base + setOf("kind", "_revision") +
                    if (kind == "config_restore") setOf("version", "selection") else emptySet()
                else -> base
            }
            expect(values.keys == keys, "", "传输操作格式无效")
            return onMain {
                if (!active()) return@onMain response("会话已结束", code = 404)
                val result = JSONObject()
                when (action) {
                    "transfer_preview" -> result.put("preview", if (kind == "config_restore") backups.preview(operationId)
                        else incoming?.preview(kind.orEmpty(), operationId) ?: throw SettingsEntryError("", "文件传输不可用"))
                    "transfer_discard" -> {
                        when (kind) {
                            "config_restore" -> backups.discard(operationId)
                            "course", "apk" -> incoming?.discard(kind, operationId)
                            else -> throw SettingsEntryError("", "文件类型无效")
                        }
                    }
                    "transfer_submit" -> {
                        val fingerprint = JSONObject(values.toSortedMap()).toString().toByteArray().sha256()
                        operations.submit(operationId, fingerprint, values["_revision"]) {
                            when (kind) {
                                "config_export" -> backups.export(operationId)
                                "config_restore" -> backups.restore(operationId, values.getValue("version"), values.getValue("selection"))
                                "course", "apk" -> incoming?.prepare(kind, operationId)
                                    ?: throw SettingsEntryError("", "文件传输不可用")
                                else -> throw SettingsEntryError("", "传输操作无效")
                            }
                        }
                    }
                }
                if (action in setOf("transfer_submit", "transfer_status")) result.put("receipt", operations.receipt(operationId))
                if (incoming?.enteredAndroid(operationId) == true) result.put("apkPhase", "android")
                SettingsEntryReply(200, result.put("calendarOperation", operations.status()).toString())
            }
        }

        private fun readManagement(values: Map<String, String>): SettingsEntryReply {
            val response = java.util.concurrent.CompletableFuture<Result<JSONObject>>()
            main.post {
                if (!active() || response.isDone) {
                    response.complete(Result.failure(SettingsEntryError("", "扫码会话已结束")))
                    return@post
                }
                try {
                    val module = management ?: throw SettingsEntryError("", "设备暂不支持此管理分区")
                    module.read(values) {
                        response.complete(it.map { data -> data.put("calendarOperation", operations.status()) })
                    }
                } catch (error: Exception) {
                    response.complete(Result.failure(error))
                }
            }
            return try {
                val data = response.get(8, TimeUnit.SECONDS).getOrThrow()
                SettingsEntryReply(200, data.toString())
            } catch (_: java.util.concurrent.TimeoutException) {
                response.cancel(false)
                SettingsEntryReply(504, """{"message":"设备读取超时，请稍后重试"}""")
            }
        }

        private fun configRequest(values: Map<String, String>): SettingsEntryReply {
            if (values["_action"] == "config_state") return onMain {
                expect(values.keys == setOf("_action"), "", "状态请求格式无效")
                if (!active()) return@onMain response("会话已结束", code = 404)
                if (!operations.busy) refreshConfiguration()
                SettingsEntryReply(200, stateJson().put("config", publicModel()).toString())
            }
            val id = values["_operation"]
            expect(id?.matches(Regex("[a-f0-9]{32}")) == true, "", "配置操作标识无效")
            val operationId = checkNotNull(id)
            return onMain {
                if (!active()) return@onMain response("会话已结束", code = 404)
                if (values["_action"] == "submit") {
                    val fingerprint = JSONObject(values.toSortedMap()).toString().toByteArray().sha256()
                    operations.submit(operationId, fingerprint, values["_revision"]) {
                        refreshConfiguration()
                        checkConfigBases(values["bases"], values["configVersion"], values)
                        val changes = prepare(values - setOf("_operation", "configVersion", "bases"))
                        ReviewedPortalOperations.Operation("待保存配置", changes.joinToString("\n\n") {
                            "${it.title}\n${it.description}"
                        }) { done ->
                            applyConfiguration(changes, done)
                            null
                        }
                    }
                } else expect(values.keys == setOf("_action", "_operation"), "", "状态请求格式无效")
                if (!operations.busy) refreshConfiguration()
                SettingsEntryReply(200, stateJson().put("config", publicModel())
                    .put("configReceipt", operations.receipt(operationId)).toString())
            }
        }

        private fun applyConfiguration(changes: List<Change>, done: (Boolean?, String) -> Unit) {
            val results = mutableListOf<Pair<String, ChangeOutcome>>()
            fun next(index: Int) {
                if (index == changes.size) {
                    refreshConfiguration()
                    val saved = if (results.all { it.second is ChangeOutcome.Cancelled }) null
                        else results.all { it.second is ChangeOutcome.Applied }
                    done(saved, results.joinToString("；") { (name, result) ->
                        val status = when (result) {
                            is ChangeOutcome.Applied -> "已应用"
                            is ChangeOutcome.Failed -> "失败"
                            is ChangeOutcome.Cancelled -> "已取消"
                            is ChangeOutcome.Unknown -> "待核对"
                        }
                        "$name · $status · ${result.message}"
                    })
                    if (active()) onSaved()
                    return
                }
                val change = changes[index]
                var completed = false
                val finish: (ChangeOutcome) -> Unit = {
                    if (!completed) {
                        completed = true
                        results.add(change.title to it)
                        main.post { next(index + 1) }
                    }
                }
                try { change.apply(finish) } catch (_: Exception) {
                    finish(ChangeOutcome.Unknown("请先读取原操作回执和设备当前配置"))
                }
            }
            next(0)
        }

        private fun deviceRequest(values: Map<String, String>): SettingsEntryReply {
            val action = values.getValue("_action")
            val id = values["_operation"]
            val keys = when (action) {
                "layout_submit" -> setOf("_action", "_operation", "_revision", "kind")
                "layout_status" -> setOf("_action", "_operation")
                else -> setOf("_action")
            }
            expect(values.keys == keys && (id == null || id.matches(Regex("[a-f0-9]{32}"))), "", "布局操作标识无效")
            return onMain {
                if (!active()) return@onMain response("会话已结束", code = 404)
                if (action == "diagnostics") {
                    val snapshot = diagnosticSnapshot?.invoke()
                    val report = snapshot?.report() ?: diagnostics?.invoke(true)
                        ?: throw SettingsEntryError("", "设备诊断不可用")
                    val data = JSONObject().put("report", report)
                    snapshot?.let { data.put("snapshot", it.portalJson()) }
                    return@onMain SettingsEntryReply(200, data.toString())
                }
                val files = layouts ?: throw SettingsEntryError("", "设备暂不支持布局备份")
                if (action == "layout_submit") {
                    val operationId = checkNotNull(id)
                    val revision = values["_revision"]
                    when (values["kind"]) {
                        "export" -> operations.submit(operationId, "layout_export", revision) { files.prepareExport(operationId) }
                        "restore" -> operations.submitChecked(operationId, "layout_restore", revision) { files.prepareRestore(operationId) }
                        else -> throw SettingsEntryError("", "布局操作无效")
                    }
                }
                val state = JSONObject().put("operation", operations.status())
                if (id != null) state.put("receipt", operations.receipt(id))
                SettingsEntryReply(200, state.toString())
            }
        }

        // Main-queue ordering lets a receipt query observe an in-flight submission before
        // it fences the ID of an unaccepted request.
        private fun calendarRequest(values: Map<String, String>): SettingsEntryReply {
            val action = values.getValue("_action")
            val id = values["_operation"]
            if (action == "calendar_state") {
                expect(values.keys == setOf("_action"), "", "状态请求格式无效")
            } else {
                expect(id?.matches(Regex("[a-f0-9]{32}")) == true, "", "日历操作标识无效")
                if (action == "calendar_status") {
                    expect(values.keys == setOf("_action", "_operation"), "", "状态请求格式无效")
                }
            }
            return onMain {
                if (!active()) return@onMain response("会话已结束", code = 404)
                if (action == "calendar_submit") {
                    val fingerprint = values.toSortedMap().entries.joinToString("\u0000") {
                        "${it.key}\u0000${it.value}"
                    }.toByteArray(Charsets.UTF_8).sha256()
                    if (values["kind"]?.startsWith("ics_") == true) {
                        operations.submitChecked(checkNotNull(id), fingerprint, values["_revision"]) {
                            (files ?: throw SettingsEntryError("", "设备暂不支持 ICS 文件")).prepare(values, id)
                        }
                    } else operations.submit(checkNotNull(id), fingerprint, values["_revision"]) {
                        calendar.prepare(values)
                    }
                }
                val state = stateJson()
                if (id != null) state.put("calendarReceipt", operations.receipt(id))
                state.put("webcalPreview", sources.previewState ?: JSONObject.NULL)
                if (action == "calendar_state") {
                    files?.reloadIfFailed()
                    state.put("calendar", calendar.read().put("ics", files?.state() ?: JSONObject.NULL))
                }
                SettingsEntryReply(200, state.toString())
            }
        }

        private fun onMain(action: () -> SettingsEntryReply): SettingsEntryReply {
            val task = CalendarMainTask(action)
            main.post(task)
            return try {
                when (val result = task.await(8, TimeUnit.SECONDS)) {
                    is CalendarMainTask.Result.Done -> result.value
                    CalendarMainTask.Result.NotStarted -> SettingsEntryReply(504,
                        JSONObject().put("delivery", "not_started").put("message", "设备忙，请检查操作状态后重试").toString())
                    CalendarMainTask.Result.InProgress -> SettingsEntryReply(504,
                        JSONObject().put("delivery", "unknown").put("message", "设备仍在处理请求，正在核对操作状态").toString())
                }
            } catch (error: ExecutionException) {
                throw (error.cause as? SettingsEntryError ?: error)
            } finally {
                task.preventStart()
                main.removeCallbacks(task)
            }
        }

        private fun search(values: Map<String, String>): SettingsEntryReply {
            val query = values["query"].orEmpty().trim()
            expect(values.keys == setOf("_action", "query") && query.length in 1..100, "query", "请输入 1–100 字的城市或区县名称")
            expect(step.state !in setOf("pending", "testing"), "query", "请先完成 X08E 上正在处理的请求")
            expect(snapshot.config != null, "query", "请先在和风分区保存凭据并在 X08E 确认，也可以用自有坐标添加地点")
            expect(searches < 12, "query", "本次会话的地点搜索次数已用完")
            searches++
            val latch = CountDownLatch(1)
            var payload: List<WeatherServices.City> = emptyList()
            var error: String? = null
            var stop: (() -> Unit)? = null
            val start = Runnable {
                if (!active()) {
                    latch.countDown()
                    return@Runnable
                }
                stop = weather.search(query) { cities, failure ->
                    refreshConfiguration()
                    payload = cities.take(20)
                    error = failure
                    latch.countDown()
                }
            }
            main.post(start)
            try {
                if (!latch.await(12, TimeUnit.SECONDS)) return response("搜索超时，请重试。", code = 504)
                error?.let { throw SettingsEntryError("query", it) }
                val cities = payload.mapNotNull { city ->
                    val id = city.locationId?.takeIf { it.matches(Regex("[0-9]{9}")) } ?: return@mapNotNull null
                    cityIds += id
                    JSONObject().put("id", id).put("title", "${city.name} · ${city.area}")
                }
                val first = payload.firstOrNull()?.attribution
                val credit = first?.let { (it.sources + it.statements + it.licenses + listOfNotNull(it.link)).distinct().joinToString(" · ") }
                return SettingsEntryReply(200, stateJson().put("cities", JSONArray(cities))
                    .put("credit", credit.orEmpty()).toString())
            } finally {
                main.removeCallbacks(start)
                main.post { stop?.invoke() }
            }
        }

        private fun prepare(values: Map<String, String>): List<Change> {
            val ha = this.ha
            val hasToken = this.hasToken
            val tokenStamp = this.tokenStamp
            val oldAccount = this.oldAccount
            val davPublic = this.davPublic
            val refresh = this.refresh
            val limit = this.limit
            val groups = listOf(
                if ("ha_fleet" in values) listOf("ha_fleet") else listOf("ha_url", "ha_token", "ha_mode", "ha_weather"),
                listOf("dav_url", "dav_username", "dav_password"),
                credentialFields,
                listOf("mode", "budget"), listOf("places"),
            )
            expect(values.keys.all { it in setOf("_action", "_revision") || groups.any { group -> it in group } }, "", "提交包含未知字段")
            fun includes(index: Int): Boolean {
                val group = groups[index]
                if (group.none(values::containsKey)) return false
                expect(group.all(values::containsKey), "", "提交缺少必填字段")
                return true
            }
            fun field(name: String, max: Int, trim: Boolean = true): String {
                val value = values.getValue(name).let { if (trim) it.trim() else it }
                expect(value.length <= max, name, "输入超出长度限制")
                return value
            }
            val weatherAtSubmission = snapshot
            val qw = weatherAtSubmission.config
            val pendingKey = weatherAtSubmission.pendingKey
            val jwt = qw?.auth as? QWeatherAuth.Jwt
            return buildList {
                if ("ha_fleet" in values) {
                    val prior = backend.fleet
                    val draft = checked("ha_fleet", "请检查服务器名称、地址、凭据及配置版本") {
                        prior.review(JSONObject(field("ha_fleet", 128 * 1024)))
                    }
                    add(immediate("Home Assistant", draft.summary(prior)) {
                        check(backend.tokenStamp() == tokenStamp)
                        backend.saveFleet(draft)
                    })
                } else if (includes(0)) {
                    val raw = field("ha_url", 2048)
                    val url = checked("ha_url", "请输入有效的 HA 服务地址") {
                        require(raw.isNotBlank()); HaEndpoint.parse(raw).base
                    }
                    val token = field("ha_token", 8192)
                    val selected = field("ha_mode", 24)
                    val mode = checked("ha_mode", "请选择有效的连接模式") {
                        if (selected.isEmpty() && ha.mode == BackendMode.DEMO && ha.baseUrl.isBlank() && !hasToken)
                            BackendMode.HOME_ASSISTANT
                        else BackendMode.valueOf(selected)
                    }
                    val currentUrl = runCatching { HaEndpoint.parse(ha.baseUrl).base }.getOrDefault("")
                    try {
                        requireHaToken(url, currentUrl, hasToken, token, required = mode == BackendMode.HOME_ASSISTANT)
                    } catch (error: HaTokenRequired) {
                        throw SettingsEntryError("ha_token", error.message.orEmpty())
                    }
                    val entity = field("ha_weather", 255)
                    expect(entity.isEmpty() || entity.matches(Regex("weather\\.[a-z0-9_]+")), "ha_weather", "请输入 weather. 开头的实体 ID")
                    val candidate = ha.copy(mode = mode, baseUrl = url, weatherEntity = entity)
                    add(immediate("Home Assistant", "$url · ${if (mode == BackendMode.HOME_ASSISTANT) "连接 HA" else "演示模式"}\n令牌${if (token.isEmpty()) "保留原设置" else "已填写"} · 天气实体 ${entity.ifEmpty { "自动选择" }}") {
                        check(backend.settings == ha && backend.tokenStamp() == tokenStamp)
                        backend.save(candidate, token)
                    })
                }
                if (includes(1)) {
                    val url = field("dav_url", 2048)
                    val username = field("dav_username", 256, trim = false)
                    val password = field("dav_password", 4096, trim = false)
                    checked("dav_url", "请输入有效的 HTTP 或 HTTPS WebDAV 地址") { WebDavClient().url(url) }
                    expect(username.isNotBlank() && ':' !in username, "dav_username", "请输入有效用户名（不能包含冒号）")
                    val candidate = checked("dav_password", "请输入密码。只有服务器、用户名和 TLS 信任均一致时才能留空") {
                        WebDavCredentials.candidate(oldAccount, url, username, password,
                            WebDavCredentials.inheritedCertificate(oldAccount, url, username))
                    }
                    add(Change("WebDAV", "$url · $username\n密码${if (password.isEmpty()) "保留原设置" else "已填写"}") { done ->
                        if (dav.publicAccount() != davPublic) done(outcome("账号已变化，请重新填写"))
                        else davConfirmation = saveImportAccount(context, dav, sync, oldAccount, candidate,
                            canReview = ::active) { error ->
                            done(if (error == "已取消账号更换" || error == "扫码会话已结束，账号更换已取消")
                                ChangeOutcome.Cancelled(error) else outcome(error))
                        }?.also { dialog ->
                            dialog.setOnDismissListener { if (davConfirmation === dialog) davConfirmation = null }
                        }
                    })
                }
                if (includes(2)) {
                    val host = checked("qw_host", "请输入和风控制台分配的专属 API Host") { qWeatherHost(field("qw_host", 256)) }
                    val api = field("qw_api", 256)
                    val auth = when (field("qw_auth", 8)) {
                        "api" -> checked("qw_api", "请输入该 API Host 的有效 API Key") {
                            if (api.isNotEmpty()) QWeatherAuth.ApiKey(api)
                            else requireNotNull(qw?.takeIf { it.host == host }?.auth as? QWeatherAuth.ApiKey)
                        }
                        "jwt" -> {
                            fun id(name: String) = field(name, 64).also {
                                expect(it.matches(Regex("[A-Za-z0-9]{1,64}")), name, "请输入由字母和数字组成的标识")
                            }
                            val keyId = field("qw_key", 64)
                            val key = listOfNotNull(jwt?.key, pendingKey).firstOrNull { it.spkiSha256 == keyId }
                            expect(key != null, "qw_key", "请申请生成密钥并在 X08E 确认，或在设备上导入旧私钥")
                            expect(api.isEmpty(), "qw_api", "JWT 模式不能提交 API Key")
                            QWeatherAuth.Jwt(id("qw_kid"), id("qw_iss"), id("qw_sub"), checkNotNull(key))
                        }
                        else -> throw SettingsEntryError("qw_auth", "请选择有效的认证方式")
                    }
                    val detail = if (auth is QWeatherAuth.Jwt)
                        "JWT · kid ${auth.kid} · iss ${auth.issuer} · sub ${auth.subject}\n和风公钥文本 SHA-256 ${auth.key.qWeatherPemSha256}"
                    else "API Key ${if (api.isEmpty()) "保留原设置" else "已填写"}"
                    add(immediateResult("和风天气凭据", "$host\n$detail") {
                        check(weather.settings.config === qw && weather.settings.pendingKey === pendingKey)
                        if (weather.configure(host, auth)) "凭据已保存" else "凭据未变化"
                    })
                }
                if (includes(3)) {
                    val mode = checked("mode", "请选择有效的刷新模式") { WeatherRefreshMode.valueOf(field("mode", 12)) }
                    val max = field("budget", 7).toIntOrNull()
                    expect(max != null && max in 1..1_000_000, "budget", "月请求上限应为 1–1,000,000")
                    if (mode != refresh.mode) add(immediate("和风刷新模式", mode.title) {
                        check(weather.refreshPolicy == refresh)
                        weather.setRefreshPolicy(refresh.copy(mode = mode))
                    })
                    if (max != limit) add(immediate("和风本机月预算", "$max 次") {
                        check(weather.budget.stats().limit == limit)
                        weather.setBudgetLimit(checkNotNull(max))
                    })
                }
                if (includes(4)) addAll(placeChanges(values.getValue("places")))
                expect(isNotEmpty(), "", "请选择至少一项配置修改")
            }
        }

        private fun placeChanges(raw: String): List<Change> {
            val rows = checked("places", "地点表单格式无效") { JSONArray(raw) }
            expect(rows.length() in 1..12, "places", "一次可提交 1–12 个地点")
            val edited = mutableSetOf<String>()
            return (0 until rows.length()).map { index ->
                val row = checked("places", "地点表单格式无效") { rows.getJSONObject(index) }
                val keys = setOf("id", "name", "zone", "lat", "lon", "locationId", "city")
                expect(row.keys().asSequence().toSet() == keys, "places", "地点表单含未知字段或缺少字段")
                fun field(key: String, max: Int): String {
                    val text = (row.opt(key) as? String)?.trim()
                    expect(text != null && text.length <= max && text.none(Char::isISOControl), "places", "地点字段格式或长度无效")
                    return checkNotNull(text)
                }
                val id = field("id", 64)
                val previous = savedPlaces[id]
                expect(id.isEmpty() || (previous != null && edited.add(id)), "places", "待编辑地点无效或重复")
                val name = field("name", 100)
                expect(name.isNotBlank(), "places", "请填写地点名称")
                val zone = checked("places", "请输入 IANA 时区，例如 Asia/Shanghai") {
                    val value = field("zone", 64)
                    require(value in ZoneId.getAvailableZoneIds()); ZoneId.of(value)
                }
                val lat = field("lat", 32)
                val lon = field("lon", 32)
                val locationId = field("locationId", 40)
                val city = field("city", 9)
                if (city.isNotEmpty()) {
                    expect(id.isEmpty() && city in cityIds && lat.isEmpty() && lon.isEmpty() && locationId.isEmpty(),
                        "places", "请通过搜索选择要收藏的公开地点")
                    Change("收藏 $name", "${zone.id} · 核对和风公开地点 $city 后收藏") { done ->
                        weather.favorite(null, city, name, zone) { _, error -> done(outcome(error)) }
                    }
                } else {
                    val sources = previous?.sources.orEmpty()
                    val nextSources = if (lat.isEmpty() && lon.isEmpty()) {
                        expect(locationId.isEmpty(), "places", "填写历史天气编号时需要提供坐标")
                        sources
                    } else {
                        val source = checked("places", "请填写有效经纬度（最多 20 位小数）和可选的 Location ID") {
                            val decimal = Regex("[+-]?[0-9]{1,3}(\\.[0-9]{1,20})?")
                            require(lat.matches(decimal) && lon.matches(decimal))
                            WeatherSourceRef.QWeather(WeatherCoordinates(lat.toBigDecimal(), lon.toBigDecimal()), locationId.ifEmpty { null })
                        }
                        val first = sources.indexOfFirst { it is WeatherSourceRef.QWeather }
                        if (first < 0) listOf(source) + sources
                        else sources.mapIndexed { position, old -> if (position == first) source else old }
                    }
                    expect(nextSources.isNotEmpty(), "places", "新地点需要填写自己的经纬度或搜索并收藏")
                    val place = WeatherPlace(previous?.id ?: UUID.randomUUID().toString(), name, zone, nextSources, previous?.favorite == true)
                    val detail = if (lat.isEmpty()) "保留已有来源" else
                        listOf("$lat, $lon", locationId.takeIf(String::isNotEmpty)?.let { "历史天气编号 $it" })
                            .filterNotNull().joinToString(" · ")
                    immediate(if (previous == null) "添加 $name" else "编辑 ${previous.name} → $name", "${zone.id} · $detail") {
                        check(previous == null || weather.places.get(previous.id) == previous)
                        weather.places.save(place)
                    }
                }
            }
        }
    }

    private fun response(message: String, terminal: Boolean = false, code: Int = 200) =
        SettingsEntryReply(code, JSONObject().put("message", message).toString(), terminal)

    private fun expect(condition: Boolean, field: String, message: String) {
        if (!condition) throw SettingsEntryError(field, message)
    }

    private inline fun <T> checked(field: String, message: String, validate: () -> T): T = try {
        validate()
    } catch (_: Exception) {
        throw SettingsEntryError(field, message)
    }
}
