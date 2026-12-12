"""DormPanel connection status."""

from homeassistant.components.binary_sensor import BinarySensorDeviceClass, BinarySensorEntity
from homeassistant.helpers.device_registry import DeviceInfo

from .const import DOMAIN
from .entity import DormPanelDiagnostic, setup_entities


async def async_setup_entry(hass, entry, async_add_entities):
    setup_entities(hass, entry, async_add_entities, lambda controls, installation_id: [
        DormPanelOnline(controls, installation_id, "connected", "Connection"),
    ])
    async_add_entities(AgentAttention(source, key, label) for source in entry.runtime_data.agent_sources.values()
                       for key, label in (("needs_attention", "AI attention needed"), ("partial", "AI observation partial")))


class DormPanelOnline(DormPanelDiagnostic, BinarySensorEntity):
    _attr_device_class = BinarySensorDeviceClass.CONNECTIVITY

    @property
    def is_on(self):
        return self.controls.public_state(self.installation_id)["online"]


class AgentAttention(BinarySensorEntity):
    _attr_should_poll = False
    _attr_has_entity_name = True

    def __init__(self, source, key, label):
        self.source = source
        self.key = key
        self._attr_name = label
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
        return self.source.connected

    @property
    def is_on(self):
        return self.source.values.get(self.key)
