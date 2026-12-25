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
  run_tests phone-app com.dormpanel.phone.PhoneV3UiTest
fi
if [[ $PANEL == true ]]; then
  adb shell wm size 1280x800
  adb shell wm density 160
  adb shell settings put system system_locales zh-CN
  run_tests app com.dormpanel.app.CoreDashboardTest
fi
exit "$result"
