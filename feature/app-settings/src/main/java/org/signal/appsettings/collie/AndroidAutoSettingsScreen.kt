/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.tooling.preview.PreviewWrapper
import androidx.compose.ui.unit.dp
import org.signal.appsettings.AppSettingsLazyColumn
import org.signal.appsettings.R
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dividers
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.compose.Texts
import org.signal.core.ui.compose.horizontalGutters

enum class AndroidAutoVisibilityChoice {
  HIDE_DETAILS,
  SENDER_ONLY,
  NAME_AND_MESSAGE
}

enum class AndroidAutoConnectionStatus {
  CONNECTED,
  DISCONNECTED,
  UNAVAILABLE,
  INDETERMINATE
}

data class AndroidAutoSettingsState(
  val connectionStatus: AndroidAutoConnectionStatus = AndroidAutoConnectionStatus.DISCONNECTED,
  val visibilityChoice: AndroidAutoVisibilityChoice = AndroidAutoVisibilityChoice.HIDE_DETAILS,
  val accountDisclosureConsent: Boolean = false,
  val allowVoiceReplies: Boolean = true,
  val hasLinkedDevices: Boolean = false,
  val excludeDisappearing: Boolean = true,
  val excludeViewOnce: Boolean = true,
  val excludeArchived: Boolean = true,
  val excludeMessageRequests: Boolean = true,
  val alwaysWithholdExcluded: Boolean = false,
  val suppressWatchBridgingForExcluded: Boolean = true,
  val showCallSettingsButton: Boolean = true
)

@VisibleForTesting
object AndroidAutoSettingsTestTags {
  const val SCROLLER = "collie-android-auto-scroller"
  const val DISCLOSURE_CARD = "collie-android-auto-disclosure"
  const val STATUS_ROW = "collie-android-auto-status"
  const val MODE_HIDE = "collie-android-auto-mode-hide"
  const val MODE_SENDER = "collie-android-auto-mode-sender"
  const val MODE_FULL = "collie-android-auto-mode-full"
  const val ALLOW_REPLIES = "collie-android-auto-allow-replies"
  const val PRIVACY_OPTIONS = "collie-android-auto-privacy-options"
  const val EXCLUDE_DISAPPEARING = "collie-android-auto-exclude-disappearing"
  const val EXCLUDE_VIEW_ONCE = "collie-android-auto-exclude-view-once"
  const val EXCLUDE_ARCHIVED = "collie-android-auto-exclude-archived"
  const val EXCLUDE_REQUESTS = "collie-android-auto-exclude-requests"
  const val ALWAYS_WITHHOLD = "collie-android-auto-always-withhold"
  const val SUPPRESS_WATCH = "collie-android-auto-suppress-watch"
  const val CALLS_BUTTON = "collie-android-auto-calls-button"
}

