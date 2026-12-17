#!/usr/bin/env bash
# Only for disposable Android emulators running the hosted UI jobs.
set -euo pipefail

focus_log=$1
adb=(adb)
if [[ -n ${2:-} ]]; then
  adb+=(-s "$2")
fi

date -u +%FT%TZ > "$focus_log"
timeout 5s "${adb[@]}" shell dumpsys window |
  awk '/mCurrentFocus=|mFocusedApp=|mShowingLockscreen=/' >> "$focus_log"
# A focused ANR dialog from either Google app takes window focus away from every test that follows.
for package in com.google.android.apps.nexuslauncher com.google.android.googlesdksetup; do
  if grep 'mCurrentFocus=' "$focus_log" | grep -F "Application Not Responding: $package}" >/dev/null; then
    printf 'Clearing the focused ANR of %s\n' "$package" >> "$focus_log"
    timeout 10s "${adb[@]}" shell am force-stop "$package"
  fi
done
