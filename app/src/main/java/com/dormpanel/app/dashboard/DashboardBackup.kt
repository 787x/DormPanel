package com.dormpanel.app.dashboard

import com.dormpanel.app.dashboard.card.DashboardCardRegistry
import com.dormpanel.app.dashboard.card.SwitchCardConfiguration
import com.dormpanel.app.dashboard.card.WeatherCardConfiguration
import com.dormpanel.app.dashboard.card.isSwitchCard
import com.dormpanel.app.dashboard.card.HaCardConfiguration
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.dashboard.card.isWeatherCard
import com.dormpanel.app.dashboard.catalog.CONTROL_CARD_KINDS
import com.dormpanel.app.dashboard.catalog.controlCardTarget
import com.dormpanel.app.dashboard.model.CardSize
import com.dormpanel.app.dashboard.model.DashboardGridPolicy
import com.dormpanel.app.dashboard.model.PlacedCard
import com.dormpanel.app.dashboard.persistence.QuarantinedCard
import com.dormpanel.app.dashboard.persistence.RawDashboardCard
import com.dormpanel.app.dashboard.persistence.RecoveryReason
import com.dormpanel.app.icloud.CardCalendars
import com.dormpanel.app.weather.WeatherSourceRef
import com.dormpanel.app.productivity.ProductivityLayoutSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.nio.ByteBuffer

internal object DashboardBackup {
    const val MAX_BYTES = 128 * 1024
    const val FILENAME = "DormPanel-layout.json"
    private const val FORMAT = "DormPanel.dashboard"
    private const val VERSION = 3
    private val identifier = Regex("[a-zA-Z0-9_-]{1,100}")
    private val providerType = Regex("[a-zA-Z0-9_.-]{1,100}")
    private val entity = Regex("[a-zA-Z0-9_.:-]{1,200}")
    private val coordinate = Regex("-?[0-9]{1,3}(?:\\.[0-9]{1,23})?(?:[eE][+-]?[0-9]{1,2})?")
    private val component = Regex("[a-zA-Z0-9_.]+/[a-zA-Z0-9_.$]+")
    private val grid = DashboardGridPolicy.definition

    data class Layout(
        val cards: List<PlacedCard>,
        val isolated: List<QuarantinedCard>,
        val warnings: List<String>,
    )

