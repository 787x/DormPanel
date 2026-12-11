"""Opt-in HA Core automation smoke against a running observe-only Bridge fixture."""

import asyncio
import json
from pathlib import Path
import shutil
import socket
import sys
import tempfile

from homeassistant.bootstrap import async_setup_hass
from homeassistant.config_entries import SOURCE_USER
from homeassistant.helpers import entity_registry
from homeassistant.runner import RuntimeConfig


async def verify(scratch, material):
    hass = await async_setup_hass(RuntimeConfig(config_dir=scratch))
    assert hass is not None
    try:
        await hass.async_start()
        flow = await hass.config_entries.flow.async_init("dormpanel", context={"source": SOURCE_USER})
        result = await hass.config_entries.flow.async_configure(flow["flow_id"], {})
        entry = result["result"]
        assert entry.state.value == "loaded"

        options = await hass.config_entries.options.async_init(entry.entry_id)
        config = {key: value for key, value in material.items() if key != "certificate"}
        result = await hass.config_entries.options.async_configure(options["flow_id"], {
            "certificate": material["certificate"], "pairing": json.dumps(config),
        })
        assert result["type"] == "create_entry", result.get("errors")

        host = material["hostId"]
        expected = f"agent:{host}:active"
        registry = entity_registry.async_get(hass)
        async with asyncio.timeout(40):
            while True:
                entity = registry.async_get_entity_id("sensor", "dormpanel", expected)
                if (entity and hass.states.get(entity) and
                        hass.states.get(entity).state not in ("unknown", "unavailable") and
                        hass.states.is_state("input_boolean.dp_agent_fixture", "on")):
                    break
                await asyncio.sleep(.1)
        assert len(hass.config_entries.async_entries("dormpanel")) == 1
        assert await hass.config_entries.async_unload(entry.entry_id)
        assert hass.states.get(entity) is None or hass.states.is_state(entity, "unavailable")
        print("PASS HA Core: Options Flow, stable source entity, TLS connection, Bridge alert triggered automation and unload")
    finally:
        await hass.async_stop()


if __name__ == "__main__":
    source = Path(__file__).resolve().parents[1] / "custom_components" / "dormpanel"
    material = json.loads(Path(sys.argv[1]).read_text())
    with tempfile.TemporaryDirectory(prefix="dormpanel-ha-agent-") as directory:
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
        root = Path(directory)
        shutil.copytree(source, root / "custom_components" / "dormpanel", ignore=shutil.ignore_patterns("__pycache__"))
        root.joinpath("configuration.yaml").write_text(
            f"frontend:\nhttp:\n  server_host: 127.0.0.1\n  server_port: {port}\n"
            "input_boolean:\n  dp_agent_fixture:\n    initial: false\n"
            "automation:\n  - alias: DormPanel fixture alert\n"
            "    triggers:\n      - trigger: event\n        event_type: dormpanel_agent_alert\n"
            f"        event_data:\n          host_id: {json.dumps(material['hostId'])}\n"
            "    actions:\n      - action: input_boolean.turn_on\n"
            "        target:\n          entity_id: input_boolean.dp_agent_fixture\n"
        )
        asyncio.run(verify(directory, material))
