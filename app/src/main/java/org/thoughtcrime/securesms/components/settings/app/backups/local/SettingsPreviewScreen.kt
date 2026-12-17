/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.backups.local

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.signal.appsettings.asCollieSettingTitle
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.backup.settings.SettingsChange
import org.thoughtcrime.securesms.backup.settings.SettingsPreview
import org.signal.core.ui.R as CoreUiR

internal class SettingsSelection(val preview: SettingsPreview) {
  val categories = preview.changes.groupBy { it.category }
  var selected by mutableStateOf(preview.changes.map { it.key }.toSet())
  var confirming by mutableStateOf(false)
  var expanded by mutableStateOf(
    if (preview.changes.size <= 4) {
      categories.keys.toSet()
    } else {
      val withWarnings = categories.filterValues { list -> list.any { it.warning != null } }.keys
      withWarnings.ifEmpty { setOfNotNull(categories.keys.firstOrNull()) }
    }
  )
}

@Composable
internal fun SettingsPreviewScreen(selection: SettingsSelection, onBack: () -> Unit, onApply: (Set<String>) -> Unit) {
  if (!CollieFlags.settingsBackup) return

  val selected = selection.selected
  val preview = selection.preview
  if (selection.confirming) {
    val back = { selection.confirming = false }
    BackHandler(onBack = back)
    val warnings = remember(selected) { preview.changes.filter { it.key in selected && it.warning != null } }
    ConfirmScreen(warnings, selected.size, preview.changes.size, back) { onApply(selected) }
    return
  }

  val empty = preview.changes.isEmpty()
  val allKeys = remember(preview.changes) { preview.changes.map { it.key }.toSet() }
  val allSelected = allKeys.isNotEmpty() && selected.size == allKeys.size
  BackupScreen(
    title = R.string.SettingsBackup__preview,
    onBack = onBack,
    action = if (empty) R.string.SettingsBackup__done else R.string.SettingsBackup__review_changes,
    onAction = { if (empty) onBack() else selection.confirming = true },
    enabled = empty || selected.isNotEmpty(),
    status = if (empty) null else stringResource(R.string.SettingsBackup__selected, selected.size, preview.changes.size)
  ) {
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          BackupHint(stringResource(if (empty) R.string.SettingsBackup__unchanged else R.string.SettingsBackup__preview_note))
          if (preview.skipped > 0) {
            BackupHint(stringResource(R.string.SettingsBackup__skipped_note, preview.skipped))
          }
        }
        if (preview.changes.size > 1) {
          TextButton(onClick = { selection.selected = if (allSelected) emptySet() else allKeys }) {
            Text(stringResource(if (allSelected) R.string.SettingsBackup__keep_all else R.string.SettingsBackup__select_all))
          }
        }
      }
    }
    selection.categories.forEach { (category, changes) ->
      item(key = "cat:$category") {
        val keys = remember(changes) { changes.map { it.key }.toSet() }
        val selectedCount = keys.count { it in selected }
        val state = when (selectedCount) {
          0 -> ToggleableState.Off
          keys.size -> ToggleableState.On
          else -> ToggleableState.Indeterminate
        }
        val isExpanded = category in selection.expanded
        BackupPanel {
          Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 4.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically
          ) {
            IconButton(
              onClick = {
                selection.expanded = if (isExpanded) selection.expanded - category else selection.expanded + category
              }
            ) {
              Icon(
                painterResource(CoreUiR.drawable.symbol_chevron_right_24),
                contentDescription = stringResource(if (isExpanded) R.string.SettingsBackup__collapse else R.string.SettingsBackup__expand),
                modifier = Modifier.size(20.dp).rotate(if (isExpanded) 90f else 0f),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
              )
            }
            Row(
              modifier = Modifier.weight(1f).triStateToggleable(state, role = Role.Checkbox) {
                selection.selected = if (state == ToggleableState.On) selected - keys else selected + keys
              }.padding(vertical = 10.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
              Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(categoryTitle(category).asCollieSettingTitle(), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                Text(
                  stringResource(R.string.SettingsBackup__selected, selectedCount, changes.size),
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.onSurfaceVariant
                )
              }
              TriStateCheckbox(state, onClick = null)
            }
          }
          if (isExpanded) {
            changes.forEach { change ->
              HorizontalDivider(Modifier.padding(horizontal = 16.dp))
              SettingDiffRow(
                change = change,
                checked = change.key in selected,
                onToggle = { selection.selected = if (it) selected + change.key else selected - change.key }
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun SettingDiffRow(change: SettingsChange, checked: Boolean, onToggle: (Boolean) -> Unit) {
  val currentText = displayValue(change.key, change.current)
  val incomingText = displayValue(change.key, change.value)
  val inline = currentText.length <= 24 && incomingText.length <= 24
  Column(
    modifier = Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = onToggle)
      .padding(horizontal = 16.dp, vertical = 12.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp)
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(settingTitle(change.key).asCollieSettingTitle(), style = MaterialTheme.typography.titleSmall)
          if (!checked) {
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
              Text(
                stringResource(R.string.SettingsBackup__keep),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
              )
            }
          }
        }
        if (inline) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
              currentText,
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = if (!checked) FontWeight.SemiBold else FontWeight.Normal,
              color = if (!checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text("→", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
              incomingText,
              style = MaterialTheme.typography.bodyMedium,
              fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
              color = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
          }
        }
      }
      Checkbox(checked, onCheckedChange = null)
    }
    if (!inline) {
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ValueLine(R.string.SettingsBackup__current, currentText, !checked)
        ValueLine(R.string.SettingsBackup__incoming, incomingText, checked)
      }
    }
    val warning = change.warning
    if (warning != null && checked) Warning(warning)
  }
}

