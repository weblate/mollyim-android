/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.core.ui.compose

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A toggleable row pairing [content] with a [Checkbox].
 *
 * Material 3 removes the 48dp minimum touch-target padding from `Checkbox(onCheckedChange = null)`, leaving an 18dp
 * box. This row restores the 48dp minimum row height and enforces explicit horizontal spacing between the checkbox
 * and its text. Settings rows default to [trailingCheckbox] = `true`; dialog pickers may pass `false` for a leading box.
 */
@Composable
fun CollieCheckboxRow(
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
  enabled: Boolean = true,
  trailingCheckbox: Boolean = true,
  minHeight: Dp = 48.dp,
  horizontalSpacing: Dp = 16.dp,
  contentSpacing: Dp = 2.dp,
  contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
  content: @Composable ColumnScope.() -> Unit
) {
  Row(
    modifier = modifier
      .fillMaxWidth()
      .heightIn(min = minHeight)
      .toggleable(
        value = checked,
        enabled = enabled,
        role = Role.Checkbox,
        onValueChange = onCheckedChange
      )
      .padding(contentPadding),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(horizontalSpacing)
  ) {
    if (!trailingCheckbox) {
      Checkbox(
        checked = checked,
        onCheckedChange = null,
        enabled = enabled
      )
    }
    Column(
      modifier = Modifier.weight(1f),
      verticalArrangement = Arrangement.spacedBy(contentSpacing),
      content = content
    )
    if (trailingCheckbox) {
      Checkbox(
        checked = checked,
        onCheckedChange = null,
        enabled = enabled
      )
    }
  }
}