    fun read(input: InputStream): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            require(output.size() + count <= MAX_BYTES) { "布局文件超过 128 KiB" }
            output.write(buffer, 0, count)
        }
    }

    fun encode(cards: List<PlacedCard>): ByteArray {
        val entries = cards.map { card ->
            val configuration = runCatching { safeConfiguration(card.providerType, parse(card.configurationJson)) }
                .getOrNull() ?: throw IllegalArgumentException("卡片 ${card.providerType} 的配置无法安全导出，请先在桌面检查该卡片")
            JSONObject().put("id", card.id).put("type", card.providerType)
                .put("column", card.column).put("row", card.row)
                .put("width", card.size.columnSpan).put("height", card.size.rowSpan)
                .put("configuration", configuration).apply {
                    card.visibilityRuleJson?.let { put("visibilityRule", visibilityRule(parse(it))) }
                }
        }
        return JSONObject().put("format", FORMAT).put("version", VERSION).put("cards", JSONArray(entries))
            .toString(2).toByteArray(Charsets.UTF_8).also { require(it.size <= MAX_BYTES) { "布局文件超过 128 KiB" } }
    }

    fun decode(bytes: ByteArray, registry: DashboardCardRegistry): Layout {
        require(bytes.size in 1..MAX_BYTES) { "布局文件为空或超过 128 KiB" }
        val root = runCatching { parse(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()) }
            .getOrElse { throw IllegalArgumentException("布局文件不是有效的 UTF-8 JSON") }
        val version = root.opt("version") as? Int
        require(root.opt("format") == FORMAT && (version in 1..VERSION)) { "布局文件格式或版本不受支持" }
        val array = root.optJSONArray("cards") ?: throw IllegalArgumentException("布局文件缺少卡片列表")
        require(array.length() <= grid.columns * grid.rows) { "卡片数量超过网格容量" }
        val ids = mutableSetOf<String>()
        val occupied = mutableSetOf<Pair<Int, Int>>()
        val cards = mutableListOf<PlacedCard>()
        val isolated = mutableListOf<QuarantinedCard>()
        val warnings = mutableListOf<String>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: throw IllegalArgumentException("第 ${index + 1} 张卡片的结构无效")
            val id = item.opt("id") as? String
            val type = item.opt("type") as? String
            require(id != null && identifier.matches(id) && ids.add(id)) { "第 ${index + 1} 张卡片的实例 ID 无效或重复" }
            require(type != null && providerType.matches(type)) { "第 ${index + 1} 张卡片的类型无效" }
            fun number(key: String) = item.opt(key) as? Int ?: throw IllegalArgumentException("卡片网格坐标或尺寸无效")
            val column = number("column")
            val row = number("row")
            val width = number("width")
            val height = number("height")
            require(width in 1..grid.columns && height in 1..grid.rows &&
                column in 0..grid.columns - width && row in 0..grid.rows - height) { "第 ${index + 1} 张卡片超出网格或尺寸无效" }
            for (y in row until row + height) for (x in column until column + width) {
                require(occupied.add(x to y)) { "第 ${index + 1} 张卡片与其他卡片重叠" }
            }
            val policy = registry.sizePolicy(type)
            val size = CardSize(width, height)
            require(policy == null || policy.allows(size)) { "第 ${index + 1} 张卡片的尺寸不受支持" }
            val rawConfig = item.optJSONObject("configuration")
            val configuration = if (policy == null || rawConfig == null || rawConfig.toString().length > 4096) null
                else runCatching {
                    if (version == 1 && ProductivityLayoutSource.supports(type)) require(rawConfig.length() == 0)
                    safeConfiguration(type, rawConfig)
                }.getOrNull()
            val rule = runCatching {
                if (version == VERSION && item.has("visibilityRule"))
                    visibilityRule(item.getJSONObject("visibilityRule")).toString()
                else null
            }
            if (configuration == null || rule.isFailure) {
                // Unknown fields may contain credentials. Isolate the placement and only retain allowlisted configuration.
                val reason = if (policy == null) "卡片类型不受支持" else "配置不受支持"
                warnings += "第 ${index + 1} 张卡片（$type）$reason，位置与尺寸已隔离，未经验证的配置不会保存。"
                isolated += QuarantinedCard(RawDashboardCard(id, type, column, row, width, height, "{}"),
                    RecoveryReason.BACKUP_ISOLATED)
            } else {
                cards += PlacedCard(id, type, column, row, size, configuration.toString(), rule.getOrThrow())
            }
        }
        require(cards.isNotEmpty() || isolated.isEmpty()) { warnings.joinToString("\n") + "\n没有可恢复的卡片，无法替换现有布局。" }
        return Layout(cards, isolated, warnings)
    }

    private fun visibilityRule(json: JSONObject) = com.dormpanel.app.today.VisibilityRule.decode(json).encode()

    private fun parse(text: String): JSONObject = BackupJson(text).read()

    private fun safeConfiguration(type: String, json: JSONObject): JSONObject {
        com.dormpanel.app.f1.F1CardType.fromType(type)?.let {
            return com.dormpanel.app.f1.F1CardConfig.validate(json).json()
        }
        HaCardKind.forType(type)?.let { kind ->
            return JSONObject(requireNotNull(HaCardConfiguration.decode(kind, json.toString())).encode(kind))
        }
        fun only(vararg keys: String) = require(json.keys().asSequence().all { it in keys })
        fun text(key: String, pattern: Regex) {
            if (json.has(key)) require((json.get(key) as? String)?.matches(pattern) == true)
        }
        when {
            type.isWeatherCard() -> {
                val source = json.optJSONObject("source")
                if (source?.opt("kind") == "qw") {
                    require(listOf("lat", "lon").all { (source.opt(it) as? String)?.matches(coordinate) == true })
                }
                val binding = WeatherCardConfiguration.decode(json.toString())
                require(binding != WeatherCardConfiguration.Invalid)
                if (binding is WeatherCardConfiguration.Bound) {
                    require(entity.matches(binding.placeId))
                    val server = binding.source as? WeatherSourceRef.HomeAssistant
                    require(server == null || entity.matches(server.serverId))
                }
            }
            type.isSwitchCard() || type in setOf("climate", "fan") -> {
                only("source", "device", "name", "channels")
                val config = requireNotNull(SwitchCardConfiguration.decode(json.toString()))
                require(config.canSave(if (type.isSwitchCard()) type else "switch"))
                if (!type.isSwitchCard()) require(controlCardTarget(json.toString(),
                    CONTROL_CARD_KINDS.first { it.name.equals(type, ignoreCase = true) }) != null)
                val canonical = JSONObject(config.encode())
                require(hasTypedBindingFields(json))
                return canonical
            }
            ProductivityLayoutSource.supports(type) -> ProductivityLayoutSource.readPortable(json)
            type == com.dormpanel.app.today.TodayCardProvider.TYPE -> com.dormpanel.app.today.TodayConfig.decode(json)
            type == "calendar" -> {
                only("icloudCalendars")
                requireNotNull(CardCalendars.decodeOrNull(json.toString()))
            }
            type == com.dormpanel.app.agent.AI_CARD -> return com.dormpanel.app.agent.AgentCardConfig.decode(json).encode()
            type == "app" -> { only("component"); require(json.has("component")); text("component", component) }
            type == "light" -> { only("lightId"); text("lightId", entity) }
            type == "sensor" -> { only("sensorId"); text("sensorId", entity) }
            else -> only()
        }
        return json
    }

    private fun hasTypedBindingFields(json: JSONObject): Boolean {
        if (!validBindingFields(json, setOf("source", "device", "name", "channels"))) return false
        val channels = json.getJSONArray("channels")
        return (0 until channels.length()).all {
            validBindingFields(channels.getJSONObject(it), setOf("entity", "device", "entry", "name"))
        }
    }

    private fun validBindingFields(json: JSONObject, fields: Set<String>) = json.keys().asSequence().all { key ->
        key in fields && when (key) {
            "channels" -> json.opt(key) is JSONArray
            "device" -> json.isNull(key) || (json.opt(key) as? String)?.matches(entity) == true
            "name" -> (json.opt(key) as? String)?.let { it.length <= 200 && it.none(Char::isISOControl) } == true
            else -> (json.opt(key) as? String)?.matches(entity) == true
        }
    }
}
