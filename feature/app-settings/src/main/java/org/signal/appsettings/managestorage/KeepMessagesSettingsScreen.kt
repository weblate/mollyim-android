/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.managestorage

import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.PreviewWrapper
import org.signal.appsettings.R
import org.signal.appsettings.appSettingsScreen
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.models.storage.KeepMessagesDuration
import org.signal.core.ui.compose.DayNightPreviews
import org.signal.core.ui.compose.Dialogs
import org.signal.core.ui.compose.Rows
import org.signal.core.ui.compose.Rows.TextAndLabel
import org.signal.core.ui.compose.Scaffolds
import org.signal.core.ui.compose.SignalIcons
import org.signal.core.ui.compose.SignalPreviewWrapper
import org.signal.core.ui.compose.requestFocusWhenReady
import org.signal.core.ui.R as CoreUiR
import java.text.NumberFormat

@VisibleForTesting
object KeepMessagesSettingsTestTags {
  const val SCROLLER = "scroller"
  const val ROW_DURATION_PREFIX = "row-duration-"
  const val DIALOG_CONFIRM_DURATION = "dialog-confirm-duration"
}

/**
 * Lets the user pick how long messages are kept before they're automatically deleted.
 */
@Composable
fun KeepMessagesSettingsScreen(
  state: KeepMessagesSettingsState,
  onEvent: (KeepMessagesSettingsEvent) -> Unit,
  modifier: Modifier = Modifier
) {
  var editingCustomDays by rememberSaveable { mutableStateOf(false) }
  val customSelection = state.selection as? KeepMessagesDuration.Custom

  Scaffolds.Settings(
    title = stringResource(R.string.preferences__keep_messages),
    onNavigationClick = { onEvent(KeepMessagesSettingsEvent.NavigateBackClicked) },
    navigationIcon = SignalIcons.ArrowStart.imageVector,
    navigationContentDescription = stringResource(CoreUiR.string.CloseButton__content_description),
    modifier = modifier
  ) { contentPadding ->
    Column(
      modifier = Modifier
        .padding(contentPadding)
        .verticalScroll(rememberScrollState())
        .appSettingsScreen()
        .testTag(KeepMessagesSettingsTestTags.SCROLLER)
    ) {
      KeepMessagesDuration.entries.forEach { duration ->
        Rows.RadioRow(
          text = duration.label(),
          selected = duration == state.selection,
          modifier = Modifier
            .clickable { onEvent(KeepMessagesSettingsEvent.DurationSelected(duration)) }
            .testTag(KeepMessagesSettingsTestTags.ROW_DURATION_PREFIX + duration.name)
        )
      }

      if (state.allowCustomDuration) {
        Rows.RadioRow(
          selected = customSelection != null,
          content = {
            TextAndLabel(
              text = (customSelection?.label() ?: stringResource(R.string.preferences_storage__custom_retention)).asCollieSettingTitle()
            )
          },
          modifier = Modifier.clickable { editingCustomDays = true }
        )
      }

      ChatLimitWarning(text = stringResource(R.string.ManageStorageSettingsFragment_keep_messages_duration_warning))
    }
  }

  if (state.allowCustomDuration && editingCustomDays) {
    CustomDurationDialog(
      currentDays = customSelection?.days,
      onDismiss = { editingCustomDays = false },
      onApply = { days ->
        editingCustomDays = false
        onEvent(KeepMessagesSettingsEvent.DurationSelected(KeepMessagesDuration.Custom(days)))
      }
    )
  }

  when (val dialog = state.dialog) {
    KeepMessagesSettingsState.Dialog.None -> Unit
    is KeepMessagesSettingsState.Dialog.ConfirmDuration -> ConfirmDurationDialog(dialog = dialog, onEvent = onEvent)
  }
}

@Composable
private fun CustomDurationDialog(currentDays: Int?, onDismiss: () -> Unit, onApply: (Int) -> Unit) {
  var input by rememberSaveable { mutableStateOf(currentDays?.toString().orEmpty()) }
  val parsedLong = input.toLongOrNull()
  val days = parsedLong?.takeIf { it in 1L..KeepMessagesDuration.MAX_CUSTOM_DAYS.toLong() }?.toInt()
  val tooLarge = input.isNotEmpty() && days == null && (
    (parsedLong != null && parsedLong > KeepMessagesDuration.MAX_CUSTOM_DAYS) ||
      (parsedLong == null && input.all { it.isDigit() })
    )
  val invalidInput = input.isNotEmpty() && days == null
  val formattedMaxDays = remember { NumberFormat.getInstance().format(KeepMessagesDuration.MAX_CUSTOM_DAYS) }
  val focusRequester = remember { FocusRequester() }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.preferences_storage__custom_retention)) },
    text = {
      OutlinedTextField(
        value = input,
        onValueChange = { input = it },
        label = { Text(stringResource(R.string.preferences_storage__retention_days)) },
        keyboardOptions = KeyboardOptions(
          keyboardType = KeyboardType.Number,
          imeAction = ImeAction.Done
        ),
        keyboardActions = KeyboardActions(onDone = { days?.let(onApply) }),
        singleLine = true,
        isError = invalidInput,
        supportingText = {
          when {
            tooLarge -> Text(stringResource(R.string.preferences_storage__retention_days_too_large, formattedMaxDays))
            invalidInput -> Text(stringResource(R.string.preferences_storage__invalid_retention_days))
          }
        },
        modifier = Modifier.focusRequester(focusRequester)
      )

      LaunchedEffect(Unit) {
        focusRequester.requestFocusWhenReady()
      }
    },
    confirmButton = {
      TextButton(onClick = { days?.let(onApply) }, enabled = days != null) {
        Text(stringResource(android.R.string.ok))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
    }
  )
}

@Composable
private fun ConfirmDurationDialog(
  dialog: KeepMessagesSettingsState.Dialog.ConfirmDuration,
  onEvent: (KeepMessagesSettingsEvent) -> Unit
) {
  val deletionWarning = stringResource(
    R.string.preferences_storage__this_will_permanently_delete_all_message_history_and_media,
    dialog.duration.label()
  )
  val linkedDeviceWarning = stringResource(R.string.preferences_storage__linked_device_retention_warning)

  Dialogs.SimpleAlertDialog(
    title = stringResource(R.string.preferences_storage__delete_older_messages),
    body = "$deletionWarning $linkedDeviceWarning",
    confirm = stringResource(R.string.preferences_storage__delete),
    confirmColor = MaterialTheme.colorScheme.error,
    dismiss = stringResource(android.R.string.cancel),
    onConfirm = { onEvent(KeepMessagesSettingsEvent.DurationConfirmed) },
    onDeny = { onEvent(KeepMessagesSettingsEvent.DialogDismissed) },
    onDismissRequest = { onEvent(KeepMessagesSettingsEvent.DialogDismissed) },
    modifier = Modifier.testTag(KeepMessagesSettingsTestTags.DIALOG_CONFIRM_DURATION)
  )
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun KeepMessagesSettingsScreenPreview() {
  KeepMessagesSettingsScreen(state = KeepMessagesSettingsState(selection = KeepMessagesDuration.ONE_YEAR), onEvent = {})
}

@PreviewWrapper(SignalPreviewWrapper::class)
@DayNightPreviews
@Composable
private fun KeepMessagesSettingsScreenConfirmPreview() {
  KeepMessagesSettingsScreen(
    state = KeepMessagesSettingsState(dialog = KeepMessagesSettingsState.Dialog.ConfirmDuration(KeepMessagesDuration.THIRTY_DAYS)),
    onEvent = {}
  )
}
