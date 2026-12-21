/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app.backups.local

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.local.BackupMediaSelection

@Composable
internal fun BackupMediaSelectionDialog(
  onDismiss: () -> Unit,
  onConfirm: (BackupMediaSelection) -> Unit,
  submitting: Boolean = false,
  canConfirm: Boolean = true,
  errorMessage: Int? = null
) {
  var mask by rememberSaveable { mutableIntStateOf(BackupMediaSelection.ALL.mask) }
  val selection = BackupMediaSelection.fromMask(mask)

  AlertDialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(dismissOnBackPress = !submitting, dismissOnClickOutside = !submitting),
    title = { Text(stringResource(R.string.BackupMediaSelection__title)) },
    text = {
      Column(Modifier.verticalScroll(rememberScrollState())) {
        Text(
          text = stringResource(R.string.BackupMediaSelection__description),
          modifier = Modifier.padding(bottom = 8.dp)
        )
        BackupMediaSelection.Category.entries.forEach { category ->
          val label = when (category) {
            BackupMediaSelection.Category.PHOTOS -> R.string.BackupMediaSelection__photos
            BackupMediaSelection.Category.VIDEOS -> R.string.BackupMediaSelection__videos
            BackupMediaSelection.Category.AUDIO -> R.string.BackupMediaSelection__audio
            BackupMediaSelection.Category.FILES -> R.string.BackupMediaSelection__files
          }
          val checked = category in selection
          Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
              .toggleable(value = checked, enabled = !submitting, role = Role.Checkbox, onValueChange = { mask = selection.toggle(category).mask }),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            Checkbox(checked = checked, onCheckedChange = null)
            Text(stringResource(label))
          }
        }
        if (mask == 0) {
          Text(stringResource(R.string.BackupMediaSelection__none_selected))
        }
        errorMessage?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
      }
    },
    confirmButton = {
      TextButton(onClick = { onConfirm(selection) }, enabled = canConfirm && !submitting) {
        Text(stringResource(if (submitting) R.string.BackupMediaSelection__queueing else R.string.BackupsPreferenceFragment__create_backup))
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss, enabled = !submitting) {
        Text(stringResource(android.R.string.cancel))
      }
    }
  )
}
