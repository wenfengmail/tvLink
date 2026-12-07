#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
# Uses the caller's JDK/SDK; no handoff or host-specific environment script.
./gradlew --no-daemon :shared-protocol:test :phone:testDebugUnitTest :tv-receiver:testDebugUnitTest :test-source:testDebugUnitTest :phone:assembleDebug :tv-receiver:assembleDebug :test-source:assembleDebug "$@"
