#!/usr/bin/env bash
# Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only
# Run only on an empty, offline API 35 emulator. See README.md for the matching builds.
set -euo pipefail

: "${ANDROID_SERIAL:?select an isolated local emulator}" "${VOICE_WORK:?set the fixture directory}" "${COLLIEGLOT:?set the Collieglot checkout}"
[[ $ANDROID_SERIAL =~ ^emulator-[0-9]+$ ]]
adb="${ANDROID_HOME:?}/platform-tools/adb"
device() { "$adb" -s "$ANDROID_SERIAL" "$@"; }
[[ $(device shell getprop ro.kernel.qemu) == 1 && $(device shell getprop ro.build.version.sdk) == 35 ]]
[[ $(device shell getprop ro.product.cpu.abi) == x86_64 ]]
offline() {
  device shell dumpsys connectivity | grep -E '^ *Active default network: none[[:space:]]*$'
}
offline

client=im.collie.app.trailblazer
glot=org.collieglot.translator.dev
dog=im.collie.speechdog
packages=$(device shell pm list packages -u)
grep -Fxq 'package:android' <<< "$packages"
for package in "$client" "$client.test" "$glot" "$glot.test" "$dog"; do
  if grep -Fxq "package:$package" <<< "$packages"; then
    echo "Use a fresh emulator. Existing package: $package" >&2
    exit 1
  fi
done

# Check the actual packages and signatures before allowing any install or replacement.
tools="$ANDROID_HOME/build-tools/${BUILD_TOOLS_VERSION:-35.0.0}"
pin=
verify_apk() {
  [[ $# == 2 && -f $2 ]]
  local package=$1 file=$2 name signer
  name=$("$tools/aapt" dump badging "$file" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
  [[ $name == "$package" ]] || { echo "Unexpected package in $file" >&2; exit 1; }
  signer=$("$tools/apksigner" verify --print-certs "$file" | sed -n 's/^Signer #[0-9]* certificate SHA-256 digest: //p')
  [[ $signer =~ ^[0-9a-f]{64}$ && ( -z $pin || $signer == "$pin" ) ]] || { echo "Debug signer mismatch in $file" >&2; exit 1; }
  pin=$signer
}
verify_apk "$dog" "$VOICE_WORK/allowed.apk"
installed=()
cleanup() {
  local failed=0
  for package in "${installed[@]}"; do
    device uninstall "$package" || failed=1
  done
  if (( failed )); then exit 1; fi
}
trap cleanup EXIT
install() {
  local package=$1 file=$2
  verify_apk "$@"
  device install -t -g "$file"
  installed=("$package" "${installed[@]}")
}
beta=app/build/outputs/apk
provider="$COLLIEGLOT/app/build/outputs/apk"
install "$client" "$beta/prodWebsite/beta/app-prod-website-beta.apk"
install "$client.test" "$beta/androidTest/prodWebsite/beta/app-prod-website-beta-androidTest.apk"
install "$glot" "$provider"/hardened/releaseLike/*x86_64*.apk
install "$glot.test" "$provider"/androidTest/hardened/releaseLike/*.apk
install "$dog" "$VOICE_WORK/denied.apk"

run_test() {
  local runner=$1 method=$2
  shift 2
  offline
  local output
  output=$(device shell am instrument -w -r -e class "$method" "$@" "$runner" | tr -d '\r')
  printf '%s\n' "$output"
  grep -Eq '^OK \(1 test\)' <<< "$output"
  grep -Eq '^INSTRUMENTATION_STATUS_CODE: 0$' <<< "$output"
  offline
}
run_test "$glot.test/androidx.test.runner.AndroidJUnitRunner" dev.davidv.translator.privacy.ChatFixture#install
collie_test() {
  run_test "$client.test/org.thoughtcrime.securesms.testing.SignalTestRunner" \
    "org.thoughtcrime.securesms.conversation.transcription.$1" \
    -e speechDogFixtureTest true -e offlineVoiceFixture "${2:-true}" -e speechDogScreenshots "${VOICE_CAPTURE:-false}"
}

# Install the identical model before both runs. Only the broker's debug caller pin changes.
device shell run-as "$dog" mkdir -p no_backup/models
device shell -T "run-as $dog sh -c 'cat > no_backup/models/whisper-tiny-Q8_0.gguf'" < "$VOICE_WORK/whisper-tiny-Q8_0.gguf"
device shell run-as "$dog" sha256sum no_backup/models/whisper-tiny-Q8_0.gguf |
  grep '^325b9c7997cd1eff81ef709d55766565e71be696130cc3a3d444713798706834 '
collie_test SpeechDogDeviceTest#rejectedCallerCannotTransferAudio denied
device install -t -r -g "$VOICE_WORK/allowed.apk"
device shell mkdir -p "/sdcard/Android/data/$client/files"
device push "$VOICE_WORK/incoming.aac" "$VOICE_WORK/speech.aac" "/sdcard/Android/data/$client/files/"
collie_test SpeechDogDeviceTest#cancellationAndBrokerDeathRevokeStreamsBeforeFreshRecognition
collie_test SpeechDogDeviceTest#vaultLockRevokesAnActiveTransfer
collie_test InlineVoiceConversationDeviceTest#offlineVoiceNoteAndDictatedReply
if [[ ${VOICE_CAPTURE:-false} == true ]]; then
  device pull "/sdcard/Android/data/$client/files/speechdog-screenshots" "$VOICE_WORK/"
fi
