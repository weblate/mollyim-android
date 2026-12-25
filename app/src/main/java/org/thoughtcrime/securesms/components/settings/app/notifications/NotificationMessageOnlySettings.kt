/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.Rows
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags
import org.signal.appsettings.R as AppSettingsR

internal fun LazyListScope.notificationPrivacyItems(
  state: MessageNotificationsState,
  callbacks: NotificationsSettingsCallbacks
) {
  item {
    val baseLabels = stringArrayResource(AppSettingsR.array.pref_notification_privacy_entries)
    val baseValues = stringArrayResource(AppSettingsR.array.pref_notification_privacy_values)
    val messageOnlyLabel = stringResource(R.string.CollieNotificationPrivacy__message_only)
    val (privacyLabels, privacyValues) = remember(baseLabels, baseValues, messageOnlyLabel) {
      if (CollieFlags.notificationMessageOnly) {
        val insertAt = baseValues.indexOf("none").let { if (it >= 0) it else baseValues.size }
        val labels = baseLabels.toMutableList().apply { add(insertAt, messageOnlyLabel) }.toTypedArray()
        val values = baseValues.toMutableList().apply { add(insertAt, "message") }.toTypedArray()
        labels to values
      } else {
        baseLabels to baseValues
      }
    }
    Rows.RadioListRow(
      text = stringResource(AppSettingsR.string.preferences_notifications__show),
      labels = privacyLabels,
      values = privacyValues,
      selectedValue = state.messagePrivacy,
      enabled = state.notificationsEnabled,
      onSelected = callbacks::setMessageNotificationPrivacy
    )
  }

  if (CollieFlags.notificationMessageOnly && state.messagePrivacy == "message") {
    item {
      Rows.ToggleRow(
        text = stringResource(R.string.CollieNotificationPrivacy__redact_mentions_title).asCollieSettingTitle(),
        label = AnnotatedString(stringResource(R.string.CollieNotificationPrivacy__redact_mentions_summary)),
        checked = state.redactNotificationMentions,
        enabled = state.notificationsEnabled,
        onCheckChanged = callbacks::setRedactNotificationMentions
      )
    }
  }
}
