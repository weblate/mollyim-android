/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.PreviewWrapper
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.appsettings.labs.LabsSettingsEvent
import org.signal.appsettings.labs.LabsSettingsState
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Rows.TextAndLabel
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.compose.Texts
import org.signal.core.ui.compose.horizontalGutters

@VisibleForTesting
object CollieSettingsTestTags {
  const val SCROLLER = "collie-settings-scroller"
  const val ROW_APP_UPDATES = "collie-app-updates"
  const val SECTION_CHATS = "collie-chats-section"
  const val ROW_SWIPE_TO_REPLY = "collie-swipe-to-reply"
  const val SWIPE_TO_REPLY_RIGHT = "collie-swipe-to-reply-right"
  const val SWIPE_TO_REPLY_LEFT = "collie-swipe-to-reply-left"
  const val ROW_SWIPE_TO_ARCHIVE = "collie-swipe-to-archive"
  const val ROW_TEXT_FILTERS = "collie-text-filters"
  const val ROW_OFFLINE_TRANSLATION = "collie-offline-translation"
  const val ROW_OFFLINE_TRANSCRIPTION = "collie-offline-transcription"
  const val ROW_VOICE_NOTE_AUDIO_FOCUS = "collie-voice-note-audio-focus"
  const val SECTION_PRIVACY = "collie-privacy-section"
  const val ROW_GROUP_PRIVACY = "collie-group-privacy"
  const val ROW_CALLS = "collie-calls"
  const val ROW_ANDROID_AUTO = "collie-android-auto"
  const val ROW_DELETED_MESSAGE_CLEANUP = "collie-deleted-message-cleanup"
  const val ROW_ISOLATE_MEDIA_DECODING = "collie-isolate-media-decoding"
  const val ROW_USB_LOCK = "collie-usb-lock"
  const val ROW_REMOTE_RECOVERY = "collie-remote-recovery"
  const val SECTION_HARDENING = "collie-hardening-section"
  const val SECTION_LABS = "collie-labs-section"
  const val ROW_RECOVERY_PIN_GUARD = "collie-recovery-pin-guard"
  const val ROW_PROTECT_BACKUP_KEY = "collie-protect-backup-key"
  const val ROW_STORY_ARCHIVE = "collie-story-archive"
  const val ROW_BETTER_SEARCH = "collie-better-search"
  const val ROW_STARRED_MESSAGES = "collie-starred-messages"
  const val ROW_BLUETOOTH_VOICE_NOTE_INPUT = "collie-bluetooth-voice-note-input"
}

