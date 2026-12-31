<!-- Copyright 2026 Collie contributors -->
<!-- SPDX-License-Identifier: AGPL-3.0-only -->

# Collie Android Permissions Audit

Exhaustive inventory of every permission packaged in Collie Android, its
manifest provenance, and whether a current production call site was verified in
this codebase.

## Scope and variant parity

- **Checked source baseline:** commit `d7d7cfb757f2eb434cf2ae58274b7620d820dfa1`
  (canonical version `8.40.2-1`, `minSdk = 27`, `targetSdk = 36`,
  `compileSdk = 37`).
- **Build-verified merged manifests:**
  `:app:processProdWebsiteReleaseMainManifest` (Stable, `im.collie.app`),
  `:app:processProdWebsiteBetaMainManifest` (TrailBlazer Beta,
  `im.collie.app.trailblazer`), and `:app:processProdStoreReleaseMainManifest`
  (Store, `im.collie.app`).
- **Packaged totals:** **75 merged manifest entries** — **2** custom
  `<permission>` definitions and **73** `<uses-permission>` entries.
- **Variant parity:** Stable (`prodWebsiteRelease`), TrailBlazer Beta
  (`prodWebsiteBeta`), and Store (`prodStoreRelease`) package the **exact same
  permission set**, differing only in the `${applicationId}` prefix on the two
  signature permissions (`ACCESS_SECRETS` and
  `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`).
- **Historical APK cross-check:** Matches the archived 8.39.1 F-Droid release
  APKs (`im.collie.app_178602.apk` and `im.collie.app.trailblazer_178603.apk`,
  75 identical normalized entries). An older Nov 15 debug merger log predates
  `DETECT_SCREEN_CAPTURE` and `DISABLE_KEYGUARD`, both of which are present in
  the current 8.40.2-1 manifests and 8.39.1 APKs.
- **Optional Firebase-free build (`-PmollyFirebaseFree=true`):** Excludes
  `com.google.firebase:firebase-messaging:25.0.1`, removing
  `com.google.android.c2dm.permission.RECEIVE`. Default shipping builds use
  `firebaseFree = false` (UnifiedPush and WebSocket still operate without Google
  Play services).
- **Non-manifest OS control:** GrapheneOS injects a custom **Sensors** toggle
  (`OTHER_SENSORS`) at the OS level with no manifest entry.

---

## 1. OS-injected permissions (not declared in manifest)

| Control | Injection & behavior | Verified current uses | Uncalled sensor code |
| --- | --- | --- | --- |
| **GrapheneOS Sensors** (`OTHER_SENSORS`) | Injected by GrapheneOS for every app (not declared in `AndroidManifest.xml`). Denying it feeds zeroed sensor values and can show a GrapheneOS notification when the app registers a sensor listener. | **1. Voice note earpiece routing:** `VoiceNoteProximityWakeLockManager` reads `Sensor.TYPE_PROXIMITY` (`SensorManager`) during voice note playback when no headset is connected to switch audio to `STREAM_VOICE_CALL` and turn the screen off.<br>**2. Camera orientation:** `feature/camera/.../DeviceRotation.kt` (`rememberCameraRotation`) uses the accelerometer through `OrientationEventListener` to orient camera captures, including on foldables. | `AccelerometerListener` (`webrtc/locks/AccelerometerListener.java`) and `ShakeDetector` (`core/util/.../ShakeDetector.kt`) exist in source with **no verified production callers** (`ShakeDetector` is only referenced in unit tests). The legacy `QrCameraView` also registers an orientation listener, but `QrScannerView` uses `ScannerView21` on supported devices. |

---

## 2. Confirmed current manifest permissions

### 2.1 Runtime (dangerous) permissions

Requested at runtime when the user invokes the corresponding feature (or offered
optionally during registration).

