package com.dormpanel.app.dashboard

import com.dormpanel.app.apps.AppConfiguration
import com.dormpanel.app.dashboard.card.SwitchCardConfiguration
import com.dormpanel.app.dashboard.card.WeatherCardConfiguration
import com.dormpanel.app.dashboard.card.isWeatherCard
import com.dormpanel.app.dashboard.card.place
import com.dormpanel.app.dashboard.catalog.CONTROL_CARD_KINDS
import com.dormpanel.app.dashboard.catalog.controlCardTarget
import com.dormpanel.app.dashboard.catalog.resolve
import com.dormpanel.app.icloud.CardCalendars
import org.json.JSONObject

internal class DashboardBackupService(private val model: DashboardViewModel) {
    var pendingExport: ByteArray? = null

    fun export() = DashboardBackup.encode(model.stateHolder.backupCards())

    fun decode(bytes: ByteArray) = DashboardBackup.decode(bytes, model.registry)

    fun preview(layout: DashboardBackup.Layout): DashboardStateHolder.RestorePreview {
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
                else -> card.providerType.isWeatherCard() && (WeatherCardConfiguration.decode(json) as? WeatherCardConfiguration.Bound)
                    ?.let { it.place(backend.weatherRepository.places) == null } == true
            }
            if (missing) "第 ${index + 1} 张可恢复卡片（${card.providerType}）的绑定未找到或暂不可验证。恢复后请检查连接、重新绑定，或移除后添加正确的卡片。"
            else null
        }
        return model.stateHolder.previewRestore(layout, warnings)
    }

    fun restore(preview: DashboardStateHolder.RestorePreview, done: (Result<Unit>) -> Unit) =
        model.stateHolder.restore(preview, done)
}
