/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications.reactions

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.Rows
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.app.notifications.MessageNotificationsState
import org.thoughtcrime.securesms.notifications.reactions.ProfileReactionOverride

@Composable
internal fun ReactionSettingsRow(state: MessageNotificationsState, onClick: () -> Unit) {
  Rows.TextRow(
    text = stringResource(R.string.CollieReactionNotifications__title).asCollieSettingTitle(),
    label = AnnotatedString(stringResource(state.reactionNotificationRules.summaryRes(state.reactionNotificationEnabled))),
    enabled = state.canEnableNotifications,
    onClick = onClick
  )
}

@Composable
internal fun ProfileReactionRow(
  selected: ProfileReactionOverride,
  modifier: Modifier = Modifier,
  onSelected: (ProfileReactionOverride) -> Unit
) {
  val options = ProfileReactionOverride.entries
  Column(
    modifier = modifier
      .fillMaxWidth()
      .padding(horizontal = 20.dp, vertical = 12.dp)
  ) {
    Text(
      text = stringResource(R.string.CollieReactionNotifications__profile_override_title).asCollieSettingTitle(),
      style = MaterialTheme.typography.bodyLarge,
      color = MaterialTheme.colorScheme.onSurface
    )
    Spacer(modifier = Modifier.height(10.dp))
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
      options.forEachIndexed { index, option ->
        SegmentedButton(
          selected = selected == option,
          onClick = { onSelected(option) },
          shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
          modifier = Modifier.defaultMinSize(minHeight = 48.dp)
        ) {
          Text(
            text = stringResource(
              when (option) {
                ProfileReactionOverride.GLOBAL -> R.string.CollieReactionNotifications__profile_override_global
                ProfileReactionOverride.NOISY_EXCEPTIONS_ONLY -> R.string.CollieReactionNotifications__profile_override_noisy_only
                ProfileReactionOverride.ALL_SILENT -> R.string.CollieReactionNotifications__profile_override_silent
                ProfileReactionOverride.OFF -> R.string.CollieReactionNotifications__profile_override_off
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