| Permission | Conditions / attributes | Provenance | Verified current purpose & call sites |
| --- | --- | --- | --- |
| `android.permission.CAMERA` | Runtime | `app/src/main/AndroidManifest.xml`, `:feature:camera`, `:lib:qr` | Capturing photos/videos (`CameraPermissionController`, `CameraXFragment`), video calls (`CallPermissionsDialogController`, `WebRtcCallActivity`), and QR scanning for device linking (`AddLinkDeviceFragment`, `LinkingMirrorButton`), safety numbers (`VerifyIdentityFragment`), usernames (`UsernameQrScannerActivity`), UnifiedPush (`MollySocketQrScannerActivity`), and Barkup pairing (`BarkupSettingsRow`, `BarkupRegistration`). |
| `android.permission.RECORD_AUDIO` | Runtime | `app/src/main/AndroidManifest.xml`, `:feature:camera` | Voice/video calls (`CallPermissionsDialogController`, `ActiveCallManager`, `TelecomCallController`), voice notes (`ConversationFragment`, `MicrophoneRecorderView`), and video recording (`CameraScreenViewModel`, `CameraXFragment`). Opening the video-capable camera can request microphone access alongside camera access before recording. |
| `android.permission.POST_NOTIFICATIONS` | Runtime (API 33+) | `app/src/main/AndroidManifest.xml`, `:feature:registration`, `com.google.firebase:firebase-messaging:25.0.1` | Message, call, backup, UnifiedPush, and foreground-service notifications (`RegistrationPermissions`, `ActiveCallManager`, `BackupProgressService`, `UnifiedPushNotificationBuilder`, `FcmFetchManager`). |
| `android.permission.READ_CONTACTS` | Runtime | `app/src/main/AndroidManifest.xml`, `:lib:contacts`, `:feature:registration` | Optional contact discovery (`ContactDiscovery`), display names/contact cards (`ContactIndexBuilder`, `SelectContactViewModel`, `ConversationActivityResultContracts`), Do Not Disturb contact priority (`DoNotDisturbUtil`), and device-contact group admission (`GroupAdmission`, `GroupPrivacySettingsRepository`). |
| `android.permission.WRITE_CONTACTS` | Runtime | `app/src/main/AndroidManifest.xml`, `:lib:contacts`, `:feature:registration` | Writing Collie contact links to Android's system contacts provider (`SyncSystemContactLinksJob`, `ContactLinkRebuildMigrationJob`, `SystemContactsRepository`). |
| `android.permission.ACCESS_FINE_LOCATION` | Runtime | `app/src/main/AndroidManifest.xml`, `:lib:device-transfer` | Optional map place picker in chats (`ConversationActivityResultContracts`, `PlacePickerActivity`, `LocationRetriever`, OSMDroid `MapView`); also required by Android ≤ 12 (API < 33) for Wi-Fi Direct device-to-device transfer (`WifiDirect`). |
| `android.permission.ACCESS_COARSE_LOCATION` | Runtime | `app/src/main/AndroidManifest.xml`, `:lib:device-transfer` | Requested alongside `ACCESS_FINE_LOCATION` for optional chat location sharing (`ConversationActivityResultContracts`, `PlacePickerActivity`, `LocationRetriever`). |
| `android.permission.NEARBY_WIFI_DEVICES` | Runtime (API 33+); `android:usesPermissionFlags="neverForLocation"` | `app/src/main/AndroidManifest.xml` | Local Wi-Fi Direct peer discovery during device-to-device account transfer on Android 13+ (`lib/device-transfer/.../WifiDirect.java`) without needing location permission. |
| `android.permission.READ_MEDIA_IMAGES` | Runtime (API 33+) | `app/src/main/AndroidManifest.xml`, `:feature:camera` | In-app photo picker and camera gallery thumbnail (`PermissionCompat`, `GalleryThumbnailButton`). Not required when using Collie's external system file picker (`externalChatGallery`, `externalAvatarPicker`). |
| `android.permission.READ_MEDIA_VIDEO` | Runtime (API 33+) | `app/src/main/AndroidManifest.xml`, `:feature:camera` | In-app video picker and camera gallery thumbnail (`PermissionCompat`, `GalleryThumbnailButton`). Not required when using the external system file picker. |
| `android.permission.READ_MEDIA_VISUAL_USER_SELECTED` | Runtime (API 34+) | `app/src/main/AndroidManifest.xml` | Supports Android 14+ partial ("Select photos and videos") media grants (`PermissionCompat`, `StorageUtil.hasOnlyPartialMediaAccess`). |
| `android.permission.READ_EXTERNAL_STORAGE` | Runtime; `android:maxSdkVersion="32"` | `app/src/main/AndroidManifest.xml`, `:feature:registration`, `:feature:camera` | Legacy media gallery and pre-SAF backup directory access on Android 11–12 (`PermissionCompat`, `BackupUtil`, `RegistrationPermissions`). |
| `android.permission.WRITE_EXTERNAL_STORAGE` | Runtime; `android:maxSdkVersion="28"` | `app/src/main/AndroidManifest.xml`, `:feature:registration` | Legacy attachment saving and local backup writes on Android 8.1–9 (`AttachmentSaver`, `LocalBackupJob`, `LocalBackupsSettingsCallback`, `MediaEditViewModel`). |
| `android.permission.READ_PHONE_STATE` | Runtime | `app/src/main/AndroidManifest.xml`, `:feature:registration` | Optional registration number detection (`RegistrationPermissions`, `RegistrationViewModel`) and detecting active cellular calls during VoIP calls (`CallPermissionsDialogController`, `WebRtcCallActivity`, `TelephonyUtil`). |
| `android.permission.READ_PHONE_NUMBERS` | Runtime (API 26+) | `app/src/main/AndroidManifest.xml`, `:feature:registration` | Optional SIM phone number prefill during registration (`RegistrationPermissions`, `RegistrationRepository`, `PhoneNumberEntryScreen`, `Util.getDeviceE164`). |