@Composable
fun AndroidAutoSettingsScreen(
  state: AndroidAutoSettingsState,
  onVisibilitySelected: (AndroidAutoVisibilityChoice, Boolean) -> Unit,
  onAllowVoiceRepliesChanged: (Boolean) -> Unit,
  onExcludeDisappearingChanged: (Boolean) -> Unit,
  onExcludeViewOnceChanged: (Boolean) -> Unit,
  onExcludeArchivedChanged: (Boolean) -> Unit,
  onExcludeMessageRequestsChanged: (Boolean) -> Unit,
  onAlwaysWithholdChanged: (Boolean) -> Unit,
  onSuppressWatchBridgingChanged: (Boolean) -> Unit,
  onOpenVoiceActivityControls: () -> Unit,
  onOpenCallSettings: () -> Unit,
  onBack: () -> Unit
) {
  var privacyOptionsExpanded by rememberSaveable { mutableStateOf(false) }
  var pendingConsentChoice by remember { mutableStateOf<AndroidAutoVisibilityChoice?>(null) }

  pendingConsentChoice?.let { pendingChoice ->
    AlertDialog(
      onDismissRequest = { pendingConsentChoice = null },
      title = { Text(text = stringResource(R.string.AndroidAutoSettings__consent_dialog_title)) },
      text = { Text(text = stringResource(R.string.AndroidAutoSettings__disclosure_body)) },
      confirmButton = {
        TextButton(
          onClick = {
            pendingConsentChoice = null
            onVisibilitySelected(pendingChoice, true)
          }
        ) {
          Text(text = stringResource(R.string.AndroidAutoSettings__consent_dialog_confirm))
        }
      },
      dismissButton = {
        TextButton(onClick = { pendingConsentChoice = null }) {
          Text(text = stringResource(R.string.AndroidAutoSettings__consent_dialog_cancel))
        }
      }
    )
  }

  fun requestMode(choice: AndroidAutoVisibilityChoice) {
    if (choice == AndroidAutoVisibilityChoice.HIDE_DETAILS) {
      onVisibilitySelected(choice, false)
    } else if (state.accountDisclosureConsent) {
      onVisibilitySelected(choice, true)
    } else {
      pendingConsentChoice = choice
    }
  }

  val statusLabel = when (state.connectionStatus) {
    AndroidAutoConnectionStatus.CONNECTED -> stringResource(R.string.AndroidAutoSettings__status_connected)
    AndroidAutoConnectionStatus.DISCONNECTED -> stringResource(R.string.AndroidAutoSettings__status_disconnected)
    AndroidAutoConnectionStatus.UNAVAILABLE -> stringResource(R.string.AndroidAutoSettings__status_unavailable)
    AndroidAutoConnectionStatus.INDETERMINATE -> stringResource(R.string.AndroidAutoSettings__status_indeterminate)
  }

  Scaffolds.Settings(
    title = stringResource(R.string.AndroidAutoSettings__title),
    onNavigationClick = onBack,
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    navigationContentDescription = stringResource(R.string.AppSettingsScreen__go_back)
  ) { contentPadding ->
    AppSettingsLazyColumn(
      contentPadding = contentPadding,
      modifier = Modifier.testTag(AndroidAutoSettingsTestTags.SCROLLER)
    ) {
      item {
        Rows.TextRow(
          text = statusLabel,
          label = stringResource(R.string.AndroidAutoSettings__status_summary),
          modifier = Modifier.testTag(AndroidAutoSettingsTestTags.STATUS_ROW)
        )
      }

      item { Dividers.Default() }

      item {
        Texts.SectionHeader(text = stringResource(R.string.AndroidAutoSettings__section_while_connected))
      }

      item {
        Rows.RadioRow(
          selected = state.visibilityChoice == AndroidAutoVisibilityChoice.HIDE_DETAILS,
          text = stringResource(R.string.AndroidAutoSettings__mode_hide_details),
          label = stringResource(R.string.AndroidAutoSettings__mode_hide_details_summary),
          modifier = Modifier
            .clickable(role = Role.RadioButton) { requestMode(AndroidAutoVisibilityChoice.HIDE_DETAILS) }
            .testTag(AndroidAutoSettingsTestTags.MODE_HIDE)
        )
      }

      item {
        Rows.RadioRow(
          selected = state.visibilityChoice == AndroidAutoVisibilityChoice.SENDER_ONLY,
          text = stringResource(R.string.AndroidAutoSettings__mode_sender_only),
          label = stringResource(R.string.AndroidAutoSettings__mode_sender_only_summary),
          modifier = Modifier
            .clickable(role = Role.RadioButton) { requestMode(AndroidAutoVisibilityChoice.SENDER_ONLY) }
            .testTag(AndroidAutoSettingsTestTags.MODE_SENDER)
        )
      }

      item {
        Rows.RadioRow(
          selected = state.visibilityChoice == AndroidAutoVisibilityChoice.NAME_AND_MESSAGE,
          text = stringResource(R.string.AndroidAutoSettings__mode_name_and_message),
          label = stringResource(R.string.AndroidAutoSettings__mode_name_and_message_summary),
          modifier = Modifier
            .clickable(role = Role.RadioButton) { requestMode(AndroidAutoVisibilityChoice.NAME_AND_MESSAGE) }
            .testTag(AndroidAutoSettingsTestTags.MODE_FULL)
        )
      }

      if (state.visibilityChoice == AndroidAutoVisibilityChoice.NAME_AND_MESSAGE) {
        item {
          Rows.ToggleRow(
            checked = state.allowVoiceReplies,
            text = stringResource(R.string.AndroidAutoSettings__allow_voice_replies),
            label = stringResource(
              if (state.hasLinkedDevices) R.string.AndroidAutoSettings__linked_voice_replies_summary
              else R.string.AndroidAutoSettings__allow_voice_replies_summary
            ),
            onCheckChanged = onAllowVoiceRepliesChanged,
            modifier = Modifier.testTag(AndroidAutoSettingsTestTags.ALLOW_REPLIES)
          )
        }
      }

      item { Dividers.Default() }

      item {
        val defaults = state.excludeDisappearing && state.excludeViewOnce && state.excludeArchived &&
          state.excludeMessageRequests && !state.alwaysWithholdExcluded && state.suppressWatchBridgingForExcluded
        Rows.TextRow(
          text = stringResource(R.string.AndroidAutoSettings__privacy_options_title),
          label = stringResource(
            if (defaults) R.string.AndroidAutoSettings__privacy_options_default
            else R.string.AndroidAutoSettings__privacy_options_custom
          )
        )
        OutlinedButton(
          onClick = { privacyOptionsExpanded = !privacyOptionsExpanded },
          modifier = Modifier
            .horizontalGutters()
            .padding(bottom = 8.dp)
            .testTag(AndroidAutoSettingsTestTags.PRIVACY_OPTIONS)
        ) {
          Text(
            text = stringResource(
              if (privacyOptionsExpanded) R.string.AndroidAutoSettings__hide_privacy_options
              else R.string.AndroidAutoSettings__show_privacy_options
            )
          )
        }
      }

      if (privacyOptionsExpanded) {
        item {
          Texts.SectionHeader(text = stringResource(R.string.AndroidAutoSettings__section_sensitive_content))
        }

        item {
          Rows.ToggleRow(
            checked = state.excludeDisappearing,
            text = stringResource(R.string.AndroidAutoSettings__exclude_disappearing),
            label = stringResource(R.string.AndroidAutoSettings__exclude_disappearing_summary),
            onCheckChanged = onExcludeDisappearingChanged,
            modifier = Modifier.testTag(AndroidAutoSettingsTestTags.EXCLUDE_DISAPPEARING)
          )
        }

        item {
          Rows.ToggleRow(
            checked = state.excludeViewOnce,
            text = stringResource(R.string.AndroidAutoSettings__exclude_view_once),
            label = stringResource(R.string.AndroidAutoSettings__exclude_view_once_summary),
            onCheckChanged = onExcludeViewOnceChanged,
            modifier = Modifier.testTag(AndroidAutoSettingsTestTags.EXCLUDE_VIEW_ONCE)
          )
        }

        item {
          Rows.ToggleRow(
            checked = state.excludeArchived,
            text = stringResource(R.string.AndroidAutoSettings__exclude_archived),
            label = stringResource(R.string.AndroidAutoSettings__exclude_archived_summary),
            onCheckChanged = onExcludeArchivedChanged,
            modifier = Modifier.testTag(AndroidAutoSettingsTestTags.EXCLUDE_ARCHIVED)
          )
        }

        item {
          Rows.ToggleRow(
            checked = state.excludeMessageRequests,
            text = stringResource(R.string.AndroidAutoSettings__exclude_message_requests),
            label = stringResource(R.string.AndroidAutoSettings__exclude_message_requests_summary),
            onCheckChanged = onExcludeMessageRequestsChanged,
            modifier = Modifier.testTag(AndroidAutoSettingsTestTags.EXCLUDE_REQUESTS)
          )
        }

        item { Dividers.Default() }

        item {
          Texts.SectionHeader(text = stringResource(R.string.AndroidAutoSettings__section_timing_and_watches))
        }

        item {
          Rows.ToggleRow(
            checked = state.alwaysWithholdExcluded,
            text = stringResource(R.string.AndroidAutoSettings__always_withhold),
            label = stringResource(R.string.AndroidAutoSettings__always_withhold_summary),
            onCheckChanged = onAlwaysWithholdChanged,
            modifier = Modifier.testTag(AndroidAutoSettingsTestTags.ALWAYS_WITHHOLD)
          )
        }

        item {
          Rows.ToggleRow(
            checked = state.suppressWatchBridgingForExcluded,
            text = stringResource(R.string.AndroidAutoSettings__suppress_watch_bridging),
            label = stringResource(R.string.AndroidAutoSettings__suppress_watch_bridging_summary),
            onCheckChanged = onSuppressWatchBridgingChanged,
            modifier = Modifier.testTag(AndroidAutoSettingsTestTags.SUPPRESS_WATCH)
          )
        }

        item { Dividers.Default() }
      }

      item {
        OutlinedCard(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalGutters()
            .padding(top = 12.dp, bottom = 8.dp)
            .testTag(AndroidAutoSettingsTestTags.DISCLOSURE_CARD)
        ) {
          Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
          ) {
            Text(
              text = stringResource(R.string.AndroidAutoSettings__disclosure_title),
              style = MaterialTheme.typography.titleSmall
            )
            Text(
              text = stringResource(R.string.AndroidAutoSettings__disclosure_body),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            TextButton(onClick = onOpenVoiceActivityControls) {
              Text(
                text = stringResource(R.string.AndroidAutoSettings__voice_activity_link),
                textDecoration = TextDecoration.Underline
              )
            }
          }
        }
      }

      item {
        Texts.SectionHeader(text = stringResource(R.string.AndroidAutoSettings__section_lock_and_calls))
      }

      item {
        Rows.TextRow(
          text = stringResource(R.string.AndroidAutoSettings__locking_info_title),
          label = stringResource(R.string.AndroidAutoSettings__locking_info_summary)
        )
      }

      item {
        Rows.TextRow(
          text = stringResource(R.string.AndroidAutoSettings__calls_info_title),
          label = stringResource(R.string.AndroidAutoSettings__calls_info_summary)
        )
      }

      if (state.showCallSettingsButton) {
        item {
          OutlinedButton(
            onClick = onOpenCallSettings,
            modifier = Modifier
              .horizontalGutters()
              .padding(bottom = 8.dp)
              .testTag(AndroidAutoSettingsTestTags.CALLS_BUTTON)
          ) {
            Text(text = stringResource(R.string.AndroidAutoSettings__calls_settings_button))
          }
        }
      }

      item {
        Rows.TextRow(
          text = stringResource(R.string.AndroidAutoSettings__sideload_note_title),
          label = stringResource(R.string.AndroidAutoSettings__sideload_note_summary)
        )
      }
    }
  }
}

@DayNightPreviews
@PreviewWrapper(SignalPreviewWrapper::class)
@Composable
private fun AndroidAutoSettingsScreenPreview() {
  AndroidAutoSettingsScreen(
    state = AndroidAutoSettingsState(),
    onVisibilitySelected = { _, _ -> },
    onAllowVoiceRepliesChanged = {},
    onExcludeDisappearingChanged = {},
    onExcludeViewOnceChanged = {},
    onExcludeArchivedChanged = {},
    onExcludeMessageRequestsChanged = {},
    onAlwaysWithholdChanged = {},
    onSuppressWatchBridgingChanged = {},
    onOpenVoiceActivityControls = {},
    onOpenCallSettings = {},
    onBack = {}
  )
}
