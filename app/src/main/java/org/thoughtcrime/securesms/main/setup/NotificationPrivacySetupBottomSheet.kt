/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.main.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentManager
import org.signal.appsettings.R as AppSettingsR
import org.signal.core.ui.BottomSheetUtil
import org.signal.core.ui.compose.BottomSheets
import org.signal.core.ui.compose.ComposeBottomSheetDialogFragment
import org.signal.core.ui.compose.Rows
import org.signal.core.util.concurrent.SignalExecutors
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.preferences.widgets.NotificationPrivacyPreference

/**
 * Inline picker for notification content privacy opened from Finish Setup so new users can confirm or tighten what
 * appears on their lock screen without leaving the checklist.
 */
class NotificationPrivacySetupBottomSheet : ComposeBottomSheetDialogFragment() {

  override val hasScrollingContent: Boolean = true
  override val peekHeightPercentage: Float = 0.85f

  companion object {
    private const val TAG = "NotificationPrivacySetupBottomSheet"

    @JvmStatic
    fun show(fragmentManager: FragmentManager) {
      if (fragmentManager.findFragmentByTag(TAG) == null) {
        BottomSheetUtil.show(fragmentManager, TAG, NotificationPrivacySetupBottomSheet())
      }
    }
  }

  @Composable
  override fun SheetContent() {
    var selected by rememberSaveable { mutableStateOf(SignalStore.settings.messageNotificationsPrivacy.toString()) }
    var redactMentions by rememberSaveable { mutableStateOf(SignalStore.settings.redactNotificationMentions) }

    NotificationPrivacySetupSheetContent(
      selected = selected,
      redactMentions = redactMentions,
      showMessageOnlyOption = CollieFlags.notificationMessageOnly,
      onSelect = { selected = it },
      onRedactMentionsChanged = { redactMentions = it },
      onConfirm = {
        if (CollieFlags.notificationMessageOnly && selected == "message") {
          SignalStore.settings.redactNotificationMentions = redactMentions
        }
        SignalStore.settings.messageNotificationsPrivacy = NotificationPrivacyPreference(selected)
        SignalStore.collieSetup.notificationPrivacyChosen = true
        SetupStatusRepository.refresh()
        SignalExecutors.BOUNDED.execute { AppDependencies.messageNotifier.updateNotification(AppDependencies.application) }
        dismissAllowingStateLoss()
      }
    )
  }
}

private data class PrivacyOption(
  val value: String,
  val titleRes: Int,
  val summaryRes: Int
)

@Composable
internal fun NotificationPrivacySetupSheetContent(
  selected: String,
  redactMentions: Boolean,
  showMessageOnlyOption: Boolean,
  onSelect: (String) -> Unit,
  onRedactMentionsChanged: (Boolean) -> Unit,
  onConfirm: () -> Unit
) {
  val options = buildList {
    add(PrivacyOption("all", AppSettingsR.string.arrays__name_and_message, R.string.CollieSetup__notification_privacy_all_summary))
    add(PrivacyOption("contact", AppSettingsR.string.arrays__name_only, R.string.CollieSetup__notification_privacy_contact_summary))
    if (showMessageOnlyOption) {
      add(PrivacyOption("message", R.string.CollieNotificationPrivacy__message_only, R.string.CollieSetup__notification_privacy_message_summary))
    }
    add(PrivacyOption("none", AppSettingsR.string.arrays__no_name_or_message, R.string.CollieSetup__notification_privacy_none_summary))
  }

  Column(
    horizontalAlignment = Alignment.CenterHorizontally,
    modifier = Modifier
      .fillMaxWidth()
      .verticalScroll(rememberScrollState())
      .padding(bottom = 24.dp)
  ) {
    BottomSheets.Handle()

    Column(
      verticalArrangement = Arrangement.spacedBy(6.dp),
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 24.dp, vertical = 8.dp)
    ) {
      Text(
        text = stringResource(R.string.CollieSetup__notification_privacy_title),
        style = MaterialTheme.typography.titleLarge
      )
      Text(
        text = stringResource(R.string.CollieSetup__notification_privacy_sheet_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
    }

    Spacer(modifier = Modifier.height(4.dp))

    options.forEach { option ->
      val isSelected = selected == option.value
      Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
          .fillMaxWidth()
          .selectable(selected = isSelected, role = Role.RadioButton, onClick = { onSelect(option.value) })
          .padding(horizontal = 24.dp, vertical = 12.dp)
      ) {
        RadioButton(selected = isSelected, onClick = null)
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = stringResource(option.titleRes),
            style = MaterialTheme.typography.bodyLarge
          )
          Text(
            text = stringResource(option.summaryRes),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
          )
        }
      }
    }

    if (showMessageOnlyOption && selected == "message") {
      Rows.ToggleRow(
        text = AnnotatedString(stringResource(R.string.CollieNotificationPrivacy__redact_mentions_title)),
        label = AnnotatedString(stringResource(R.string.CollieNotificationPrivacy__redact_mentions_summary)),
        checked = redactMentions,
        onCheckChanged = onRedactMentionsChanged
      )
    }

    Spacer(modifier = Modifier.height(12.dp))

    Button(
      onClick = onConfirm,
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 24.dp)
    ) {
      Text(text = stringResource(R.string.CollieSetup__notification_privacy_done))
    }
  }
}