### 2.2 Special app access & user-managed system settings

| Permission | Protection / behavior | Provenance | Verified current purpose & call sites |
| --- | --- | --- | --- |
| `android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Normal declaration enabling the system battery-exemption prompt | `app/src/main/AndroidManifest.xml` | Lets setup/delivery banners prompt the user to exempt Collie from Doze restrictions for reliable non-FCM background delivery (`PowerManagerCompat`, `DozeBanner`, `SetupStatusRepository`, `SlowNotificationHeuristics`). |
| `android.permission.USE_FULL_SCREEN_INTENT` | Normal (API < 34); user-manageable Special app access on API 34+ | `app/src/main/AndroidManifest.xml` | Displays incoming call alerts full-screen over the lock screen (`CallNotificationBuilder.setFullScreenIntent`); on API 34+, `Megaphones` / `TurnOnNotificationsBottomSheet` can direct users to `ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT` if revoked. |
| `android.permission.SCHEDULE_EXACT_ALARM` | Special app access (API 31–32 default granted; API 33+ user-managed) | `app/src/main/AndroidManifest.xml` | Fallback exact-alarm declaration alongside `USE_EXACT_ALARM`; checked via `canScheduleExactAlarms()` for scheduled messages, local backups, timed events, and passphrase lock expiration (`PersistentAlarmManagerListener`, `TimedEventManager`, `KeyCachingService`, `ScheduleMessageFtuxBottomSheetDialog`, `ReenableBackupsDialogFragment`). |
| `android.permission.USE_EXACT_ALARM` | Normal (API 33+, install-time) | `app/src/main/AndroidManifest.xml` | Schedules exact alarms on Android 13+ without a separate Special app access prompt (`PersistentAlarmManagerListener`, `TimedEventManager`, `AlarmSleepTimer`, `KeyCachingService`). |
| `android.permission.ACCESS_NOTIFICATION_POLICY` | Normal declaration (paired with system Do Not Disturb access check) | `app/src/main/AndroidManifest.xml` | **Read-only check only:** `DoNotDisturbUtil` and `IncomingRinger` check `notificationManager.isNotificationPolicyAccessGranted()` and read the interruption filter/policy so priority or repeat callers behave properly. Collie **never** launches `ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS` to request DND override access. |

### 2.3 Install-time (normal) & foreground service permissions

| Permission | Provenance | Verified current purpose & call sites |
| --- | --- | --- |
| `android.permission.INTERNET` | `app/src/main/AndroidManifest.xml`, `:feature:media-keyboard`, `:lib:device-transfer`, `firebase-installations:18.0.0`, `transport-backend-cct:3.1.9`, `okhttp-android:5.3.2` | Encrypted messaging, calling, attachments, backups, UnifiedPush, and update checks. |
| `android.permission.ACCESS_NETWORK_STATE` | `app/src/main/AndroidManifest.xml`, `:feature:media-send`, `:lib:device-transfer`, `media3-exoplayer:1.11.1`, `media3-common:1.11.1`, `firebase-messaging:25.0.1`, `firebase-installations:18.0.0`, `transport-backend-cct:3.1.9`, `transport-runtime:3.1.9` | Detecting connectivity and metered networks (`MeteredConnectivity`, job constraints, WebSocket/WebRTC reconnects). |
| `android.permission.CHANGE_NETWORK_STATE` | `app/src/main/AndroidManifest.xml`, `:lib:device-transfer` | Network state management for Wi-Fi Direct device transfers and connectivity handling. |
| `android.permission.ACCESS_WIFI_STATE` | `app/src/main/AndroidManifest.xml`, `:lib:device-transfer` | Checking Wi-Fi state and holding Wi-Fi locks during calls and device-to-device transfers (`LockManager`, `DeviceTransferSetupFragment`, `DeviceToDeviceTransferService`). |
| `android.permission.CHANGE_WIFI_STATE` | `app/src/main/AndroidManifest.xml`, `:lib:device-transfer` | Controlling Wi-Fi Direct P2P discovery/groups during device transfer (`WifiDirect`). |
| `android.permission.BLUETOOTH` | `app/src/main/AndroidManifest.xml` (no `maxSdkVersion`) | Legacy (Android ≤ 11 / API < 31) Bluetooth SCO headset detection and voice-note/call routing (`SignalBluetoothManager`, `AudioManagerCompat`, `BluetoothVoiceNoteUtilLegacy`). |
| `android.permission.MODIFY_AUDIO_SETTINGS` | `app/src/main/AndroidManifest.xml`, `androidx.core:core-telecom:1.1.0-alpha06` | Routing audio between speaker, earpiece, wired headsets, and Bluetooth communication devices (`AudioManagerCompat`, `BluetoothVoiceNoteUtil31`, `SignalAudioManager`). |
| `android.permission.MANAGE_OWN_CALLS` | `app/src/main/AndroidManifest.xml`, `androidx.core:core-telecom:1.1.0-alpha06` | Self-managed VoIP call integration with Android Telecom (`AndroidTelecomUtil`, `TelecomCallController`). |
| `android.permission.DETECT_SCREEN_CAPTURE` | `app/src/main/AndroidManifest.xml` | Android 14+ `Activity.registerScreenCaptureCallback` in `AssistantScreenSecurityObserver` to distinguish user-initiated screenshots from assistant screen-reading requests when Screen Security is off. |
| `android.permission.USE_BIOMETRIC` | `app/src/main/AndroidManifest.xml`, `androidx.biometric:biometric:1.1.0` | Screen lock, passphrase unlock, and backup biometric prompts (`BiometricDialogFragment`, `DeviceSettings`). |
| `android.permission.VIBRATE` | `app/src/main/AndroidManifest.xml`, `:feature:camera` | Incoming call ring vibration, message notifications, and camera haptic feedback (`IncomingRinger`, notification channels). |
| `android.permission.WAKE_LOCK` | `app/src/main/AndroidManifest.xml`, `media3-exoplayer:1.11.1`, `firebase-messaging:25.0.1`, `org.unifiedpush.android:connector:3.3.6` | Partial wake locks during background message fetch/jobs (`FcmFetchForegroundService`, `JobRunner`, `LinkDeviceWakeLock`) and proximity screen-off wake locks during voice note playback/recording (`VoiceNoteProximityWakeLockManager`, `VoiceRecorderWakeLock`). |
| `android.permission.RECEIVE_BOOT_COMPLETED` | `app/src/main/AndroidManifest.xml` | Re-arming alarms and restoring notifications/services after device reboot (`BootReceiver`, `RoutineMessageFetchReceiver`, `LocalBackupListener`, `MessageBackupListener`, `UnifiedPushHealthAlarmListener`, `RestoreNotificationsReceiver`, `ApkUpdateRefreshListener` in `website`, etc.). |
| `android.permission.FOREGROUND_SERVICE` | `app/src/main/AndroidManifest.xml`, `:lib:device-transfer` | Base permission required for all foreground services below. |
| `android.permission.FOREGROUND_SERVICE_CAMERA` | `app/src/main/AndroidManifest.xml` | `ActiveCallManager$ActiveCallForegroundService` (`foregroundServiceType="...camera..."`) during active video calls. |
| `android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE` | `:lib:device-transfer` | `DeviceToDeviceTransferService` (`foregroundServiceType="connectedDevice"`) during local Wi-Fi Direct transfers. |
| `android.permission.FOREGROUND_SERVICE_DATA_SYNC` | `app/src/main/AndroidManifest.xml` | `GenericForegroundService`, `AttachmentProgressService`, `BackupProgressService`, `BackupMediaRestoreService`, and `ActiveCallForegroundService` (`foregroundServiceType="dataSync"`). |
| `android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK` | `app/src/main/AndroidManifest.xml` | `VoiceNotePlaybackService` (`foregroundServiceType="mediaPlayback"`). |
| `android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION` | `app/src/main/AndroidManifest.xml` | `ActiveCallManager$ActiveCallForegroundService` (`foregroundServiceType="...mediaProjection..."`) for screen sharing in calls. |
| `android.permission.FOREGROUND_SERVICE_MICROPHONE` | `app/src/main/AndroidManifest.xml` | `ActiveCallManager$ActiveCallForegroundService` (`foregroundServiceType="...microphone..."`) during active voice/video calls. |
| `android.permission.FOREGROUND_SERVICE_PHONE_CALL` | `app/src/main/AndroidManifest.xml` | `ActiveCallManager$ActiveCallForegroundService` (`foregroundServiceType="...phoneCall..."`) during VoIP calls. |
| `android.permission.FOREGROUND_SERVICE_REMOTE_MESSAGING` | `app/src/main/AndroidManifest.xml` | `KeyCachingService`, `WipeMemoryService`, `IncomingMessageObserver$ForegroundService`, and `FcmFetchForegroundService` (`foregroundServiceType="remoteMessaging"`). |
| `android.permission.READ_SYNC_SETTINGS` | `app/src/main/AndroidManifest.xml`, `:lib:contacts` | Reading Android account sync configuration for the contacts sync adapter (`ContactsSyncAdapter`, `SystemContactsRepository`). |
| `android.permission.WRITE_SYNC_SETTINGS` | `app/src/main/AndroidManifest.xml`, `:lib:contacts` | Enabling automatic sync on Collie's local contacts sync account (`SystemContactsRepository.setSyncAutomatically`). |
| `com.android.launcher.permission.INSTALL_SHORTCUT` | `app/src/main/AndroidManifest.xml` | Legacy launcher shortcut pinning invoked via `ShortcutManagerCompat.requestPinShortcut` (`ConversationFragment`). |
| `com.google.android.c2dm.permission.RECEIVE` | `com.google.firebase:firebase-messaging:25.0.1` | Receiving Firebase Cloud Messaging push wakeups in `FcmReceiveService` when FCM is active on devices with Google Play services. Omitted in `-PmollyFirebaseFree=true` builds. |

### 2.4 Custom signature permissions (2 definitions + 2 matching uses)

| Entry | Provenance | Verified current purpose & call sites |
| --- | --- | --- |
| `<permission>` & `<uses-permission>` `${applicationId}.ACCESS_SECRETS` (`protectionLevel="signature"`, label `"Access to TextSecure Secrets"`) | `app/src/main/AndroidManifest.xml` | Restricts internal passphrase/key-cache broadcasts (`KeyCachingService.KEY_PERMISSION`) to the app's own signature (`KeyCachingService`, `SecurityEvent`, `ApplicationContext`, `PassphraseRequiredActivity`, `MasterSecretConstraintObserver`). |
| `<permission>` & `<uses-permission>` `${applicationId}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (`protectionLevel="signature"`) | `androidx.core:core:1.18.0` | Signature-guarded permission injected by AndroidX Core to back `ContextCompat.RECEIVER_NOT_EXPORTED` on Android < 13. |

