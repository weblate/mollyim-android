# SpeechDog release pins

`tooling/speechdog/release-pins.properties` holds the public identity of the signed companion release: its signer SHA-256, exact signed APK SHA-256, and positive minimum version code. Leave all three values empty to disable companion trust. Populate all three together with the verified release values when preparing a Beta build. Stable builds do not receive these pins.

Commit metadata updates before creating the release stamp: release preparation verifies the recorded source against the prepared commit and rejects intervening pin-file edits. For pin-only updates, run `COLLIE_BUILD_EDITION=beta ./gradlew --no-daemon :app:assembleProdWebsiteBeta` locally; the PR path filter does not select the dedicated Beta compile for those changes.

Beta instrumentation builds use only the separately supplied development pins, even when release metadata exists. They do not fall back to release pins. Never put development pins in the release metadata file.
