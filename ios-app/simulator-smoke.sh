#!/bin/bash
# Use disposable devices only. Never install over a developer's simulator.
set -euo pipefail
app=DerivedData/Build/Products/Debug-iphonesimulator/DormPanel.app
bundle=com.dormpanel.timetable
mkdir -p Screenshots
runtime=$(xcrun simctl list runtimes -j | python3 -c '
import json,sys
ios=[r for r in json.load(sys.stdin)["runtimes"] if ".iOS-" in r["identifier"] and r["isAvailable"]]
print(max(ios,key=lambda r:tuple(map(int,r["version"].split("."))))["identifier"])')
capture() (
  model=$1
  id=$(xcrun simctl create "DormPanel Demo" "$model" "$runtime")
  trap 'xcrun simctl delete "$id"' EXIT
  xcrun simctl boot "$id"
  xcrun simctl bootstatus "$id" -b
  xcrun simctl install "$id" "$app"
  launch() {
    result=$(xcrun simctl launch --terminate-running-process "$id" "$bundle" -DormPanelDemo -AppleLanguages '(zh-Hans)' -AppleLocale zh_CN)
    pid=${result##* }
    sleep 5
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
capture 'com.apple.CoreSimulator.SimDeviceType.iPhone-16'
capture 'com.apple.CoreSimulator.SimDeviceType.iPad-Pro-13-inch-M4'
