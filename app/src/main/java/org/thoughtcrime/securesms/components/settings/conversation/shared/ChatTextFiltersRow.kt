/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.conversation.shared

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Rows.TextAndLabel
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.TextFiltersDialog
import org.thoughtcrime.securesms.conversation.v2.data.ConversationTextFilters
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore

@VisibleForTesting
internal object ChatTextFiltersRowTestTags {
  const val ROW = "chat-text-filters-row"
  const val STATUS = "chat-text-filters-status"
}

@Composable
internal fun ChatTextFiltersRow(
  recipientId: Long,
  modifier: Modifier = Modifier
) {
  if (!CollieFlags.textFilters) return
  val initialRules = remember(recipientId) { SignalStore.settings.getChatTextFilters(recipientId) }
  val inheritedRules = remember(recipientId) { SignalStore.settings.globalTextFilters }

  ChatTextFiltersRowContent(
    stateKey = recipientId,
    initialRules = initialRules,
    onSaveRules = { SignalStore.settings.setChatTextFilters(recipientId, it) },
    inheritedRules = inheritedRules,
    modifier = modifier
  )
}

@VisibleForTesting
@Composable
internal fun ChatTextFiltersRowContent(
  stateKey: Any,
  initialRules: String,
  onSaveRules: (String) -> Unit,
  inheritedRules: String = "",
  modifier: Modifier = Modifier
) {
  var rules by remember(stateKey, initialRules) { mutableStateOf(initialRules) }
  var editing by rememberSaveable(stateKey) { mutableStateOf(false) }
  val activeRuleCount = remember(rules) { ConversationTextFilters.ruleCount(rules) }
  val statusText = if (activeRuleCount > 0) {
    pluralStringResource(R.plurals.ChatTextFiltersRow__active_count, activeRuleCount, activeRuleCount)
  } else {
    stringResource(R.string.ChatTextFiltersRow__off)
  }

  Rows.TextRow(
    text = {
      TextAndLabel(
        text = stringResource(R.string.TextFiltersDialog__title).asCollieSettingTitle(),
        label = AnnotatedString(stringResource(R.string.ChatTextFiltersRow__description))
      )
    },
    icon = {
      Icon(
        painter = painterResource(R.drawable.symbol_filter_24),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurface
      )
    },
    trailingIcon = {
      Text(
        text = statusText,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
          .padding(start = 16.dp)
          .testTag(ChatTextFiltersRowTestTags.STATUS)
      )
    },
    onClick = { editing = true },
    modifier = modifier.testTag(ChatTextFiltersRowTestTags.ROW)
  )

  if (editing) {
    TextFiltersDialog(
      initialRules = rules,
      inheritedRules = inheritedRules,
      onSave = { updated ->
        onSaveRules(updated)
        rules = updated
        editing = false
      },
      onDismiss = { editing = false }
    )
  }
}
