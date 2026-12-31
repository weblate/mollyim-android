---
name: verify-android
description: Run local verification checks for 0cwa/collieim-android (preflight, fast-lint, targeted JVM/property tests, API 35 emulator UI smoke & screenshots, upgrade test, and monkey explorer).
---

# Verify `collieim-android`

## Prerequisites
- **JDK 21** and `ANDROID_HOME` are required by Gradle; `:app:compileProdWebsiteDebugKotlin` can OOM on the default `2.6 GiB` heap.
- Prefer `tooling/ci/gradle-local.sh` inside `agent-heavy --mem 8G -- ...`: it auto-detects JDK 21 and `ANDROID_HOME`, passes `--no-daemon`, and defaults to `-Dorg.gradle.jvmargs='-Xmx5g -XX:MaxMetaspaceSize=1g'` (override via `COLLIE_GRADLE_JVMARGS`).
- Use `tooling/ci/gradle-local.sh --print-env` to verify resolved `JAVA_HOME` and `ANDROID_HOME`.

## Fast inner loop (seconds to minutes)
```sh
python3 tooling/ci/preflight.py
agent-heavy --mem 8G -- tooling/ci/gradle-local.sh :fast-lint:test :fast-lint:fastLint
agent-heavy --mem 8G -- tooling/ci/gradle-local.sh :app:testProdWebsiteDebugUnitTest --tests 'org.thoughtcrime.securesms.<ClassName>'
```

## Seeded property tests
```sh
# Deterministic PR cases (300) or reproduce a nightly seed:
COLLIE_PROPERTY_SEED=<seed> agent-heavy --mem 8G -- tooling/ci/gradle-local.sh :app:testProdWebsiteDebugUnitTest --tests '*PropertyTest'
```

## Real-surface verification on API 35 emulator
- Reuse an existing local API 35 AVD via `device_list` + `device_open` instead of creating new one-off AVDs:
  - **General UI smoke / screenshots:** reuse an existing idle API 35 AVD from `device_list` (for example `CollieIsolatedThumbnail_API35` or `ColliePassphrase_API35`).
  - **TrailBlazer ↔ Collieglot translation tests:** reuse `TrailBlazerTranslation_API35`.
- Install the app APK and `androidTest` APK from the **same build**; a run that collected 0 tests is a failure.
- For UI/screen/theme changes, capture API 35 screenshots (turn Screen Security / `FLAG_SECURE` off for capture and restore it afterward) and link them in the PR description (never commit screenshots or logs).
- Collieglot dev builds (auto-computes the lowercase signer SHA-256 pin from a reviewed local APK):
```sh
python3 tooling/ci/collieglot_dev_pins.py --apk /path/to/collieglot-dev.apk
agent-heavy --mem 8G -- python3 tooling/ci/collieglot_dev_pins.py --apk /path/to/collieglot-dev.apk --exec-gradle -- :app:assembleProdWebsiteBeta :app:assembleProdWebsiteBetaAndroidTest
```
- For a real offline voice note and dictated reply, follow [the cross-app fixture](../../../tooling/offline-voice/README.md). Use a dedicated, empty API 35 emulator. The fixture temporarily selects the SpeechDog keyboard, stops the test provider and removes its APKs.
```sh
agent-heavy --mem 10G -- tooling/offline-voice/build.sh
agent-heavy --mem 1G -- tooling/offline-voice/run.sh
```
- Curated smoke suites:
```sh
python3 tooling/ci/run_ui_smoke.py --edition stable
python3 tooling/ci/run_ui_smoke.py --edition beta
```
- The Beta suite includes `RemoteRecoverySettingsScreenshotTest`. With `remoteRecoveryProof=true`, the smoke runner retrieves the repair, unavailable, pending and earlier-pairing screens under `remote-recovery-proof/screenshots/` in its output directory. The tests use synthetic state and perform no recovery actions.
- With `--selector org.thoughtcrime.securesms.main.setup.NotificationPrivacySetupDeviceTest --allow-unlisted-classes --retain-screenshots`, the runner copies setup screenshots from the fresh app sandbox to `<output-dir>/<edition>-notification-privacy/screenshots/`.
- Real APK upgrade & passphrase verification:
```sh
python3 tooling/upgrade-test/run.py --old <published.apk> --new <candidate.apk> --test <androidTest.apk>
```
- Seeded runtime exploration:
```sh
python3 tooling/explore/monkey.py --app <debug.apk> --test <androidTest.apk> --minutes 10 --seed 314 --output-dir build/explore
```

## Fresh Beta restore from Collie Pack
Follow [the isolated restore guide](../../../docs/BARKUP-FRESH-RESTORE.md) for the pinned local services and private output directory. This test clears app data between cases, so the driver creates its own disposable API 35 emulator in a network namespace. Do not target a shared AVD.

```sh
agent-heavy --mem 8G -- tooling/ci/gradle-local.sh -PcollieBetaInstrumentation=true \
  :app:assembleProdWebsiteBeta :app:assembleProdWebsiteBetaAndroidTest
agent-heavy --mem 8G -- python3 tooling/ci/barkup_fresh_restore.py \
  app/build/outputs/apk/prodWebsite/beta/app-prod-website-beta.apk \
  app/build/outputs/apk/androidTest/prodWebsite/beta/app-prod-website-beta-androidTest.apk \
  --pack "$PACK" --sidecars "$SIDECARS" --out "$OUTPUT"
```

Check `summary.txt` for one passing test in each of seven phases, the active restore notification and a clean privacy scan.

## Repro-first and incident-to-check discipline
- Make a bug fail in a focused unit, property, or instrumentation test before patching production code.
- Before closing a bug fix, check whether a `fast-lint` rule, `Property.kt` suite, or regression test prevents the entire class of bug.
- Update this skill in the same PR whenever Gradle flags, test entry points, or emulator scripts change.
