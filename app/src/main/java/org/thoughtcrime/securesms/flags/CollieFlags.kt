/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.flags

import org.thoughtcrime.securesms.BuildConfig

/** Build-variant flags for Collie-only features. */
object CollieFlags {
  /** Gates shared model delivery in TrailBlazer Beta. */
  val modelDelivery: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  val settingsBackup: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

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

  /** Shows group admission controls in TrailBlazer Beta; saved restrictive policies remain enforced. */
  val groupAdmission: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  val hardeningSettings: Boolean
    get() = true

  val attachmentRemoval: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  val barkupRemoteBackup: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Centralized Beta gate for inline Collieglot message translation. */
  val inlineTranslation: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates offline voice-note transcription in TrailBlazer Beta. */
  val voiceTranscription: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Centralized Beta gate for the Dynamic System chat bubble color option. */
  val systemChatColor: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Centralized Beta gate for Bluetooth voice-note microphone input. */
  val bluetoothVoiceNoteInput: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates on-demand calling assets and call permission controls in TrailBlazer Beta. */
  val callSafety: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates Smart Chat Tabs rules, catch-all tab, and rule editor in TrailBlazer Beta. */
  val smartChatTabs: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates criteria rule builder engine evaluations in TrailBlazer Beta. */
  val criteriaRuleBuilder: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates global and per-chat text filters in TrailBlazer Beta. */
  val textFilters: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates random username nickname generation in TrailBlazer Beta. */
  val generateUsernameNickname: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates importing still-image sticker packs in TrailBlazer Beta. */
  val stillStickerPackImport: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates expiring local conversation timer notices in TrailBlazer Beta. */
  val eventRetention: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates USB lock hardening controls and receiver in TrailBlazer Beta. */
  val usbLock: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates prompt cleanup of deleted-message data in TrailBlazer Beta. */
  val deletedMessageCleanup: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates selective media categories when creating local backups in TrailBlazer Beta. */
  val backupMediaSelection: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates changing the on-device backup folder while backups stay on in TrailBlazer Beta. */
  val backupFolderChange: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates toggling audio focus requests during voice-note recording in TrailBlazer Beta. */
  val voiceNoteAudioFocus: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates choosing chat attachments from external Android gallery pickers in TrailBlazer Beta. */
  val externalChatGallery: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates multi-select sharing from storage media overview in TrailBlazer Beta. */
  val shareSelectedStorageMedia: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates the fast-scroll conversation history scrubber in TrailBlazer Beta. */
  val conversationHistoryScrubber: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates picking profile/group avatars from the system file picker in TrailBlazer Beta. */
  val externalAvatarPicker: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates pause/resume during locked voice-note recording. */
  val voiceNoteRecordingPause: Boolean
    get() = true

  /** Gates Group Hubs organization and screens in TrailBlazer Beta. */
  val groupHubs: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates configurable swipe-to-reply direction in TrailBlazer Beta. */
  val configurableReplySwipe: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates custom day-count message retention in TrailBlazer Beta. */
  val customMessageRetention: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates custom hex seed theme color selection in TrailBlazer Beta. */
  val customAppearanceColor: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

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

  /** Gates process-isolated decoding for V2 conversation image thumbnails in TrailBlazer Beta. */
  val isolatedImageThumbnails: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates per-chat, device-local text-only and media-restriction mode in TrailBlazer Beta. */
  val textOnlyMode: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /**
   * Gates creating or switching to a second account in TrailBlazer Beta. The account-storage groundwork behind it
   * keeps the existing single account's storage unchanged and needs no gate of its own.
   */
  val multipleAccounts: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates expanded multi-row message reactions and message-sender pill highlighting in TrailBlazer Beta. */
  val expandedMessageReactions: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates configurable reaction notification channels, emoji classes, and per-chat/profile overrides in TrailBlazer Beta. */
  val reactionNotificationRules: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA

  /** Gates owner-authorized remote lock and erase recovery in TrailBlazer Beta. */
  val remoteRecovery: Boolean
    get() = BuildConfig.TRAILBLAZER_BETA
}
