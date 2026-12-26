#!/usr/bin/env bash
# Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only
set -euo pipefail

: "${VOICE_WORK:?set the fixture directory}" "${SPEECHDOG:?set the SpeechDog checkout}" "${COLLIEGLOT:?set the Collieglot checkout}"
export VOICE_FIXTURE="$(cd "$(dirname "$0")" && pwd)"
export VOICE_AUDIO="$VOICE_WORK/audio"
python3 "$VOICE_FIXTURE/prepare.py"
options=(--max-workers=3 -Pkotlin.compiler.execution.strategy=in-process "$@")
gradle=(./gradlew --no-daemon "${options[@]}")
build_speechdog() (
  cd "$SPEECHDOG"
  if [[ -n ${SPEECHDOG_CARGO_TARGET_DIR:-} ]]; then export CARGO_TARGET_DIR=$SPEECHDOG_CARGO_TARGET_DIR; fi
  "${gradle[@]}" -I "$VOICE_FIXTURE/speechdog.gradle" -PspeechDogAbis=x86_64 \
    -PspeechDogDebugClientSignerSha256="$2" :app:assembleFdroidDebug
  cp app/build/outputs/apk/fdroid/debug/app-fdroid-debug.apk "$VOICE_WORK/$1.apk"
)
build_speechdog denied ""
# All three development builds must use the same local Android debug key.
pin=$(python3 tooling/ci/collieglot_dev_pins.py --apk "$VOICE_WORK/denied.apk" --format json |
  python3 -c 'import json,sys; print(json.load(sys.stdin)["collieglotDevSignerSha256"])')
build_speechdog allowed "$pin"
(
  cd "$COLLIEGLOT"
  if [[ -n ${COLLIEGLOT_RUST_BIN:-} ]]; then export PATH="$COLLIEGLOT_RUST_BIN:$PATH"; fi
  "${gradle[@]}" -I "$VOICE_FIXTURE/collieglot.gradle" -PhardenedProfile=true -PtargetAbi=x86_64 \
    -PcollieglotTranslationClientSignerSha256="$pin" \
    :app:assembleHardenedReleaseLike :app:assembleHardenedReleaseLikeAndroidTest
)
tooling/ci/gradle-local.sh "${options[@]}" \
  -PcollieBetaInstrumentation=true -PcollieglotDevSignerSha256="$pin" -PspeechDogDevSignerSha256="$pin" \
  :app:assembleProdWebsiteBeta :app:assembleProdWebsiteBetaAndroidTest
