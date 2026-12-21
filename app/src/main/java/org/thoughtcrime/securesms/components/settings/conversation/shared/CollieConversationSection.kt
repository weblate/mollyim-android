/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.conversation.shared

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Previews
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Rows.TextAndLabel
import org.signal.core.ui.compose.Texts
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags
import org.signal.core.ui.R as CoreUiR

/**
 * Pure visibility model for the consolidated Collie section in conversation settings.
 */
internal data class CollieConversationSectionConfig(
  val showStarredMessages: Boolean = false,
  val showTextOnlyMode: Boolean = false,
  val showTextFilters: Boolean = false,
  val showTimerNoticeRetention: Boolean = false,
  val showInlineTranslation: Boolean = false,
  val showCallPermission: Boolean = false,
  val showGroupHub: Boolean = false
) {
  val isVisible: Boolean
    get() = showStarredMessages ||
      showTextOnlyMode ||
      showTextFilters ||
      showTimerNoticeRetention ||
      showInlineTranslation ||
      showCallPermission ||
      showGroupHub

  companion object {
    fun resolve(
      starredMessagesEnabled: Boolean,
      canConfigureCollieOverrides: Boolean,
      isDeprecatedOrUnregistered: Boolean = false,
      hasInlineTranslation: Boolean = false,
      hasCallPermission: Boolean = false,
      canOpenGroupHub: Boolean = false,
      hasGroupHubAction: Boolean = false,
      textOnlyModeFlag: Boolean = CollieFlags.textOnlyMode,
      textFiltersFlag: Boolean = CollieFlags.textFilters,
      eventRetentionFlag: Boolean = CollieFlags.eventRetention,
      inlineTranslationFlag: Boolean = CollieFlags.inlineTranslation,
      callSafetyFlag: Boolean = CollieFlags.callSafety,
      groupHubsFlag: Boolean = CollieFlags.groupHubs
    ): CollieConversationSectionConfig {
      return CollieConversationSectionConfig(
        showStarredMessages = starredMessagesEnabled,
        showTextOnlyMode = canConfigureCollieOverrides && textOnlyModeFlag,
        showTextFilters = canConfigureCollieOverrides && textFiltersFlag,
        showTimerNoticeRetention = canConfigureCollieOverrides && eventRetentionFlag,
        showInlineTranslation = hasInlineTranslation && canConfigureCollieOverrides && !isDeprecatedOrUnregistered && inlineTranslationFlag,
        showCallPermission = hasCallPermission && canConfigureCollieOverrides && callSafetyFlag,
        showGroupHub = hasGroupHubAction && canOpenGroupHub && groupHubsFlag
      )
    }
  }
}

/**
 * Consolidated Collie section for conversation settings screens.
 *
 * Emits nothing (no divider, header, or footer) unless at least one Collie row is actually visible.
 */
internal fun LazyListScope.collieConversationSection(
  recipientId: Long,
  starredMessagesEnabled: Boolean,
  starredMessagesCount: Int,
  onStarredMessagesClick: () -> Unit,
  canConfigureCollieOverrides: Boolean,
  isDeprecatedOrUnregistered: Boolean = false,
  inlineTranslation: (@Composable () -> Unit)? = null,
  callPermissionContent: (@Composable () -> Unit)? = null,
  canOpenGroupHub: Boolean = false,
  groupHubRoomCount: Int = 0,
  onGroupHubClick: (() -> Unit)? = null
) {
  val config = CollieConversationSectionConfig.resolve(
    starredMessagesEnabled = starredMessagesEnabled,
    canConfigureCollieOverrides = canConfigureCollieOverrides,
    isDeprecatedOrUnregistered = isDeprecatedOrUnregistered,
    hasInlineTranslation = inlineTranslation != null,
    hasCallPermission = callPermissionContent != null,
    canOpenGroupHub = canOpenGroupHub,
    hasGroupHubAction = onGroupHubClick != null
  )

  if (!config.isVisible) {
    return
  }

  item { Dividers.Default() }

  item {
    Texts.SectionHeader(text = stringResource(R.string.ConversationSettings__collie_section_title))
  }

  if (config.showStarredMessages) {
    item {
      StarredMessagesRow(
        count = starredMessagesCount,
        onClick = onStarredMessagesClick
      )
    }
  }

  if (config.showTextOnlyMode) {
    item {
      ChatTextOnlyModeRow(recipientId)
    }
  }

  if (config.showTextFilters) {
    item {
      ChatTextFiltersRow(recipientId)
    }
  }

  if (config.showTimerNoticeRetention) {
    item {
      TimerNoticeRetentionRow(recipientId)
    }
  }

  if (config.showInlineTranslation && inlineTranslation != null) {
    item {
      inlineTranslation()
    }
  }

  if (config.showCallPermission && callPermissionContent != null) {
    item {
      callPermissionContent()
    }
  }

  if (config.showGroupHub && onGroupHubClick != null) {
    item {
      GroupHubRow(
        roomCount = groupHubRoomCount,
        onClick = onGroupHubClick
      )
    }
  }

  item {
    CollieConversationSectionFooter()
  }
}

@Composable
internal fun GroupHubRow(
  roomCount: Int,
  onClick: () -> Unit,
  modifier: Modifier = Modifier
) {
  val subtitle = if (roomCount > 0) {
    pluralStringResource(R.plurals.GroupHub__linked_rooms_subtitle, roomCount, roomCount)
  } else {
    stringResource(R.string.GroupHub__unconfigured_subtitle)
  }

  Rows.TextRow(
    text = {
      TextAndLabel(
        text = stringResource(R.string.GroupHub__for_general).asCollieSettingTitle(),
        label = AnnotatedString(subtitle)
      )
    },
    icon = {
      Icon(
        painter = painterResource(R.drawable.symbol_group_24),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurface
      )
    },
    trailingIcon = if (roomCount > 0) {
      {
        Text(
          text = roomCount.toString(),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(start = 16.dp)
        )
      }
    } else {
      null
    },
    onClick = onClick,
    modifier = modifier
  )
}

@Composable
private fun CollieConversationSectionFooter(
  modifier: Modifier = Modifier
) {
  Text(
    text = stringResource(R.string.ConversationSettings__collie_section_footer),
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = modifier.padding(
      horizontal = dimensionResource(CoreUiR.dimen.gutter),
      vertical = 16.dp
    )
  )
}

@DayNightPreviews
@Composable
private fun GroupHubRowPreview() {
  Previews.Preview {
    Column {
      GroupHubRow(roomCount = 0, onClick = {})
      GroupHubRow(roomCount = 1, onClick = {})
      GroupHubRow(roomCount = 3, onClick = {})
      CollieConversationSectionFooter()
    }
  }
}
