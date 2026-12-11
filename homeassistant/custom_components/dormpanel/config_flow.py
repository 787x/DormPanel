import json
from aiohttp import ClientError
from homeassistant import config_entries
from homeassistant.core import callback
import voluptuous as vol

from .agent_source import pair
from .const import DOMAIN


class DormPanelConfigFlow(config_entries.ConfigFlow, domain=DOMAIN):
    VERSION = 1

    @staticmethod
    @callback
    def async_get_options_flow(config_entry):
        return DormPanelOptions()

    async def async_step_user(self, user_input=None):
        await self.async_set_unique_id(DOMAIN)
        self._abort_if_unique_id_configured()
        if user_input is not None:
            return self.async_create_entry(title="DormPanel", data={})
        return self.async_show_form(step_id="user")


class DormPanelOptions(config_entries.OptionsFlow):
    async def async_step_init(self, user_input=None):
        options = dict(self.config_entry.options)
        sources = list(options.get("agent_sources", ()))
        errors = {}
        if user_input is not None:
            try:
                removed = user_input.get("remove")
                if removed:
                    sources = [source for source in sources if source["hostId"] != removed]
                text = user_input.get("pairing", "").strip()
                if text:
                    if len(text) > 4096 or len(sources) >= 8:
                        raise ValueError("Source budget exceeded")
                    config = json.loads(text)
                    if not isinstance(config, dict) or any(s["hostId"] == config["hostId"] for s in sources):
                        raise ValueError("Duplicate Bridge")
                    config["certificate"] = user_input["certificate"]
                    sources.append(await pair(self.hass, config))
                options["agent_sources"] = sources
                return self.async_create_entry(title="", data=options)
            except (ClientError, TimeoutError, OSError, ValueError, TypeError, KeyError):
                errors["base"] = "agent_pair_failed"
        fields = {vol.Optional("pairing"): str, vol.Optional("certificate"): str}
        if sources:
            fields[vol.Optional("remove")] = vol.In([source["hostId"] for source in sources])
        return self.async_show_form(step_id="init", data_schema=vol.Schema(fields), errors=errors)
