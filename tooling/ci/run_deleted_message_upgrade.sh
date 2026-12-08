#!/usr/bin/env bash
# Real APK replacement and on-disk database upgrade on a fresh isolated CI emulator.
set -euo pipefail

[[ "${GITHUB_ACTIONS:-}" == true ]]
[[ "$(adb get-serialno)" == emulator-* ]]
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
[[ "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" == 35 ]]

old_app=${1:?baseline app APK}
old_test=${2:?baseline instrumentation APK}
new_app=${3:?candidate app APK}
new_test=${4:?candidate instrumentation APK}
app=im.collie.app.trailblazer
test_package=im.collie.app.trailblazer.test
runner="$test_package/org.thoughtcrime.securesms.testing.SignalTestRunner"
class=org.thoughtcrime.securesms.database.DeletedMessageCleanupUpgradeDeviceTest
evidence=build/deleted-message-upgrade
mkdir -p "$evidence"

analyzer="$ANDROID_HOME/cmdline-tools/latest/bin/apkanalyzer"
signer=$(find "$ANDROID_HOME/build-tools" -type f -name apksigner | sort -V | tail -n 1)
[[ -x "$signer" ]]
preflight() {
  local file=$1 expected=$2
  [[ "$("$analyzer" manifest application-id "$file")" == "$expected" ]]
  "$signer" verify --print-certs "$file" | awk '/certificate SHA-256 digest:/ { print $NF }'
}
baseline_signer=$(preflight "$old_app" "$app")
[[ "$baseline_signer" =~ ^[0-9a-f]{64}$ ]]
[[ "$(preflight "$old_test" "$test_package")" == "$baseline_signer" ]]
[[ "$(preflight "$new_app" "$app")" == "$baseline_signer" ]]
[[ "$(preflight "$new_test" "$test_package")" == "$baseline_signer" ]]
old_version=$("$analyzer" manifest version-code "$old_app")
new_version=$("$analyzer" manifest version-code "$new_app")
(( new_version >= old_version ))
printf 'baselineCode=%s\ncandidateCode=%s\nfixtureSigner=%s\n' "$old_version" "$new_version" "$baseline_signer" > "$evidence/identity.txt"
sha256sum "$old_app" "$old_test" "$new_app" "$new_test" > "$evidence/apk-sha256.txt"

# Offline synthetic account. Do not clear application data between the two launches.
adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell svc data disable
if adb shell pm path "$app" | grep -q '^package:'; then
  echo "Upgrade fixture requires a fresh emulator without existing Collie data" >&2
  exit 1
fi

run_method() {
  local method=$1 log=$2
  timeout 150s adb shell am instrument -w -r -e collieWalUpgrade true -e class "$class#$method" "$runner" | tee "$log"
  tr -d '\r' < "$log" | grep -Fx 'OK (1 test)'
}
adb install "$old_app"
adb install -t "$old_test"
run_method seedPublishedBeta335 "$evidence/baseline-seed.log"
adb shell am force-stop "$app"
adb install -r "$new_app"
adb install -r -t "$new_test"
run_method verifyUpgradePreservedPopulatedDatabase "$evidence/candidate-reopen.log"
adb logcat -d -s CollieWalUpgradeTest:I '*:S' > "$evidence/integrity.log"
cat "$evidence/integrity.log"
grep -q '335-to-333+3 preserved 82 messages, attachment bytes, reactions and search' "$evidence/integrity.log"