@Composable
private fun ValueLine(label: Int, value: String, active: Boolean) {
  Column {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val long = value.length > 200
    var full by remember(value) { mutableStateOf(false) }
    Text(
      if (long && !full) value.take(200) + "…" else value,
      style = MaterialTheme.typography.bodyLarge,
      color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    )
    if (long) {
      TextButton(onClick = { full = !full }) {
        Text(stringResource(if (full) R.string.SettingsBackup__less else R.string.SettingsBackup__more))
      }
    }
  }
}

@Composable
private fun Warning(text: String) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    color = MaterialTheme.colorScheme.errorContainer,
    shape = MaterialTheme.shapes.medium
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      verticalAlignment = Alignment.Top
    ) {
      Icon(
        painterResource(CoreUiR.drawable.symbol_error_circle_24),
        contentDescription = null,
        modifier = Modifier.size(18.dp),
        tint = MaterialTheme.colorScheme.onErrorContainer
      )
      Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
    }
  }
}

@Composable
private fun ConfirmScreen(warnings: List<SettingsChange>, count: Int, total: Int, onBack: () -> Unit, onApply: () -> Unit) {
  var confirmed by remember { mutableStateOf(emptySet<String>()) }
  BackupScreen(
    title = R.string.SettingsBackup__confirm,
    onBack = onBack,
    action = R.string.SettingsBackup__apply,
    onAction = onApply,
    enabled = confirmed.size == warnings.size,
    destructive = warnings.any { it.key == "settings.keep_messages_custom_days" },
    status = if (warnings.isNotEmpty()) {
      stringResource(R.string.SettingsBackup__acknowledged, confirmed.size, warnings.size)
    } else {
      stringResource(R.string.SettingsBackup__selected, count, total)
    }
  ) {
    item { BackupHint(stringResource(if (warnings.isEmpty()) R.string.SettingsBackup__confirm_safe else R.string.SettingsBackup__confirm_note)) }
    items(warnings, key = { it.key }) { change ->
      BackupPanel {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(settingTitle(change.key).asCollieSettingTitle(), style = MaterialTheme.typography.titleSmall)
          Warning(requireNotNull(change.warning))
        }
        CheckRow(change.key in confirmed, { confirmed = if (it) confirmed + change.key else confirmed - change.key }) {
          Text(stringResource(R.string.SettingsBackup__acknowledge), style = MaterialTheme.typography.labelLarge)
        }
      }
    }
  }
}
