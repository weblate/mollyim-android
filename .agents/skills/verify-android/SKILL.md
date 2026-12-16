---
name: verify-android
description: Run local verification checks for 0cwa/collieim-android (preflight, fast-lint, targeted JVM/property tests, API 35 emulator UI smoke & screenshots, upgrade test, and monkey explorer).
---

# Verify `collieim-android`

## Prerequisites
- **JDK 21** (Gradle requires JDK 21; set `JAVA_HOME` explicitly when the default shell has JDK 17) and `ANDROID_HOME` pointing to the Android SDK.
- Use `agent-heavy -- env JAVA_HOME=... ANDROID_HOME=... ./gradlew --no-daemon ...` for heavy Gradle builds/tests.

## Fast inner loop (seconds to minutes)
```sh
python3 tooling/ci/preflight.py
./gradlew --no-daemon :fast-lint:test :fast-lint:fastLint
./gradlew --no-daemon :app:testProdWebsiteDebugUnitTest --tests 'org.thoughtcrime.securesms.<ClassName>'
```

## Seeded property tests
```sh
# Deterministic PR cases (300) or reproduce a nightly seed:
COLLIE_PROPERTY_SEED=<seed> ./gradlew --no-daemon :app:testProdWebsiteDebugUnitTest --tests '*PropertyTest'
```

## Real-surface verification on API 35 emulator
- Install the app APK and `androidTest` APK from the **same build**; a run that collected 0 tests is a failure.
- For UI/screen/theme changes, capture API 35 screenshots (turn Screen Security / `FLAG_SECURE` off for capture and restore it afterward) and link them in the PR description (never commit screenshots or logs).
- Curated smoke suites:
```sh
python3 tooling/ci/run_ui_smoke.py --edition stable
python3 tooling/ci/run_ui_smoke.py --edition beta
```
- Real APK upgrade & passphrase verification:
```sh
python3 tooling/upgrade-test/run.py --old <published.apk> --new <candidate.apk> --test <androidTest.apk>
```
- Seeded runtime exploration:
```sh
python3 tooling/explore/monkey.py --app <debug.apk> --test <androidTest.apk> --minutes 10 --seed 314 --output-dir build/explore
```

## Repro-first and incident-to-check discipline
- Make a bug fail in a focused unit, property, or instrumentation test before patching production code.
- Before closing a bug fix, check whether a `fast-lint` rule, `Property.kt` suite, or regression test prevents the entire class of bug.
- Update this skill in the same PR whenever Gradle flags, test entry points, or emulator scripts change.
