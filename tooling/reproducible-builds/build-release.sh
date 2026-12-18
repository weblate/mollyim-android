#!/usr/bin/env bash
# Builds the unsigned Collie release APK from the checked-out commit. GitHub CI and local
# releases run this same script, so their outputs must match.
#
# Usage: tooling/reproducible-builds/build-release.sh <output-dir>
# Env:   BUILD_MODE=container|host   container (default): the pinned builder image, via docker
#                                    or podman ($CONTAINER). host: this machine's pinned JDK/SDK.
#        COLLIE_BUILD_CACHE=1        host only: also reuse Gradle task outputs. Fine for your own
#                                    release build; never for a build that verifies another.
#        COLLIE_BUILD_HOME           host only: persistent Gradle home (default
#                                    ~/.cache/collie-build/gradle). Dependencies are seeded
#                                    read-only from ~/.gradle/caches, so nothing is re-downloaded.
#        COLLIE_BUILD_EDITION=stable|beta   stable (default), or the TrailBlazer Beta package.
#        COLLIE_REQUIRE_RELEASE_PREP=1      require release preparation; used for direct
#                                    dispatches of main and for local release builds.
set -euo pipefail
export GIT_NO_REPLACE_OBJECTS=1

edition=${COLLIE_BUILD_EDITION:-stable}
case "$edition" in
  stable) task=:app:assembleProdWebsiteRelease; apk_dir=app/build/outputs/apk/prodWebsite/release ;;
  beta)   task=:app:assembleProdWebsiteBeta; apk_dir=app/build/outputs/apk/prodWebsite/beta ;;
  *) echo "build-release: COLLIE_BUILD_EDITION must be stable or beta" >&2; exit 1 ;;
esac

out=$(realpath -m "${1:?usage: build-release.sh <output-dir>}")
root=$(git rev-parse --show-toplevel)
cd "$root"

checkout_status=$(git status --porcelain=v1 --untracked-files=all)
if [ -n "$checkout_status" ]; then
  echo "build-release: release checkout is not clean; commit or move aside changed and untracked files" >&2
  exit 1
fi
commit=$(git rev-parse HEAD)
case "${COLLIE_REQUIRE_RELEASE_PREP:-0}" in
  0|1) require_prepared=${COLLIE_REQUIRE_RELEASE_PREP:-0} ;;
  *) echo "build-release: COLLIE_REQUIRE_RELEASE_PREP must be 0 or 1" >&2; exit 1 ;;
esac
# Derive the Gradle property for every build from this exact checkout and edition.
if prepared=$(python3 tooling/reproducible-builds/verify-release-prep.py --edition "$edition" --build-state); then
  case "$prepared" in
    true|false) ;;
    *) echo "build-release: invalid preparation result" >&2; exit 1 ;;
  esac
else
  # A shallow boundary can hide the recorded source of a valid preparation.
  if [ "$(git rev-parse --is-shallow-repository)" = true ]; then
    echo "build-release: preparation state could not be verified in this shallow checkout; fetch full history" >&2
    exit 1
  fi
  prepared=false
fi
if [ "$require_prepared" = 1 ] && [ "$prepared" != true ]; then
  echo "build-release: required release preparation is not verified" >&2
  exit 1
fi
dockerfile=tooling/reproducible-builds/Dockerfile
mkdir -p "$out"

if [ "${BUILD_MODE:-container}" = host ]; then
  # The build records the Git revision in the APK only if it finds a regular repository.
  [ -d .git ] || { echo "build-release: host builds need a regular clone, not a git worktree (.git must be a directory)" >&2; exit 1; }
  arg() { sed -n "s/^ARG $1=\"\(.*\)\"/\1/p" "$dockerfile"; }
  ndk=$(arg NDK_VERSION); tools=$(arg BUILD_TOOLS_VERSION); platform=$(arg COMPILE_SDK)
  jdk=$HOME/.local/opt/jdk-$(sed -n 's/^java temurin-//p' .tool-versions)
  sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
  for need in "$jdk/bin/java" "$sdk/ndk/$ndk" "$sdk/build-tools/$tools" "$sdk/platforms/$platform"; do
    [ -e "$need" ] || { echo "build-release: missing $need (pinned by Dockerfile/.tool-versions)" >&2; exit 1; }
  done
  home=${COLLIE_BUILD_HOME:-$HOME/.cache/collie-build/gradle}
  mkdir -p "$home"
  cp tooling/gradle.properties.docker "$home/gradle.properties"   # same flags the image uses
  [ -e "$home/wrapper" ] || ln -s "$HOME/.gradle/wrapper" "$home/wrapper"
  cache_flag=--no-build-cache; [ "${COLLIE_BUILD_CACHE:-0}" = 1 ] && cache_flag=--build-cache
  env JAVA_HOME="$jdk" ANDROID_HOME="$sdk" ANDROID_SDK_ROOT="$sdk" ANDROID_NDK_HOME="$sdk/ndk/$ndk" \
      GRADLE_USER_HOME="$home" GRADLE_RO_DEP_CACHE="$HOME/.gradle/caches" \
      ./gradlew --no-daemon "$cache_flag" "-PcollieReleasePrepared=$prepared" "$task"
  cp "$apk_dir"/*.apk "$out/"
else
  engine=${CONTAINER:-docker}
  image="collie-builder:${commit:0:12}"
  ignore=()
  [ "$engine" = podman ] && ignore=(--ignorefile tooling/reproducible-builds/Dockerfile.dockerignore)
  "$engine" build "${ignore[@]}" -f "$dockerfile" --target builder -t "$image" .
  "$engine" run --rm -e GIT_NO_REPLACE_OBJECTS=1 -v "$out:/out" --entrypoint sh "$image" -c '
    set -eu
    ./gradlew --no-daemon --no-build-cache "-PcollieReleasePrepared=$3" "$1"
    cp "$2"/*.apk /out/
  ' sh "$task" "$apk_dir" "$prepared"
fi
echo "commit $commit"
sha256sum "$out"/*.apk