/** Collie settings, beginning with the selected experimental features offered to all users. */
@Composable
fun CollieSettingsScreen(
  state: LabsSettingsState,
  onEvent: (LabsSettingsEvent) -> Unit,
  modifier: Modifier = Modifier,
  showSwipeToReplyDirection: Boolean = false,
  swipeToReplyTowardStart: Boolean = false,
  onSwipeToReplyDirectionChanged: (Boolean) -> Unit = {},
  showAppUpdates: Boolean = false,
  showGroupPrivacy: Boolean = false,
  showCalls: Boolean = false,
  showAndroidAuto: Boolean = false,
  showHardening: Boolean = false,
  showUsbLock: Boolean = false,
  showRemoteRecovery: Boolean = false,
  onAppUpdatesClick: () -> Unit = {},
  onGroupPrivacyClicked: () -> Unit = {},
  onCallsClicked: () -> Unit = {},
  onAndroidAutoClicked: () -> Unit = {},
  onRemoteRecoveryClicked: () -> Unit = {},
  recoveryPinGuardEnabled: Boolean = false,
  onRecoveryPinGuardChanged: (Boolean) -> Unit = {},
  protectBackupKey: Boolean = false,
  onProtectBackupKeyChanged: (Boolean) -> Unit = {},
  showVoiceNoteAudioFocus: Boolean = false,
  keepMusicPlayingWhileRecording: Boolean = false,
  onKeepMusicPlayingWhileRecordingChanged: (Boolean) -> Unit = {},
  showSwipeToArchive: Boolean = false,
  swipeToArchive: Boolean = true,
  onSwipeToArchiveChanged: (Boolean) -> Unit = {},
  onUsbLockClicked: () -> Unit = {},
  onTextFiltersClick: (() -> Unit)? = null,
  textFiltersActiveCount: Int = 0,
  offlineTranslationStatus: String? = null,
  onOfflineTranslationClick: (() -> Unit)? = null,
  showOfflineTranscription: Boolean = false,
  offlineTranscriptionStatus: String? = null,
  onOfflineTranscriptionClick: () -> Unit = {},
  showBluetoothVoiceNoteInput: Boolean = false,
  showDeletedMessageCleanup: Boolean = false,
  deletedMessageCleanupEnabled: Boolean = false,
  onDeletedMessageCleanupChanged: (Boolean) -> Unit = {},
  showIsolateMediaDecoding: Boolean = false,
  isolateMediaDecodingEnabled: Boolean = false,
  onIsolateMediaDecodingChanged: (Boolean) -> Unit = {}
) {
  Scaffolds.Settings(
    title = stringResource(R.string.CollieSettings__title),
    navigationContentDescription = stringResource(R.string.AppSettingsScreen__go_back),
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    onNavigationClick = { onEvent(LabsSettingsEvent.NavigateBackClicked) },
    modifier = modifier,
    expandableTitle = true
  ) { contentPadding ->
    val showChats = showSwipeToReplyDirection ||
      showSwipeToArchive ||
      onTextFiltersClick != null ||
      onOfflineTranslationClick != null ||
      showOfflineTranscription ||
      showVoiceNoteAudioFocus
    val showPrivacy = showGroupPrivacy || showCalls || showAndroidAuto

    AppSettingsLazyColumn(
      contentPadding = contentPadding,
      modifier = Modifier.testTag(CollieSettingsTestTags.SCROLLER)
    ) {
      var hasContentAbove = showAppUpdates

      if (showAppUpdates) {
        item {
          Rows.TextRow(
            text = stringResource(R.string.preferences_app_updates__title),
            icon = SignalIcons.Calendar.painter,
            onClick = onAppUpdatesClick,
            modifier = Modifier.testTag(CollieSettingsTestTags.ROW_APP_UPDATES)
          )
        }
      }

      if (showChats) {
        if (hasContentAbove) {
          item {
            Dividers.Default()
          }
        }
        hasContentAbove = true

        item {
          Texts.SectionHeader(
            text = stringResource(R.string.CollieSettings__chats),
            modifier = Modifier.testTag(CollieSettingsTestTags.SECTION_CHATS)
          )
        }

        if (showSwipeToReplyDirection) {
          item {
            val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
            val rightValue = if (isLtr) "end" else "start"
            val leftValue = if (isLtr) "start" else "end"
            val swipeRight = stringResource(R.string.CollieSwipeToReply__right)
            val swipeLeft = stringResource(R.string.CollieSwipeToReply__left)
            val selectedValue = if (swipeToReplyTowardStart) "start" else "end"
            val pointsRight = selectedValue == rightValue

            CollieSegmentedSettingRow(
              title = stringResource(R.string.CollieSwipeToReply__title),
              options = listOf(
                CollieSegmentedOption(
                  value = rightValue,
                  label = stringResource(R.string.CollieSwipeToReply__right_short),
                  contentDescription = swipeRight,
                  testTag = CollieSettingsTestTags.SWIPE_TO_REPLY_RIGHT
                ),
                CollieSegmentedOption(
                  value = leftValue,
                  label = stringResource(R.string.CollieSwipeToReply__left_short),
                  contentDescription = swipeLeft,
                  testTag = CollieSettingsTestTags.SWIPE_TO_REPLY_LEFT
                )
              ),
              selectedValue = selectedValue,
              onSelected = { onSwipeToReplyDirectionChanged(it == "start") },
              hint = {
                SwipeToReplyGestureHint(
                  pointsRight = pointsRight,
                  label = if (pointsRight) swipeRight else swipeLeft
                )
              },
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_SWIPE_TO_REPLY)
            )
          }
        }

        if (showSwipeToArchive) {
          item {
            Rows.ToggleRow(
              checked = swipeToArchive,
              text = stringResource(R.string.CollieSettings__swipe_to_archive),
              label = stringResource(R.string.CollieSettings__swipe_to_archive_description),
              onCheckChanged = onSwipeToArchiveChanged,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_SWIPE_TO_ARCHIVE)
            )
          }
        }

        if (onTextFiltersClick != null) {
          item {
            val countLabel = if (textFiltersActiveCount > 0) {
              pluralStringResource(R.plurals.CollieSettings__text_filters_active_count, textFiltersActiveCount, textFiltersActiveCount)
            } else {
              stringResource(R.string.CollieSettings__text_filters_off)
            }

            Rows.TextRow(
              text = {
                TextAndLabel(
                  text = stringResource(R.string.CollieSettings__text_filters),
                  label = stringResource(R.string.CollieSettings__text_filters_summary)
                )
              },
              trailingIcon = {
                Text(
                  text = countLabel,
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.padding(start = 16.dp)
                )
              },
              onClick = onTextFiltersClick,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_TEXT_FILTERS)
            )
          }
        }

        if (onOfflineTranslationClick != null) {
          item {
            Rows.TextRow(
              text = {
                TextAndLabel(
                  text = stringResource(R.string.CollieSettings__offline_translation),
                  label = stringResource(R.string.CollieSettings__offline_translation_summary)
                )
              },
              trailingIcon = offlineTranslationStatus?.let { status ->
                {
                  Text(
                    text = status,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp)
                  )
                }
              },
              onClick = onOfflineTranslationClick,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSLATION)
            )
          }
        }

        if (showOfflineTranscription) {
          item {
            val stackStatusBelow = LocalDensity.current.fontScale >= 1.5f
            Rows.TextRow(
              text = {
                if (stackStatusBelow && offlineTranscriptionStatus != null) {
                  Column(modifier = Modifier.weight(1f)) {
                    Text(
                      text = stringResource(R.string.CollieSettings__offline_transcription),
                      style = MaterialTheme.typography.bodyLarge,
                      color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                      text = stringResource(R.string.CollieSettings__offline_transcription_summary),
                      style = MaterialTheme.typography.bodyMedium,
                      color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                      text = offlineTranscriptionStatus,
                      style = MaterialTheme.typography.bodyMedium,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                      modifier = Modifier.padding(top = 4.dp)
                    )
                  }
                } else {
                  TextAndLabel(
                    text = stringResource(R.string.CollieSettings__offline_transcription),
                    label = stringResource(R.string.CollieSettings__offline_transcription_summary)
                  )
                }
              },
              trailingIcon = if (!stackStatusBelow) {
                offlineTranscriptionStatus?.let { status ->
                  {
                    Text(
                      text = status,
                      style = MaterialTheme.typography.bodyMedium,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                      modifier = Modifier.padding(start = 16.dp)
                    )
                  }
                }
              } else {
                null
              },
              onClick = onOfflineTranscriptionClick,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_OFFLINE_TRANSCRIPTION)
            )
          }
        }

        if (showVoiceNoteAudioFocus) {
          item {
            Rows.ToggleRow(
              checked = keepMusicPlayingWhileRecording,
              text = stringResource(R.string.CollieSettings__keep_music_playing_while_recording),
              label = stringResource(R.string.CollieSettings__keep_music_playing_while_recording_description),
              onCheckChanged = onKeepMusicPlayingWhileRecordingChanged,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_VOICE_NOTE_AUDIO_FOCUS)
            )
          }
        }
      }

      if (showPrivacy) {
        if (hasContentAbove) {
          item {
            Dividers.Default()
          }
        }
        hasContentAbove = true

        item {
          Texts.SectionHeader(
            text = stringResource(R.string.CollieSettings__privacy),
            modifier = Modifier.testTag(CollieSettingsTestTags.SECTION_PRIVACY)
          )
        }

        if (showGroupPrivacy) {
          item {
            Rows.TextRow(
              text = stringResource(R.string.GroupPrivacySettings__title),
              label = stringResource(R.string.GroupPrivacySettings__summary),
              onClick = onGroupPrivacyClicked,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_GROUP_PRIVACY)
            )
          }
        }

        if (showCalls) {
          item {
            Rows.TextRow(
              text = stringResource(R.string.CollieCalls__title),
              label = stringResource(R.string.CollieCalls__summary),
              onClick = onCallsClicked,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_CALLS)
            )
          }
        }

        if (showAndroidAuto) {
          item {
            Rows.TextRow(
              text = stringResource(R.string.AndroidAutoSettings__title),
              label = stringResource(R.string.AndroidAutoSettings__summary),
              onClick = onAndroidAutoClicked,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_ANDROID_AUTO)
            )
          }
        }
      }

      if (showHardening) {
        if (hasContentAbove) {
          item {
            Dividers.Default()
          }
        }
        hasContentAbove = true

        item {
          Texts.SectionHeader(
            text = stringResource(R.string.CollieSettings__hardening),
            modifier = Modifier.testTag(CollieSettingsTestTags.SECTION_HARDENING)
          )
        }

        if (showIsolateMediaDecoding) {
          item {
            Rows.ToggleRow(
              checked = isolateMediaDecodingEnabled,
              text = stringResource(R.string.CollieSettings__isolate_media_decoding),
              label = stringResource(R.string.CollieSettings__isolate_media_decoding_description),
              onCheckChanged = onIsolateMediaDecodingChanged,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_ISOLATE_MEDIA_DECODING)
            )
          }
        }

        if (showDeletedMessageCleanup) {
          item {
            Rows.ToggleRow(
              checked = deletedMessageCleanupEnabled,
              text = stringResource(R.string.CollieSettings__deleted_message_cleanup),
              label = stringResource(R.string.CollieSettings__deleted_message_cleanup_description),
              onCheckChanged = onDeletedMessageCleanupChanged,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_DELETED_MESSAGE_CLEANUP)
            )
          }
        }

        if (showUsbLock) {
          item {
            Rows.TextRow(
              text = stringResource(R.string.UsbLockSettings__title),
              label = stringResource(R.string.UsbLockSettings__summary),
              onClick = onUsbLockClicked,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_USB_LOCK)
            )
          }
        }

        if (showRemoteRecovery) {
          item {
            Rows.TextRow(
              text = stringResource(R.string.RemoteRecoverySettings__title),
              label = stringResource(R.string.RemoteRecoverySettings__summary),
              onClick = onRemoteRecoveryClicked,
              modifier = Modifier.testTag(CollieSettingsTestTags.ROW_REMOTE_RECOVERY)
            )
          }
        }

        item {
          Rows.ToggleRow(
            checked = protectBackupKey,
            text = stringResource(R.string.CollieSettings__protect_backup_key),
            label = stringResource(R.string.CollieSettings__protect_backup_key_description),
            onCheckChanged = onProtectBackupKeyChanged,
            modifier = Modifier.testTag(CollieSettingsTestTags.ROW_PROTECT_BACKUP_KEY)
          )
        }

        item {
          Rows.ToggleRow(
            checked = recoveryPinGuardEnabled,
            text = stringResource(R.string.CollieSettings__recovery_pin_guard),
            label = stringResource(R.string.CollieSettings__recovery_pin_guard_description),
            onCheckChanged = onRecoveryPinGuardChanged,
            modifier = Modifier.testTag(CollieSettingsTestTags.ROW_RECOVERY_PIN_GUARD)
          )
        }
      }

      if (hasContentAbove) {
        item {
          Dividers.Default()
        }
      }

      item {
        Texts.SectionHeader(
          text = stringResource(R.string.CollieSettings__labs),
          modifier = Modifier.testTag(CollieSettingsTestTags.SECTION_LABS)
        )
        Text(
          text = stringResource(R.string.CollieSettings__labs_description),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.horizontalGutters().padding(bottom = 16.dp)
        )
      }

      item {
        Rows.ToggleRow(
          checked = state.storyArchive,
          text = stringResource(R.string.CollieSettings__story_archive),
          label = stringResource(R.string.CollieSettings__story_archive_description),
          onCheckChanged = { onEvent(LabsSettingsEvent.StoryArchiveToggled(it)) },
          modifier = Modifier.testTag(CollieSettingsTestTags.ROW_STORY_ARCHIVE)
        )
      }

      item {
        Rows.ToggleRow(
          checked = state.betterSearch,
          text = stringResource(R.string.CollieSettings__better_search),
          label = stringResource(R.string.CollieSettings__better_search_description),
          onCheckChanged = { onEvent(LabsSettingsEvent.BetterSearchToggled(it)) },
          modifier = Modifier.testTag(CollieSettingsTestTags.ROW_BETTER_SEARCH)
        )
      }

      item {
        Rows.ToggleRow(
          checked = state.starredMessages,
          text = stringResource(R.string.CollieSettings__starred_messages),
          label = stringResource(R.string.CollieSettings__starred_messages_description),
          onCheckChanged = { onEvent(LabsSettingsEvent.StarredMessagesToggled(it)) },
          modifier = Modifier.testTag(CollieSettingsTestTags.ROW_STARRED_MESSAGES)
        )
      }

      if (showBluetoothVoiceNoteInput) {
        item {
          Rows.ToggleRow(
            checked = state.bluetoothVoiceNoteInput,
            text = stringResource(R.string.CollieSettings__bluetooth_voice_note_input),
            label = stringResource(R.string.CollieSettings__bluetooth_voice_note_input_description),
            onCheckChanged = { onEvent(LabsSettingsEvent.BluetoothVoiceNoteInputToggled(it)) },
            modifier = Modifier.testTag(CollieSettingsTestTags.ROW_BLUETOOTH_VOICE_NOTE_INPUT)
          )
        }
      }
    }
  }
}

