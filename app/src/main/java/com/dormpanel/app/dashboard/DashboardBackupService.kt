package com.dormpanel.app.dashboard

import com.dormpanel.app.apps.AppConfiguration
import com.dormpanel.app.dashboard.card.SwitchCardConfiguration
import com.dormpanel.app.dashboard.card.WeatherCardConfiguration
import com.dormpanel.app.dashboard.card.isWeatherCard
import com.dormpanel.app.dashboard.card.HaCardConfiguration
import com.dormpanel.app.data.HaCardKind
import com.dormpanel.app.dashboard.card.place
import com.dormpanel.app.dashboard.catalog.CONTROL_CARD_KINDS
import com.dormpanel.app.dashboard.catalog.controlCardTarget
import com.dormpanel.app.dashboard.catalog.resolve
import com.dormpanel.app.icloud.CardCalendars
import com.dormpanel.app.productivity.ProductivityLayoutSource
import com.dormpanel.app.schedule.ProductivityKind
import com.dormpanel.app.schedule.ProductivityView
import org.json.JSONObject
import java.nio.ByteBuffer

internal class DashboardBackupService(private val model: DashboardViewModel) {
    var pendingExport: ByteArray? = null

    fun export(): ByteArray {
        val cards = model.stateHolder.backupCards()
        val sources by lazy {
            val (bytes, cached) = model.productivityBindings.backupSnapshot()
            val persisted = bytes?.let { BackupJson(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(it)).toString()).read() }
            (persisted ?: JSONObject()) to cached?.let(::JSONObject)
        }
        return DashboardBackup.encode(cards.map { card ->
            if (!ProductivityLayoutSource.supports(card.providerType)) card
            else try {
                val binding = ProductivityLayoutSource.binding(card, BackupJson(card.configurationJson).read())
                val (persisted, cached) = sources
                val source = ProductivityLayoutSource.portable(binding.readForBackup(persisted, cached))
                card.copy(configurationJson = source.toString())
            } catch (_: Exception) {
                val name = if (card.providerType == "todo") "Todo" else "备忘"
                throw IllegalArgumentException("$name 卡片的来源配置无法读取或格式无效，请检查卡片绑定后重新导出。")
            }
        })
    }

    fun decode(bytes: ByteArray) = DashboardBackup.decode(bytes, model.registry)

    fun preview(layout: DashboardBackup.Layout, done: (Result<DashboardStateHolder.RestorePreview>) -> Unit) {
        val prepared = runCatching { previewLayout(layout) }
        val preview = prepared.getOrElse { done(Result.failure(it)); return }
        val sources = layout.cards.mapIndexedNotNull { index, card ->
            if (!ProductivityLayoutSource.supports(card.providerType)) null
            else Triple(index, card.providerType, ProductivityLayoutSource.readPortable(JSONObject(card.configurationJson)))
        }
        fun finish(shared: ProductivityView?) {
            val warnings = sources.map { (index, type, source) ->
                "第 " + (index + 1) + " 张可恢复卡片（" + type + "）" + productivitySourcePreview(type, source, shared)
            }
            done(Result.success(preview.copy(bindingWarnings = preview.bindingWarnings + warnings)))
        }
        if (sources.any { ProductivityLayoutSource.target(it.third) != null }) {
            model.productivityData.load(null) { finish(it.getOrNull()) }
        } else finish(null)
    }

    private fun previewLayout(layout: DashboardBackup.Layout): DashboardStateHolder.RestorePreview {
        val backend = model.dataSource
        val data = backend.state
        val warnings = layout.cards.mapIndexedNotNull { index, card ->
            val json = card.configurationJson
            val missing = when (card.providerType) {
                "light" -> JSONObject(json).optString("lightId", "desk") !in data.lights
                "sensor" -> JSONObject(json).optString("sensorId", "room") !in data.sensors
                "switch", "switch_group" -> SwitchCardConfiguration.decode(json)?.let { binding ->
                    binding.channels.any { data.switches.resolve(binding.sourceId, it.identity) == null }
                } == true
                "fan", "climate" -> {
                    val kind = CONTROL_CARD_KINDS.first { it.name.equals(card.providerType, ignoreCase = true) }
                    controlCardTarget(json, kind)?.resolve(backend.homeState.entities, kind) == null
                }
                "app" -> model.apps.apps.none { it.component == AppConfiguration.decode(json).component }
                "calendar" -> CardCalendars.decode(json).selected.orEmpty().any { id ->
                    model.cloudCalendar.calendars.none { it.id == id }
                }
                else -> HaCardKind.forType(card.providerType)?.let { kind ->
                    val binding = HaCardConfiguration.decode(kind, json)
                    binding == null || binding.scope != backend.haCards.scope ||
                        !backend.haCards.connected || backend.haCards.entity(binding.entityId) == null
                } ?: (card.providerType.isWeatherCard() && (WeatherCardConfiguration.decode(json) as? WeatherCardConfiguration.Bound)
                    ?.let { it.place(backend.weatherRepository.places) == null } == true)
            }
            if (missing) "第 ${index + 1} 张可恢复卡片（${card.providerType}）的绑定未找到或暂不可验证。恢复后请检查连接、重新绑定，或移除后添加正确的卡片。"
            else null
        }
        val cards = layout.cards.map { card ->
            if (!ProductivityLayoutSource.supports(card.providerType)) card
            else ProductivityLayoutSource.restored(card,
                ProductivityLayoutSource.readPortable(JSONObject(card.configurationJson)))
        }
        return model.stateHolder.previewRestore(layout.copy(cards = cards), warnings)
    }

    fun markNotStarted() = model.stateHolder.recordRestore(DashboardRestoreOutcome.NOT_STARTED)
    fun cancelRestore() = model.stateHolder.recordRestore(DashboardRestoreOutcome.CANCELLED)

    fun restore(preview: DashboardStateHolder.RestorePreview, done: (Result<Unit>) -> Unit) =
        model.stateHolder.restore(preview, done)
}

internal fun productivitySourcePreview(type: String, source: String, view: ProductivityView?): String {
    val target = ProductivityLayoutSource.target(source)
    if (source == ProductivityLayoutSource.REBIND) return "的原来源未知，需要重新绑定。"
    if (target == null) return "将使用此设备的本机数据。"
    val kind = if (type == "todo") ProductivityKind.TODO else ProductivityKind.MEMO
    return if (view?.version?.datasetId == target.datasetId &&
        kind.records(view.content).any { it.id == target.recordId }) "的共享来源已验证，可以恢复。"
    else "的共享来源暂不可验证，需要重新绑定。"
}
