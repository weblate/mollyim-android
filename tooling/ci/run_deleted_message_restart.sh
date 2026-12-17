#!/usr/bin/env bash
# This test deliberately resets a package and force-stops a process. CI emulators only.
set -euo pipefail

[[ "${GITHUB_ACTIONS:-}" == true ]]
[[ "$(adb get-serialno)" == emulator-* ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 35 ]]

app=im.collie.app.trailblazer
runner=im.collie.app.trailblazer.test/org.thoughtcrime.securesms.testing.SignalTestRunner
class=org.thoughtcrime.securesms.database.DeletedMessageCleanupRestartDeviceTest
state=files/collie-wal-restart-fixture.json
evidence=build/ui-smoke/deleted-message-restart
mkdir -p "$evidence"

adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable
adb shell pm clear "$app" | tr -d '\r' | grep -Fx Success
timeout 210s adb shell am instrument -w -r -e collieWalRestart true -e class "$class#commitWithCleanupPendingAndWaitForForceStop" "$runner" > "$evidence/prepare.log" 2>&1 &
instrumentation=$!
trap 'kill "$instrumentation" 2>/dev/null || true' EXIT

original_pid=''
for (( i=0; i<180; ++i )); do
  if candidate=$(adb shell run-as "$app" cat "$state" 2>/dev/null); then
    original_pid=$(python3 -c 'import json,sys; print(json.load(sys.stdin)["pid"])' <<< "$candidate")
    break
  fi
  kill -0 "$instrumentation" || { cat "$evidence/prepare.log"; exit 1; }
  sleep 1
done
[[ "$original_pid" =~ ^[0-9]+$ ]]
[[ "$(adb shell pidof "$app" | tr -d '\r')" == "$original_pid" ]]
adb shell am force-stop "$app"
wait "$instrumentation" || true
if adb shell pidof "$app" | grep -q '[0-9]'; then
  echo "fixture process survived force-stop" >&2
  exit 1
fi

set +e
timeout 100s adb shell am instrument -w -r -e collieWalRestart true -e class "$class#restartResumesCleanupAndPreservesUntouchedHistory" "$runner" | tee "$evidence/verify.log"
instrument_status=${PIPESTATUS[0]}
set -e
adb logcat -d -s CollieWalRestartTest:I '*:S' > "$evidence/integrity.log"
cat "$evidence/integrity.log"
[[ "$instrument_status" == 0 ]]
tr -d '\r' < "$evidence/verify.log" | grep -Fx 'OK (1 test)'
grep -q 'Preserved 151 messages, attachment bytes and reactions after restart' "$evidence/integrity.log"