### 2.5 Third-party launcher badge permissions (`me.leolin:ShortcutBadger:1.1.22`)

`DefaultMessageNotifier` calls `ShortcutBadger.applyCount` / `removeCount` to
update unread-count badges on older vendor launchers. All **16** vendor badge
permissions below are merged transitively from `me.leolin:ShortcutBadger:1.1.22`
(modern Android launchers use Notification Badges instead and ignore unused OEM
permissions):

- `com.sec.android.provider.badge.permission.READ`,
  `com.sec.android.provider.badge.permission.WRITE` (Samsung)
- `com.htc.launcher.permission.READ_SETTINGS`,
  `com.htc.launcher.permission.UPDATE_SHORTCUT` (HTC)
- `com.sonyericsson.home.permission.BROADCAST_BADGE`,
  `com.sonymobile.home.permission.PROVIDER_INSERT_BADGE` (Sony)
- `com.anddoes.launcher.permission.UPDATE_COUNT` (Apex)
- `com.majeur.launcher.permission.UPDATE_BADGE` (Solid)
- `com.huawei.android.launcher.permission.CHANGE_BADGE`,
  `com.huawei.android.launcher.permission.READ_SETTINGS`,
  `com.huawei.android.launcher.permission.WRITE_SETTINGS` (Huawei)
