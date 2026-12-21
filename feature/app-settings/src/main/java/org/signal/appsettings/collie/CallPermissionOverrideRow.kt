/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import org.signal.appsettings.R
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.Rows

/** The choices are explicit; displaying the current default never converts INHERIT into a stored exception. */
@Composable
fun CallPermissionOverrideRow(
  state: CallPermissionOverrideState,
  onSelected: (CallPermissionChoice) -> Unit,
  onErrorDismissed: () -> Unit,
  onRetry: () -> Unit,
  modifier: Modifier = Modifier
) {
  val allow = stringResource(if (state.group) R.string.CollieCalls__allow_group else R.string.CollieCalls__allow_incoming)
  val block = stringResource(if (state.group) R.string.CollieCalls__block_group else R.string.CollieCalls__block_incoming)
  val inherited = stringResource(R.string.CollieCalls__inherit_summary, if (state.defaultAllowsCalls) allow else block)

  val title = stringResource(if (state.group) R.string.CollieCalls__groups else R.string.CollieCalls__incoming)
  val subtitle = when (state.choice) {
    CallPermissionChoice.INHERIT -> inherited
    CallPermissionChoice.ALLOW -> allow
    CallPermissionChoice.BLOCK -> block
  }

  CollieSegmentedSettingRow(
    title = title.asCollieSettingTitle(),
    subtitle = AnnotatedString(subtitle),
    options = listOf(
      CollieSegmentedOption(
        value = CallPermissionChoice.INHERIT.name,
        label = stringResource(R.string.CollieCalls__default_short),
        contentDescription = inherited,
        testTag = CallsSettingsTestTags.OVERRIDE_INHERIT
      ),
      CollieSegmentedOption(
        value = CallPermissionChoice.ALLOW.name,
        label = stringResource(R.string.CollieCalls__allow_short),
        contentDescription = allow,
        testTag = CallsSettingsTestTags.OVERRIDE_ALLOW
      ),
      CollieSegmentedOption(
        value = CallPermissionChoice.BLOCK.name,
        label = stringResource(R.string.CollieCalls__block_short),
        contentDescription = block,
        testTag = CallsSettingsTestTags.OVERRIDE_BLOCK
      )
    ),
    selectedValue = state.choice.name,
    enabled = state.available && !state.loading && !state.saving && !state.allCallingDisabled,
    onSelected = { onSelected(CallPermissionChoice.valueOf(it)) },
    modifier = modifier.testTag(CallsSettingsTestTags.OVERRIDE)
  )
  CallPermissionDescription(
    stringResource(
      when {
        state.loading -> R.string.CollieCalls__loading
        !state.available -> R.string.CollieCalls__unavailable
        state.allCallingDisabled -> R.string.CollieCalls__all_disabled
        state.saving -> R.string.CollieCalls__saving
        state.group -> R.string.CollieCalls__group_override_description
        else -> R.string.CollieCalls__direct_override_description
      }
    )
  )
  if (!state.loading && !state.available) {
    Rows.TextRow(
      text = stringResource(R.string.CollieCalls__try_again),
      enabled = !state.saving,
      onClick = onRetry
    )
  }
  CallPermissionSaveError(state.saveFailed, onErrorDismissed)
}
