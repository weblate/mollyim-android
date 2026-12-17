#!/usr/bin/env bash
# Copyright 2026 Collie contributors
# SPDX-License-Identifier: AGPL-3.0-only
#
# Local Gradle wrapper that ensures JDK 21+, a valid ANDROID_HOME, and enough
# JVM heap for :app Kotlin compilation (avoiding repeated OOMs on the default
# 2.6 GiB heap). Intended for local dev and agent runs (e.g. under agent-heavy).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

java_major_version() {
  local java_bin="$1/bin/java"
  [[ -x "$java_bin" ]] || return 1
  "$java_bin" -version 2>&1 | sed -nE 's/.*version "([0-9]+).*/\1/p' | head -n 1
}

find_jdk21() {
  local candidates=()
  if [[ -n "${JAVA_HOME:-}" ]]; then
    candidates+=("$JAVA_HOME")
  fi
  local glob_dir
  for glob_dir in \
    "$HOME"/.local/opt/jdk-21* \
    /var/home/"$USER"/.local/opt/jdk-21* \
    /usr/lib/jvm/*21* \
    /home/linuxbrew/.linuxbrew/opt/openjdk@21 \
    /home/linuxbrew/.linuxbrew/Cellar/openjdk@21/* \
    "$HOME"/.gradle/jdks/*21*; do
    [[ -d "$glob_dir" ]] && candidates+=("$glob_dir")
  done

  local candidate major
  for candidate in "${candidates[@]}"; do
    major="$(java_major_version "$candidate" || true)"
    if [[ -n "$major" && "$major" -ge 21 ]]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  done
  return 1
}

find_android_sdk() {
  local candidates=()
  [[ -n "${ANDROID_HOME:-}" ]] && candidates+=("$ANDROID_HOME")
  [[ -n "${ANDROID_SDK_ROOT:-}" ]] && candidates+=("$ANDROID_SDK_ROOT")
  if [[ -f "$ROOT/local.properties" ]]; then
    local prop_sdk
    prop_sdk="$(sed -nE 's/^sdk\.dir=(.*)$/\1/p' "$ROOT/local.properties" | head -n 1)"
    [[ -n "$prop_sdk" ]] && candidates+=("$prop_sdk")
  fi
  candidates+=(
    "$HOME/Android/Sdk"
    "/var/home/$USER/Android/Sdk"
    "$HOME/.local/share/android/sdk"
    "$HOME/.var/app/com.t3tools.t3code/data/t3code/android/sdk/current"
  )

  local candidate
  for candidate in "${candidates[@]}"; do
    if [[ -d "$candidate/platforms" || -d "$candidate/platform-tools" ]]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  done
  return 1
}

RESOLVED_JAVA_HOME="$(find_jdk21 || true)"
if [[ -z "$RESOLVED_JAVA_HOME" ]]; then
  echo "error: JDK 21+ not found. Set JAVA_HOME to a JDK 21 installation." >&2
  exit 1
fi

RESOLVED_ANDROID_HOME="$(find_android_sdk || true)"
if [[ -z "$RESOLVED_ANDROID_HOME" ]]; then
  echo "error: Android SDK not found. Set ANDROID_HOME or local.properties sdk.dir." >&2
  exit 1
fi

export JAVA_HOME="$RESOLVED_JAVA_HOME"
export ANDROID_HOME="$RESOLVED_ANDROID_HOME"
export ANDROID_SDK_ROOT="$RESOLVED_ANDROID_HOME"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"

JVMARGS="${COLLIE_GRADLE_JVMARGS:--Xmx5g -XX:MaxMetaspaceSize=1g}"

if [[ "${1:-}" == "--print-env" ]]; then
  printf 'JAVA_HOME=%s\n' "$JAVA_HOME"
  printf 'ANDROID_HOME=%s\n' "$ANDROID_HOME"
  printf 'COLLIE_GRADLE_JVMARGS=%s\n' "$JVMARGS"
  exit 0
fi

HAS_JVMARGS=0
HAS_DAEMON_FLAG=0
for arg in "$@"; do
  case "$arg" in
    -Dorg.gradle.jvmargs=*) HAS_JVMARGS=1 ;;
    --daemon|--no-daemon) HAS_DAEMON_FLAG=1 ;;
  esac
done

CMD=("$ROOT/gradlew")
[[ "$HAS_DAEMON_FLAG" -eq 0 ]] && CMD+=(--no-daemon)
[[ "$HAS_JVMARGS" -eq 0 ]] && CMD+=("-Dorg.gradle.jvmargs=$JVMARGS")
CMD+=("$@")

cd "$ROOT"
exec "${CMD[@]}"
