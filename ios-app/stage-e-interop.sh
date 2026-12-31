#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
IOS_INTEROP_DIR=$(mktemp -d)
export IOS_INTEROP_DIR
node Bridge/stage-e-dav.mjs &
server=$!
trap 'kill "$server" 2>/dev/null || true; rm -rf "$IOS_INTEROP_DIR"' EXIT
for _ in {1..100}; do
  if [[ -s "$IOS_INTEROP_DIR/port" ]]; then break; fi
  sleep 0.1
done
test -s "$IOS_INTEROP_DIR/port"
node Bridge/stage-e-interop.mjs seed
if [[ "${1:-}" == "--local" ]]; then
  node Bridge/stage-e-interop.mjs local
else
  (cd .. && bash gradlew :schedule-core:testDebugUnitTest --tests '*SyncV3EngineTest.iosStageEExchange' --rerun-tasks)
  node Bridge/stage-e-interop.mjs verify
fi