- `android.permission.READ_APP_BADGE` (ZUK)
- `com.oppo.launcher.permission.READ_SETTINGS`,
  `com.oppo.launcher.permission.WRITE_SETTINGS` (OPPO)
- `me.everything.badger.permission.BADGE_COUNT_READ`,
  `me.everything.badger.permission.BADGE_COUNT_WRITE` (EverythingMe)

---

## 3. Historical, legacy, or dependency declarations with no verified app call site

These entries are present in the merged manifest but have **no verified direct
runtime request or active app call site** on `minSdk = 27`+ (retained to stay
close to upstream Signal/Molly or merged from dependencies; **not removed** in
this audit).

| Permission | Provenance | Classification & notes |
| --- | --- | --- |
| `android.permission.BLUETOOTH_CONNECT` | `androidx.core:core-telecom:1.1.0-alpha06` | **Dependency-added runtime permission (`Nearby devices` group).** Zero direct request or `checkSelfPermission` call sites in Collie/Signal Kotlin/Java sources: Android 12+ voice notes route via `AudioManager.setCommunicationDevice` (`MODIFY_AUDIO_SETTINGS`), while `androidx.core:core-telecom` manages Telecom call endpoints. Because it is merged into the manifest, Android/GrapheneOS surfaces `Nearby devices` in App info even before Wi-Fi Direct transfer is used. |
| `android.permission.DISABLE_KEYGUARD` | `app/src/main/AndroidManifest.xml` | **Historical upstream entry.** Deprecated in API 13; 0 production call sites (`newKeyguardLock` / `DISABLE_KEYGUARD` absent). |
| `android.permission.RAISED_THREAD_PRIORITY` | `app/src/main/AndroidManifest.xml` | **Historical upstream entry.** Non-standard / non-SDK permission; 0 production call sites. |
| `android.permission.READ_CALL_STATE` | `app/src/main/AndroidManifest.xml` | **Historical upstream entry.** Non-standard permission name (Android defines `READ_PHONE_STATE`); 0 production call sites. |
| `android.permission.INSTALL_SHORTCUT` | `app/src/main/AndroidManifest.xml` | **Historical duplicate.** Standard legacy launcher permission is `com.android.launcher.permission.INSTALL_SHORTCUT` (also declared); 0 call sites reference `android.permission.INSTALL_SHORTCUT`. |
| `android.permission.READ_PROFILE` | `app/src/main/AndroidManifest.xml` | **Legacy pre-API 23 permission (below `minSdk = 27`).** Removed from Android in API 23. `SystemProfileUtil` still queries `ContactsContract.Profile.CONTENT_URI` inside `catch (SecurityException)` (governed by `READ_CONTACTS` on API 23+); `ContactIdentityManager` has no callers. |
| `android.permission.AUTHENTICATE_ACCOUNTS` | `app/src/main/AndroidManifest.xml`, `:lib:contacts` | **Legacy pre-API 23 permission (below `minSdk = 27`).** Removed in API 23; `AccountManager` operations for the app's own contacts sync account no longer require it. |
| `android.permission.USE_CREDENTIALS` | `app/src/main/AndroidManifest.xml`, `:lib:contacts` | **Legacy pre-API 23 permission (below `minSdk = 27`).** Removed in API 23; no API 27+ call site requires it. |
| `android.permission.USE_FINGERPRINT` | `androidx.biometric:biometric:1.1.0` | **Dependency-added legacy permission.** Deprecated in API 28 (replaced by `USE_BIOMETRIC`), kept by AndroidX Biometric for API 23–27 fallback. |

---

## 4. Component-level incoming permission guards

For completeness, the merged manifest also sets `android:permission` on
exported/system components to restrict **who can call into Collie** (these are
not `<uses-permission>` grants requested by Collie):

- `VoiceCallShare` (`android.permission.CALL_PHONE`) — system contacts call/video-call deep link.
- `FcmJobService`, `RemoteRecoveryReconnectJob`, `JobSchedulerScheduler$SystemService`, `JobInfoSchedulerService` (`android.permission.BIND_JOB_SERVICE`).
- `JetpackConnectionService` (`android.permission.BIND_TELECOM_CONNECTION_SERVICE`).
- `ChooserTargetServiceCompat` (`android.permission.BIND_CHOOSER_TARGET_SERVICE`).
- `FirebaseInstanceIdReceiver` (`com.google.android.c2dm.permission.SEND`).
- `ProfileInstallReceiver` (`android.permission.DUMP`).
- `BluetoothValidationActivity` (`android.permission.BLUETOOTH_PRIVILEGED`, from `androidx.media3:media3-session`).
