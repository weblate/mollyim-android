/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.conversation.shared

import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.AnnotatedString
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.Rows
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.conversation.textonly.ChatTextOnlyMode
import org.thoughtcrime.securesms.flags.CollieFlags

@VisibleForTesting
internal object ChatTextOnlyModeRowTestTags {
  const val ROW = "chat-text-only-mode-row"
}

@Composable
internal fun ChatTextOnlyModeRow(
  recipientId: Long,
  modifier: Modifier = Modifier
) {
  if (!CollieFlags.textOnlyMode) return
  var enabled by remember(recipientId) { mutableStateOf(ChatTextOnlyMode.isEnabled(recipientId)) }

  ChatTextOnlyModeRowContent(
    checked = enabled,
    onCheckedChange = { next ->
      ChatTextOnlyMode.setEnabled(recipientId, next)
      enabled = next
    },
    modifier = modifier
  )
}

@VisibleForTesting
@Composable
internal fun ChatTextOnlyModeRowContent(
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier
) {
  Rows.ToggleRow(
    checked = checked,
    text = stringResource(R.string.ChatTextOnlyMode__title).asCollieSettingTitle(),
    label = AnnotatedString(stringResource(R.string.ChatTextOnlyMode__description)),
    icon = ImageVector.vectorResource(R.drawable.symbol_photo_slash_24),
    onCheckChanged = onCheckedChange,
    modifier = modifier.testTag(ChatTextOnlyModeRowTestTags.ROW)
  )
}
