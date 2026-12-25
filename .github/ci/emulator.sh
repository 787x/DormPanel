#!/usr/bin/env bash
set -euo pipefail
trap 'adb logcat -d > emulator.log' EXIT
result=0
run_tests() {
  local variant=X08eTest
  if [[ $1 == schedule-core ]]; then variant=Debug; fi
  bash gradlew ":$1:connected${variant}AndroidTest" -Pdormpanel.testBuildType=x08eTest \
    "-Pandroid.testInstrumentationRunnerArguments.class=$2" || result=1
  local reports="$1/build/reports/androidTests/connected/${variant,}"
  if [[ ! -s "$reports/$2.html" ]]; then
    echo "::error::Missing instrumentation report for $2"
    result=1
  fi
  if [[ -d "$reports" ]]; then
    cp -r "$reports" "instrumentation/$2"
  fi
}
mkdir -p instrumentation
if [[ $ROOM == true ]]; then
  # This Gradle runner only applies the first class in a comma-separated filter.
  for suite in ScheduleDatasetMigrationRoomTest SyncV3RoomAndroidTest AppendOnlyRoomSyncTest; do
    run_tests schedule-core "com.dormpanel.app.schedule.$suite"
  done
fi
if [[ $PHONE == true ]]; then
  adb shell wm size 1080x1920
  adb shell wm density 360
  run_tests phone-app com.dormpanel.phone.PhoneV3UiTest
fi
if [[ $PANEL == true ]]; then
  # The AVD has a portrait natural orientation. MainActivity requests landscape.
  adb shell wm size reset
  adb shell wm size | grep -F "Physical size: 800x1280"
  adb shell wm density 160
  adb shell settings put global policy_control immersive.full=*
  adb shell settings put secure show_ime_with_hard_keyboard 0
  run_tests app com.dormpanel.app.CoreDashboardTest
fi
exit "$result"
