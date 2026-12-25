#!/usr/bin/env bash
set -euo pipefail
trap 'adb logcat -d > emulator.log' EXIT
result=0
run_tests() {
  local variant=X08eTest
  if [[ $1 == schedule-core ]]; then variant=Debug; fi
  bash gradlew ":$1:connected${variant}AndroidTest" -Pdormpanel.testBuildType=x08eTest \
    "-Pandroid.testInstrumentationRunnerArguments.class=$2" || result=1
}
if [[ $ROOM == true ]]; then
  run_tests schedule-core com.dormpanel.app.schedule.ScheduleDatasetMigrationRoomTest,com.dormpanel.app.schedule.SyncV3RoomAndroidTest,com.dormpanel.app.schedule.AppendOnlyRoomSyncTest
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