@Composable
private fun SwipeToReplyGestureHint(
  pointsRight: Boolean,
  label: String
) {
  val iconTint = MaterialTheme.colorScheme.onSurfaceVariant
  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
      Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(4.dp),
          modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
          if (pointsRight) {
            Icon(
              painter = SignalIcons.Reply.painter,
              contentDescription = null,
              tint = iconTint,
              modifier = Modifier.size(14.dp)
            )
            PhysicalHorizontalArrow(pointsRight = true, color = iconTint)
          } else {
            PhysicalHorizontalArrow(pointsRight = false, color = iconTint)
            Icon(
              painter = SignalIcons.Reply.painter,
              contentDescription = null,
              tint = iconTint,
              modifier = Modifier.size(14.dp)
            )
          }
        }
      }
    }

    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant
    )
  }
}

@Composable
private fun PhysicalHorizontalArrow(
  pointsRight: Boolean,
  color: androidx.compose.ui.graphics.Color
) {
  Canvas(modifier = Modifier.size(width = 18.dp, height = 12.dp)) {
    val midY = size.height / 2f
    val stroke = 1.6.dp.toPx()
    val head = 4.dp.toPx()
    drawLine(
      color = color,
      start = Offset(0f, midY),
      end = Offset(size.width, midY),
      strokeWidth = stroke,
      cap = StrokeCap.Round
    )
    val tipX = if (pointsRight) size.width else 0f
    val backX = if (pointsRight) size.width - head else head
    drawLine(
      color = color,
      start = Offset(backX, midY - head),
      end = Offset(tipX, midY),
      strokeWidth = stroke,
      cap = StrokeCap.Round
    )
    drawLine(
      color = color,
      start = Offset(backX, midY + head),
      end = Offset(tipX, midY),
      strokeWidth = stroke,
      cap = StrokeCap.Round
    )
  }
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun CollieSettingsScreenPreview() {
  CollieSettingsScreen(state = LabsSettingsState(), onEvent = {})
}
