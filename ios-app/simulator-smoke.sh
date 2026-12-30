#!/bin/bash
# Use disposable devices only. Never install over a developer's simulator.
set -euo pipefail
app=DerivedData/Build/Products/Debug-iphonesimulator/DormPanel.app
bundle=com.dormpanel.timetable
mkdir -p Screenshots
# Use a device/runtime pair known to this Xcode installation. Model identifiers
# (especially iPad variants) differ across SDKs. Never boot a user's device.
select_pair() {
  xcrun simctl list devices available -j | python3 -c '
import json, sys
family = sys.argv[1]
pairs = []
for runtime, devices in json.load(sys.stdin)["devices"].items():
    if ".iOS-" not in runtime:
        continue
    version = tuple(map(int, runtime.split(".iOS-")[-1].split("-")))
    for device in devices:
        model = device.get("deviceTypeIdentifier", "")
        if version >= (18,) and model.startswith("com.apple.CoreSimulator.SimDeviceType." + family + "-"):
            preferred = "13-inch" in model if family == "iPad" else model.endswith("iPhone-16")
            pairs.append((version, preferred, model, runtime))
if not pairs:
    sys.exit(f"No available {family} simulator with iOS 18 or newer")
print(*max(pairs)[2:])' "$1"
}
capture() (
  family=$1
  pair=$(select_pair "$family")
  read -r model runtime <<< "$pair"
  echo "Testing $model on $runtime"
  id=$(xcrun simctl create "DormPanel Demo" "$model" "$runtime")
  trap 'xcrun simctl delete "$id"' EXIT
  xcrun simctl boot "$id"
  xcrun simctl bootstatus "$id" -b
  xcrun simctl install "$id" "$app"
  launch() {
    result=$(xcrun simctl launch --terminate-running-process "$id" "$bundle" -DormPanelDemo -AppleLanguages '(zh-Hans)' -AppleLocale zh_CN)
    pid=${result##* }
    sleep 12
    kill -0 "$pid"
  }
  launch
  for mode in light dark; do
    xcrun simctl ui "$id" appearance "$mode"
    sleep 2
    xcrun simctl io "$id" screenshot "Screenshots/$model-$mode.png"
  done
  xcrun simctl ui "$id" content_size accessibility-large
  launch
  xcrun simctl io "$id" screenshot "Screenshots/$model-large.png"
)
capture iPhone
capture iPad
