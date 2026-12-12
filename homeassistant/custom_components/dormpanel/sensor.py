"""DormPanel app version and control capabilities."""

from homeassistant.components.sensor import SensorEntity
from homeassistant.helpers.device_registry import DeviceInfo

from .entity import DormPanelDiagnostic, setup_entities
from .const import DOMAIN

AGENT_SENSORS = {
    "active": "Active AI tasks", "queued": "Queued AI tasks", "approval": "AI approvals pending",
    "input": "AI user inputs pending", "ended": "AI executions ended today",
    "failed": "AI executions failed today", "tokens": "AI tokens today", "providers": "AI providers",
    "connection": "AI connection",
}


async def async_setup_entry(hass, entry, async_add_entities):
    setup_entities(hass, entry, async_add_entities, lambda controls, installation_id: [
        DormPanelVersion(controls, installation_id, "app_version", "App version"),
    ])
    async_add_entities(AgentSensor(source, key, title) for source in entry.runtime_data.agent_sources.values()
                       for key, title in AGENT_SENSORS.items())


class DormPanelVersion(DormPanelDiagnostic, SensorEntity):
    @property
    def native_value(self):
        return self.controls.relay.screens.get(self.installation_id, {}).get("app_version")


class AgentSensor(SensorEntity):
    _attr_should_poll = False
    _attr_has_entity_name = True

    def __init__(self, source, key, title):
        self.source = source
        self.key = key
        self._attr_name = title
        self._attr_unique_id = f"agent:{source.host}:{key}"
        self._attr_device_info = DeviceInfo(
            identifiers={(DOMAIN, "agent:" + source.host)}, name="Agent Bridge " + source.host,
            manufacturer="DormPanel", model="Agent Bridge",
        )

    async def async_added_to_hass(self):
        self.source.listeners.add(self.async_write_ha_state)
        self.async_on_remove(lambda: self.source.listeners.discard(self.async_write_ha_state))

    @property
    def available(self):
        return self.key == "connection" or self.source.connected

    @property
    def native_value(self):
        if self.key == "connection":
            return "online" if self.source.connected else "offline"
        return self.source.values.get(self.key)
