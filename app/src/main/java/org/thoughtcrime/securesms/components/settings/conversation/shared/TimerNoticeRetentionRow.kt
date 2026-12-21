/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.conversation.shared

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.signal.appsettings.asCollieSettingTitle
import org.signal.appsettings.collie.CollieSegmentedOption
import org.signal.appsettings.collie.CollieSegmentedSettingRow
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.signal.core.ui.R as CoreUiR

object TimerNoticeRetentionTestTags {
  const val ROW = "collie-timer-notice-retention"
  const val DEFAULT = "collie-timer-notice-retention-default"
  const val KEEP = "collie-timer-notice-retention-keep"
  const val EXPIRE = "collie-timer-notice-retention-expire"
}

@Composable
internal fun TimerNoticeRetentionRow(recipientId: Long) {
  if (!CollieFlags.eventRetention) return
  var selectedOverride by remember(recipientId) { mutableStateOf(SignalStore.settings.getExpireTimerNoticesOverride(recipientId)) }
  val deviceDefaultExpires = SignalStore.settings.expireTimerNotices

  TimerNoticeRetentionRowContent(
    selectedOverride = selectedOverride,
    deviceDefaultExpires = deviceDefaultExpires,
    onOverrideSelected = { value ->
      SignalStore.settings.setExpireTimerNoticesOverride(recipientId, value)
      selectedOverride = value
    }
  )
}

@Composable
internal fun TimerNoticeRetentionRowContent(
  selectedOverride: Boolean?,
  deviceDefaultExpires: Boolean,
  onOverrideSelected: (Boolean?) -> Unit,
  modifier: Modifier = Modifier
) {
  val keepLabel = stringResource(R.string.TimerNoticeRetention__keep)
  val expireLabel = stringResource(R.string.TimerNoticeRetention__expire)
  val defaultSummary = stringResource(
    R.string.TimerNoticeRetention__device_default_summary,
    if (deviceDefaultExpires) expireLabel else keepLabel
  )
  val subtitle = when (selectedOverride) {
    null -> defaultSummary
    false -> keepLabel
    true -> expireLabel
  }
  val selectedValue = when (selectedOverride) {
    null -> "default"
    false -> "keep"
    true -> "expire"
  }

  Column(modifier = modifier) {
    CollieSegmentedSettingRow(
      title = stringResource(R.string.TimerNoticeRetention__title).asCollieSettingTitle(),
      subtitle = AnnotatedString(subtitle),
      options = listOf(
        CollieSegmentedOption(
          value = "default",
          label = stringResource(R.string.TimerNoticeRetention__device_default_short),
          contentDescription = defaultSummary,
          testTag = TimerNoticeRetentionTestTags.DEFAULT
        ),
        CollieSegmentedOption(
          value = "keep",
          label = stringResource(R.string.TimerNoticeRetention__keep_short),
          contentDescription = keepLabel,
          testTag = TimerNoticeRetentionTestTags.KEEP
        ),
        CollieSegmentedOption(
          value = "expire",
          label = stringResource(R.string.TimerNoticeRetention__expire_short),
          contentDescription = expireLabel,
          testTag = TimerNoticeRetentionTestTags.EXPIRE
        )
      ),
      selectedValue = selectedValue,
      onSelected = { value ->
        onOverrideSelected(
          when (value) {
            "keep" -> false
            "expire" -> true
            else -> null
          }
        )
      },
      modifier = Modifier.testTag(TimerNoticeRetentionTestTags.ROW)
    )

    Text(
      text = stringResource(R.string.TimerNoticeRetention__description),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(
        start = dimensionResource(CoreUiR.dimen.gutter),
        end = dimensionResource(CoreUiR.dimen.gutter),
        top = 4.dp,
        bottom = 16.dp
      )
    )
  }
}
