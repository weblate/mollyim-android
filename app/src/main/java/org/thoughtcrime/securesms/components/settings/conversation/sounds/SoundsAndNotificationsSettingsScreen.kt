/*
 * Copyright 2025 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.conversation.sounds

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Previews
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.Texts
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.database.RecipientTable.NotificationSetting
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.notifications.reactions.ChatReactionOverride
import org.signal.core.ui.R as CoreUiR

@Composable
fun SoundsAndNotificationsSettingsScreen(
  state: SoundsAndNotificationsSettingsState,
  formatMuteUntil: (Long) -> String,
  onEvent: (SoundsAndNotificationsEvent) -> Unit,
  onNavigationClick: () -> Unit,
  onMuteClick: () -> Unit
) {
  val isMuted = state.isMuted
  var showUnmuteDialog by remember { mutableStateOf(false) }

  Scaffolds.Settings(
    title = stringResource(R.string.ConversationSettingsFragment__sounds_and_notifications),
    onNavigationClick = onNavigationClick,
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    navigationContentDescription = stringResource(R.string.CallScreenTopBar__go_back)
  ) { paddingValues ->
    LazyColumn(
      modifier = Modifier.padding(paddingValues)
    ) {
      // Custom notifications
      item {
        val summary = if (state.hasCustomNotificationSettings) {
          stringResource(CoreUiR.string.preferences_on)
        } else {
          stringResource(CoreUiR.string.preferences_off)
        }

        Rows.TextRow(
          text = stringResource(R.string.SoundsAndNotificationsSettingsFragment__custom_notifications),
          label = summary,
          icon = painterResource(R.drawable.ic_speaker_24),
          onClick = { onEvent(SoundsAndNotificationsEvent.NavigateToCustomNotifications) }
        )
      }

      item {
        Dividers.Default()
      }

      item {
        Texts.SectionHeader(text = stringResource(R.string.preferences__notifications))
      }

      // Mute
      item {
        val muteSummary = if (isMuted && state.muteUntil == Long.MAX_VALUE) {
          stringResource(R.string.ConversationSettingsFragment__conversation_muted_always)
        } else if (isMuted) {
          formatMuteUntil(state.muteUntil)
        } else {
          stringResource(R.string.SoundsAndNotificationsSettingsFragment__not_muted)
        }

        val muteIcon = if (isMuted) {
          R.drawable.ic_bell_disabled_24
        } else {
          R.drawable.ic_bell_24
        }

        Rows.TextRow(
          text = stringResource(R.string.SoundsAndNotificationsSettingsFragment__mute_notifications),
          label = muteSummary,
          icon = painterResource(muteIcon),
          onClick = {
            if (isMuted) showUnmuteDialog = true else onMuteClick()
          }
        )
      }

      item {
        Rows.TextRow(
          text = stringResource(R.string.SoundsAndNotificationsSettingsFragment__when_muted),
          label = getMuteSummary(state),
          icon = ImageVector.vectorResource(R.drawable.symbol_bell_badge_24),
          onClick = { onEvent(SoundsAndNotificationsEvent.NavigateToMutedNotifications) }
        )
      }

      item {
        Dividers.Default()
      }

      item {
        Rows.ToggleRow(
          text = stringResource(R.string.preferences_notifications__unread),
          label = stringResource(R.string.MutedNotificationsFragment__unread_body),
          icon = ImageVector.vectorResource(R.drawable.symbol_chat_badge_24),
          checked = state.unreadReminders == NotificationSetting.ALWAYS_NOTIFY,
          onCheckChanged = { onEvent(SoundsAndNotificationsEvent.SetUnreadReminder(if (it) NotificationSetting.ALWAYS_NOTIFY else NotificationSetting.DO_NOT_NOTIFY)) }
        )
      }

      if (CollieFlags.reactionNotificationRules) {
        item {
          Dividers.Default()
        }

        item {
          val options = remember { ChatReactionOverride.entries }
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 20.dp, vertical = 12.dp)
          ) {
            Text(
              text = stringResource(R.string.CollieReactionNotifications__chat_override_title).asCollieSettingTitle(),
              style = MaterialTheme.typography.bodyLarge,
              color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(10.dp))
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
              options.forEachIndexed { index, option ->
                SegmentedButton(
                  selected = state.reactionOverride == option,
                  onClick = { onEvent(SoundsAndNotificationsEvent.SetReactionOverride(option)) },
                  shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                  modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                  Text(
                    text = stringResource(
                      when (option) {
                        ChatReactionOverride.GLOBAL -> R.string.CollieReactionNotifications__chat_override_global
                        ChatReactionOverride.ALL_NOISY -> R.string.CollieReactionNotifications__chat_override_noisy
                        ChatReactionOverride.ALL_SILENT -> R.string.CollieReactionNotifications__chat_override_silent
                        ChatReactionOverride.OFF -> R.string.CollieReactionNotifications__chat_override_off
                      }
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                  )
                }
              }
            }
          }
        }
      }
    }
  }

  if (showUnmuteDialog) {
    Dialogs.SimpleAlertDialog(
      title = Dialogs.NoTitle,
      body = formatMuteUntil(state.muteUntil),
      confirm = stringResource(R.string.ConversationSettingsFragment__unmute),
      dismiss = stringResource(android.R.string.cancel),
      onConfirm = { onEvent(SoundsAndNotificationsEvent.Unmute) },
      onDismiss = { showUnmuteDialog = false }
    )
  }
}

@Composable
fun getMuteSummary(state: SoundsAndNotificationsSettingsState): String {
  val body = mutableListOf<String>()
  if (state.callNotificationSetting == NotificationSetting.ALWAYS_NOTIFY) {
    body.add(stringResource(R.string.MutedNotificationsFragment__calls))
  }
  if (state.hasMentionsSupport && state.mentionSetting == NotificationSetting.ALWAYS_NOTIFY) {
    body.add(stringResource(R.string.MutedNotificationsFragment__mentions))
  }
  if (state.replyNotificationSetting == NotificationSetting.ALWAYS_NOTIFY) {
    body.add(stringResource(R.string.MutedNotificationsFragment__replies))
  }
  return if (body.isNotEmpty()) {
    body.joinToString(", ")
  } else {
    stringResource(CoreUiR.string.preferences__none)
  }
}

@DayNightPreviews
@Composable
private fun SoundsAndNotificationsSettingsScreenMutedPreview() {
  Previews.Preview {
    SoundsAndNotificationsSettingsScreen(
      state = SoundsAndNotificationsSettingsState(
        muteUntil = Long.MAX_VALUE,
        callNotificationSetting = NotificationSetting.ALWAYS_NOTIFY,
        mentionSetting = NotificationSetting.ALWAYS_NOTIFY,
        replyNotificationSetting = NotificationSetting.DO_NOT_NOTIFY,
        hasMentionsSupport = true,
        hasCustomNotificationSettings = false,
        channelConsistencyCheckComplete = true
      ),
      formatMuteUntil = { "Always" },
      onEvent = {},
      onNavigationClick = {},
      onMuteClick = {}
    )
  }
}

@DayNightPreviews
@Composable
private fun SoundsAndNotificationsSettingsScreenUnmutedPreview() {
  Previews.Preview {
    SoundsAndNotificationsSettingsScreen(
      state = SoundsAndNotificationsSettingsState(
        muteUntil = 0L,
        callNotificationSetting = NotificationSetting.ALWAYS_NOTIFY,
        mentionSetting = NotificationSetting.ALWAYS_NOTIFY,
        replyNotificationSetting = NotificationSetting.ALWAYS_NOTIFY,
        hasMentionsSupport = false,
        hasCustomNotificationSettings = true,
        channelConsistencyCheckComplete = true
      ),
      formatMuteUntil = { "" },
      onEvent = {},
      onNavigationClick = {},
      onMuteClick = {}
    )
  }
}
