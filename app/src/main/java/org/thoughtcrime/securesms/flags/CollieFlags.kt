/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.flags

import org.thoughtcrime.securesms.BuildConfig

/** Build-variant flags for Collie-only features. */
object CollieFlags {
  /** Shows a shortcut to InviZible in the SOCKS5 proxy settings. */
  val inviZibleProxy: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates shared model delivery in TrailBlazer Beta. */
  val modelDelivery: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  val settingsBackup: Boolean
    get() = true

  /** Enables Material You and user-selected app appearance choices in both Collie editions. */
  val userTheming: Boolean
    get() = true

  /** Lists message links in shared media with or without a stored link preview. */
  val previewIndependentSharedLinks: Boolean
    get() = true

  val appUpdatesInCollieSettings: Boolean
    get() = true

  val setupChecklist: Boolean
    get() = true

  val projectLog: Boolean
    get() = true

  /** Enables group admission controls in both Collie editions; saved restrictive policies remain enforced. */
  val groupAdmission: Boolean
    get() = true

  val hardeningSettings: Boolean
    get() = true

  val attachmentRemoval: Boolean
    get() = true

  val barkupRemoteBackup: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Centralized Beta gate for inline Collieglot message translation. */
  val inlineTranslation: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates offline voice-note transcription in TrailBlazer Beta. */
  val voiceTranscription: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Enables the Dynamic System chat bubble color option in both Collie editions. */
  val systemChatColor: Boolean
    get() = true

  /** Enables Bluetooth voice-note microphone input in both Collie editions. */
  val bluetoothVoiceNoteInput: Boolean
    get() = true

  /** Enables on-demand calling assets and call permission controls in both Collie editions. */
  val callSafety: Boolean
    get() = true

  /** Enables Smart Chat Tabs rules, catch-all tab, and rule editor in both Collie editions. */
  val smartChatTabs: Boolean
    get() = true

  /** Enables criteria rule builder engine evaluations in both Collie editions. */
  val criteriaRuleBuilder: Boolean
    get() = true

  /** Enables global and per-chat text filters in both Collie editions. */
  val textFilters: Boolean
    get() = true

  /** Gates random username nickname generation in TrailBlazer Beta. */
  val generateUsernameNickname: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Enables importing still-image sticker packs in both Collie editions. */
  val stillStickerPackImport: Boolean
    get() = true

  /** Gates expiring local conversation timer notices in TrailBlazer Beta. */
  val eventRetention: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates USB lock hardening controls and receiver in TrailBlazer Beta. */
  val usbLock: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Enables prompt cleanup of deleted-message data in both Collie editions. */
  val deletedMessageCleanup: Boolean
    get() = true

  /** Enables selective media categories when creating local backups in both Collie editions. */
  val backupMediaSelection: Boolean
    get() = true

  /** Enables changing the on-device backup folder while backups stay on in both Collie editions. */
  val backupFolderChange: Boolean
    get() = true

  /** Enables toggling audio focus requests during voice-note recording in both Collie editions. */
  val voiceNoteAudioFocus: Boolean
    get() = true

  /** Enables choosing chat attachments from external Android gallery pickers in both Collie editions. */
  val externalChatGallery: Boolean
    get() = true

  /** Enables multi-select sharing from storage media overview in both Collie editions. */
  val shareSelectedStorageMedia: Boolean
    get() = true

  /** Gates the fast-scroll conversation history scrubber in TrailBlazer Beta. */
  val conversationHistoryScrubber: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Enables picking profile/group avatars from the system file picker in both Collie editions. */
  val externalAvatarPicker: Boolean
    get() = true

  /** Gates pause/resume during locked voice-note recording. */
  val voiceNoteRecordingPause: Boolean
    get() = true

  /** Gates Group Hubs organization and screens in TrailBlazer Beta. */
  val groupHubs: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates configurable swipe-to-reply direction in TrailBlazer Beta. */
  val configurableReplySwipe: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Enables custom day-count message retention in both Collie editions. */
  val customMessageRetention: Boolean
    get() = true

  /** Enables custom hex seed theme color selection in both Collie editions. */
  val customAppearanceColor: Boolean
    get() = true

  /** Gates disabling swipe-to-archive in conversation list settings in TrailBlazer Beta. */
  val disableSwipeToArchive: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Masks the user's phone number on Settings home until revealed. */
  val maskSettingsPhoneNumber: Boolean
    get() = true

  /** Asks for confirmation, with a 5-second delay, before exposing the phone number. */
  val confirmPhoneNumberExposure: Boolean
    get() = true

  /** Gates inline search filter chips, date presets, per-field clear, and date-range validation. */
  val searchFilterChips: Boolean
    get() = true

  /** Enables saving expanded profile and group photos to device storage in both Collie editions. */
  val saveProfilePhotos: Boolean
    get() = true

  /** Gates opt-in encrypted debug-log upload to a configured Collie Howl drop box in TrailBlazer Beta. */
  val howlEncryptedDebugLogs: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Enables process-isolated decoding for V2 conversation image thumbnails in both Collie editions. */
  val isolatedImageThumbnails: Boolean
    get() = true

  /** Gates per-chat, device-local text-only and media-restriction mode in TrailBlazer Beta. */
  val textOnlyMode: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /**
   * Gates creating or switching to a second account in TrailBlazer Beta. The account-storage groundwork behind it
   * keeps the existing single account's storage unchanged and needs no gate of its own.
   */
  val multipleAccounts: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Enables expanded multi-row message reactions and message-sender pill highlighting in both Collie editions. */
  val expandedMessageReactions: Boolean
    get() = true

  /** Gates configurable reaction notification channels, emoji classes, and per-chat/profile overrides in TrailBlazer Beta. */
  val reactionNotificationRules: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates owner-authorized remote lock and erase recovery in TrailBlazer Beta. */
  val remoteRecovery: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates the Message only notification privacy option and mention redaction toggle in TrailBlazer Beta. */
  val notificationMessageOnly: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates per-chat device-local shorter disappearing message timers in TrailBlazer Beta. */
  val localDisappearingMessages: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates the in-app Donate to Collie screen, which replaces the direct Liberapay link, in TrailBlazer Beta. */
  val donateScreen: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates Android Auto and connected-device notification privacy controls and enforcement in TrailBlazer Beta. */
  val androidAuto: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA
}
