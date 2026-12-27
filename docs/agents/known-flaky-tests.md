# Known flaky tests

Read this before you diagnose a CI failure in code your change does not touch. If the failure is listed here, rerun the check once and move on. If it is new, add it here.

## How CI handles flakes

- **Unit test shards:** when a shard fails, `tooling/ci/retry_failed_unit_tests.py` reruns the failed classes once, each on its own. A class that passes on that rerun no longer fails the shard. It shows up as a "Flaky test" warning, in the job summary, and in `build/ci/flaky-tests.json` in the shard's results artifact. Failures in more than three classes, and failures with no failed class (a compile error, a crashed test JVM), are not rerun.
- **Emulator jobs** (Stable UI smoke, TrailBlazer Beta UI smoke, UnifiedPush linked-device UI): `tooling/ci/classify_device_failure.py` allows one retry on a fresh emulator when the emulator never started the test script, when at least three classes and at least half of all classes failed at once, or when Stable or Beta UI smoke matches the video-palette failure below. The first attempt's evidence is kept as `<evidence dir>-attempt-1`. The entire suite must pass on the fresh emulator.

A warning or a retry is not a pass to ignore. Add the test below and open an issue with the `flaky-test` label.

## Current list

| Test | Symptom | Cause | Status |
|---|---|---|---|
| `BarkupRestoreAndPruneTest` "BarkupNetworkPolicy transition mid-download aborts transfer cleanly" | "Socket is closed" vs "Socket closed" wording assertion fails | The test's TLS used the JVM's default provider, which depends on whether an earlier test in the same JVM installed Conscrypt | Fixed in #533: TLS runs on a private Conscrypt instance, and the test checks the abort outcome instead of the error text |
| `EncryptedArchiveRoundTripTest.aBackupPastTheMinimumSizeGetsRandomPaddingAndStillValidates` (device test) | "padding was not randomized" | libsignal draws the padding size, so a few writes can land on the same size by chance | Fixed in #534: keeps writing until two sizes differ, at most 8 times |
| `VoiceNoteRecordingPauseInstrumentationTest` (device test) | "Mic gesture ... should lock recording" with `recording=false` | The test pressed the microphone while the chat list was still closing, so the press never reached it | Fixed: waits until the chat list is gone |
| Hosted emulator, any device test | `could not connect to TCP port 5554`, boot timeout, or most classes failing at once | GitHub-hosted emulator, not the change | Retried once automatically |
| `MediaThemeRuntimeTest` video-palette test (device test) | Only the video method fails. All six RGB samples are black. PixelCopy succeeds but returns six zeros on the same valid surface that reported a first frame. During this class, the host logs at least three paired `Failed to find ColorBuffer: 0` and `Failed to bind to texture: invalid color buffer.` errors. | Suspected hosted-emulator graphics fault, seen on [#557](https://github.com/0cwa/collieim-android/actions/runs/50484478468/job/155792026720) and [#628](https://github.com/0cwa/collieim-android/actions/runs/51321567026/job/158596841993) | Retry the full suite once on a fresh emulator. Keep both attempts. Playback, hidden controls and palette assertion failures remain failures even with host errors. |

## Writing tests that do not flake

- **Check outcomes, not wording you do not own.** Messages from the JDK, TLS providers, OkHttp or Android change with versions and providers. Assert on exception types, on Collie's own error values, and on what happened (files removed, state rolled back).
- **Do not depend on JVM-wide state.** CI runs up to 64 test classes in one JVM (`forkEvery = 64` in `app/build.gradle.kts`), and which classes share a JVM changes whenever tests are added. Security providers, `SignalDatabase.instance`, `SignalStore`, `AppDependencies` and other singletons can leak between classes. Set what your test needs explicitly (for example, pass a private `Conscrypt.newProvider()` to `SSLContext.getInstance("TLS", provider)`; do not pin the JDK's `SunJSSE`, which fails to start once Robolectric tests that boot the app have installed Conscrypt), and restore anything you change in `@After`.
- **Control randomness.** Pass a seeded `Random` where the code allows it. Where the randomness lives outside Collie, such as in libsignal, assert on a range or retry the draw a bounded number of times.
- **Wait on signals, not time.** Use latches, futures or awaited conditions with a generous timeout instead of `Thread.sleep`.
- **Prefer fakes to real sockets.** A real TLS server on loopback in a unit test adds timing and provider differences. Use one only when the network behaviour itself is under test.
