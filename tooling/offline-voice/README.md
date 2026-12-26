# Offline voice replies on Android 15

Run from the Collie Android checkout with a disposable, English-language API 35 x86_64 emulator. Use an empty image with no accounts, Collie apps or other test owners. The runner checks the serial, API, package inventory and absence of a default network. It installs local development builds and removes them on exit. Never use a phone or a release APK.

Use [SpeechDog](https://github.com/0cwa/SpeechDog/tree/6a2c4b1ea130231271566bfcf128105fd03d0a9b) and [Collieglot](https://github.com/0cwa/Collieglot/tree/6d56bfd068d9f53409ab440e539f1edb0e3fa77d) checkouts with their Android and native build prerequisites, JDK 21, the Android SDK, FFmpeg, curl, Bash and Python 3.10+. Use the same Android debug key for all builds. Collieglot checks for Rust and Cargo 1.88.0 and cargo-ndk 4.1.2 on PATH, with an unmodified Cargo environment. If SpeechDog uses another Rust version, set COLLIEGLOT_RUST_BIN to the 1.88.0 bin directory. The wrapper prepends that directory to PATH only for Collieglot. Set SPEECHDOG_CARGO_TARGET_DIR to reuse an existing SpeechDog build cache. Give the fixture an empty working directory outside the checkouts.

```bash
export SPEECHDOG=/path/to/SpeechDog COLLIEGLOT=/path/to/Collieglot
export VOICE_WORK=/path/to/fixture-work
export ANDROID_HOME=/path/to/Android/Sdk
tooling/offline-voice/build.sh
```

With cached Gradle dependencies, pass `--offline` to build.sh. This only affects Gradle. Preparation verifies Whisper Tiny Q8_0 and the English to Spanish assets by SHA-256, downloading only missing files. The Spanish to English model comes from Collieglot's test assets. The incoming ADTS recording comes from [Google FLEURS](https://huggingface.co/datasets/google/fleurs) (CC BY 4.0, es_419 test sample 1764, converted from SpeechDog's bundled WAV). SpeechDog's public speech sample supplies the reply and the fresh recognition check.

Two test-only SpeechDog builds use the expected package name. The first has no debug caller pin. The second accepts the local debug certificate. Only their debug variant gets the prerecorded microphone input. Collie’s Beta instrumentation build verifies the companion pins, and Collieglot’s hardened development build checks the calling package, signer and user grant. This fixture does not establish release compatibility.

Boot the isolated emulator, unlock it, enable airplane mode and turn Wi-Fi off. Use the actual serial from the device panel. Close any UI inspection session you opened on the emulator first. Android permits only one active UI automation service. The instrumentation temporarily selects the SpeechDog keyboard and restores the previous one. It deliberately stops the test broker during a transfer.

```bash
export ANDROID_SERIAL=emulator-5554
tooling/offline-voice/run.sh
```

For screenshots of the public samples, set `VOICE_CAPTURE=true` before the run. The test temporarily disables Screen Security for its fixture conversations and restores the setting in cleanup. Images go to `$VOICE_WORK/speechdog-screenshots/`.

The runner requires an executed, passing test for each step. The denial check reads back every byte of a pipe after the broker rejects the caller. The positive checks cover cancellation, provider death and restart, lock, a received note with its inline translation, and dictation through the keyboard into an editable, unsent translated reply. The test data stays on the emulator during execution.
