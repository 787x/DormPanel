#!/bin/bash
# Use disposable devices only. Never install over a developer's simulator.
set -euo pipefail
app=DerivedData/Build/Products/Debug-iphonesimulator/DormPanel.app
bundle=com.dormpanel.timetable
mkdir -p Screenshots
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
xcrun swiftc Tests/CheckDemoFrame.swift -o "$work/check-frame"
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
    [[ "$pid" =~ ^[1-9][0-9]*$ ]]
  }
  screenshot() {
    local mode=$1 label=$2 frame="$work/frame.png"
    # A booted simulator can take tens of seconds to render a new scene.
    # Never publish an old appearance or a blank launch screen as evidence.
    for attempt in {1..30}; do
      sleep 4
      kill -0 "$pid"
      rm -f "$frame"
      if xcrun simctl io "$id" screenshot "$frame" && "$work/check-frame" "$mode" "$frame"; then
        if [[ "$label" == large ]] && cmp -s "$frame" "Screenshots/$model-dark.png"; then
          continue
        fi
        mv "$frame" "Screenshots/$model-$label.png"
        return 0
      fi
      echo "Waiting for $model $label ($attempt/30)"
    done
    echo "Simulator did not render the $label demo for $model" >&2
    return 1
  }
  launch
  for mode in light dark; do
    xcrun simctl ui "$id" appearance "$mode"
    screenshot "$mode" "$mode"
  done
  xcrun simctl ui "$id" content_size accessibility-large
  launch
  screenshot dark large
)
capture iPhone
capture iPad
