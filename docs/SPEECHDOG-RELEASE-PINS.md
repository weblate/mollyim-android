# SpeechDog release pins

`tooling/speechdog/release-pins.properties` holds the public signing identity of the official SpeechDog companion (`im.collie.speechdog`, published from [0cwa/SpeechDog](https://github.com/0cwa/SpeechDog)): its signer SHA-256 (`signerSha256`) and an optional minimum version code floor (`minimumVersion`, defaulting to `0` when omitted or empty; SpeechDog v1.0.0 starts at version code `24`). Leave `signerSha256` empty to disable companion trust. Populate `signerSha256` (and optionally `minimumVersion`) with the verified release values when preparing a Beta build. Stable builds do not receive these pins.

At runtime, Collie verifies the installed `im.collie.speechdog` signing certificate with `PackageManager.hasSigningCertificate` (while refusing multi-signer APKs) and discovers the transcription service via `im.collie.speechdog.action.TRANSCRIBE`. If an installed copy is signed with a different, non-revoked key, Collie shows a warning and keeps it disabled by default unless the user explicitly approves it per `(packageName, certificateSha256, firstInstallTime)`.

Commit metadata updates before creating the release stamp: release preparation verifies the recorded source against the prepared commit and rejects intervening pin-file edits. For pin-only updates, run `COLLIE_BUILD_EDITION=beta ./gradlew --no-daemon :app:assembleProdWebsiteBeta` locally; the PR path filter does not select the dedicated Beta compile for those changes.

Beta instrumentation builds use only the separately supplied development pins (`speechDogDevSignerSha256` and optional `speechDogDevMinimumVersion`), even when release metadata exists. They do not fall back to release pins. Never put development pins in the release metadata file.
