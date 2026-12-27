# Restore from computer on a clean Beta installation

Run [the Linux driver](../tooling/ci/barkup_fresh_restore.py) on a machine with KVM, unprivileged user namespaces, Python 3.11+, iproute2 and a local Android SDK. Install the Android 35 Google APIs x86_64 image, emulator, platform tools and command-line tools. Use a disposable, private output directory under your home outside the checkout. The runner hides `/tmp`, `/run`, `/dev/shm` and `/dev/bus/usb`, so keep all inputs and outputs outside those paths. The driver creates a fresh virtual device and a separate ADB server in a network namespace with no external route. It needs no phone, account, tunnel or live service.

Build the app and instrumentation APKs together. Supply the desktop Collie Pack executable with Barkup support and the directory containing the matching service binaries. The driver checks the local binary hashes in `SIDECARS` before starting Pack. These identify a particular test build. For a different build, independently verify its source revisions and replace the fixture hashes together. No deployment configuration changes are required.

```sh
./gradlew --no-daemon -PcollieBetaInstrumentation=true \
  :app:assembleProdWebsiteBeta :app:assembleProdWebsiteBetaAndroidTest
python3 tooling/ci/barkup_fresh_restore.py \
  app/build/outputs/apk/prodWebsite/beta/app-prod-website-beta.apk \
  app/build/outputs/apk/androidTest/prodWebsite/beta/app-prod-website-beta-androidTest.apk \
  --pack "$PACK" --sidecars "$SIDECARS" --out "$OUTPUT"
```

Set `ANDROID_HOME` and `JAVA_HOME` or pass `--sdk` and `--java`. Use `--pack-libs` for a GNOME runtime library directory when the host lacks Pack dependencies and `--openssl` for a separate OpenSSL library directory.

## What the test exercises

The first instrumentation process creates a synthetic account, a unique message and a random attachment. The app pairs, exports a V2 archive and uploads the snapshot to local Barkup. Pack issues fresh phone offers. The driver clears the app between cases and supplies only the offer and synthetic test inputs. Each case must run exactly one test. Ordinary instrumentation runs skip these methods.

The registration screens, offer parsing, pinned TLS, key validation, database import and attachment decryption use app code. The camera receives Pack's QR payload directly. A local registration controller checks the phone number and derived recovery password and returns the synthetic account identifiers. The fixture supplies no push token, disables unrelated registration options and suppresses service synchronization. It drives the queued backup and media jobs individually. The test does not exercise camera recognition, live registration or background scheduling.

The negative cases cover a spent QR, a wrong recovery key, revocation after key validation and a server disconnect before import. Key validation already fetched snapshot data before revocation. Revocation blocks subsequent server reads, including the attachment download. The test checks for an authorization refusal and an empty message and attachment database. It cannot retract bytes already received or prove that staging files were erased.

Retry must use the same pairing without registering twice. A separate clean restore verifies the message and decrypted attachment, then checks them again after a process restart. The host checks both revoked and active credentials across Pack and Barkup restarts.

Each run writes a summary and a network report. The report includes attempted connections from Android system services and deliberate connectivity probes. The driver scans logcat, notification snapshots, instrumentation output and service logs for synthetic data and credentials. During clean restore the driver pauses local Barkup long enough to capture the active backup progress notification, then resumes the download. Notification snapshots cannot rule out a transient notification between samples. Keep diagnostic files private. The driver removes the virtual device and service data on exit.
