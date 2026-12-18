/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.backups.local

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.signal.appsettings.asCollieSettingTitle
import org.signal.core.ui.compose.Scaffolds
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.backup.settings.SettingsResult
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.preferences.RoundSyncBackupSettings
import org.signal.core.ui.R as CoreUiR

@Composable
internal fun BackupScreen(
  title: Int,
  onBack: () -> Unit,
  action: Int? = null,
  onAction: () -> Unit = onBack,
  enabled: Boolean = true,
  destructive: Boolean = false,
  status: String? = null,
  error: Int? = null,
  content: LazyListScope.() -> Unit
) {
  if (!CollieFlags.settingsBackup) return

  Scaffolds.Settings(
    title = stringResource(title),
    navigationIcon = ImageVector.vectorResource(CoreUiR.drawable.symbol_arrow_start_24),
    onNavigationClick = onBack,
    modifier = Modifier.imePadding(),
    bottomBar = {
      if (action != null) {
        Column(Modifier.navigationBarsPadding()) {
          HorizontalDivider()
          Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (error != null) {
              Text(stringResource(error), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
            }
            if (status != null) {
              Text(status, modifier = Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.labelLarge)
            }
            Button(
              onClick = onAction,
              enabled = enabled,
              modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
              colors = if (destructive) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError)
              } else {
                ButtonDefaults.buttonColors()
              }
            ) {
              Text(stringResource(action))
            }
          }
        }
      }
    }
  ) { padding ->
    LazyColumn(
      modifier = Modifier.fillMaxSize().padding(padding),
      contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
      content = content
    )
  }
}

@Composable
internal fun BackupPanel(content: @Composable ColumnScope.() -> Unit) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    color = MaterialTheme.colorScheme.surfaceContainer,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    shape = MaterialTheme.shapes.large
  ) {
    Column(content = content)
  }
}

@Composable
internal fun BackupHint(text: String) {
  Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun CheckRow(checked: Boolean, toggle: (Boolean) -> Unit, content: @Composable ColumnScope.() -> Unit) {
  Row(
    modifier = Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = toggle)
      .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(16.dp)
  ) {
    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp), content = content)
    Checkbox(checked, onCheckedChange = null)
  }
}

@Composable
internal fun CategoryScreen(
  automatic: Boolean,
  categories: Map<String, Boolean>,
  initial: Set<String>,
  selection: Set<String>,
  onSelection: (Set<String>) -> Unit,
  error: Int?,
  onBack: () -> Unit,
  onContinue: () -> Unit
) {
  val device = categories.filterValues { !it }.keys
  BackupScreen(
    title = if (automatic) R.string.SettingsBackup__auto else R.string.SettingsBackup__export,
    onBack = onBack,
    action = when {
      !automatic -> R.string.SettingsBackup__next
      selection.isEmpty() && initial.isNotEmpty() -> R.string.SettingsBackup__auto_disable
      else -> R.string.SettingsBackup__auto_start
    },
    onAction = onContinue,
    enabled = if (automatic) selection != initial else selection.isNotEmpty(),
    status = stringResource(R.string.SettingsBackup__selected, selection.size, if (automatic) device.size else categories.size),
    error = error
  ) {
    item { BackupHint(stringResource(if (automatic) R.string.SettingsBackup__auto_help else R.string.SettingsBackup__export_help)) }
    if (automatic && initial.isNotEmpty()) item { BackupHint(stringResource(R.string.SettingsBackup__auto_stop)) }
    for (portable in listOf(false, true)) {
      if (portable && automatic) continue
      val names = if (portable) categories.filterValues { it }.keys else device
      if (names.isEmpty()) continue
      item {
        Text(
          stringResource(if (portable) R.string.SettingsBackup__portable else R.string.SettingsBackup__device),
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.primary
        )
      }
      item {
        BackupPanel {
          names.forEachIndexed { index, name ->
            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
            CheckRow(name in selection, { onSelection(if (it) selection + name else selection - name) }) {
              Text(categoryTitle(name).asCollieSettingTitle(), style = MaterialTheme.typography.bodyLarge)
              val note = if (portable) R.string.SettingsBackup__included else categoryDescription(name)
              if (note != null) BackupHint(stringResource(note))
            }
          }
        }
      }
    }
  }
}

@Composable
internal fun PassphraseScreen(model: SettingsBackupViewModel, onBack: () -> Unit, onContinue: () -> Unit) {
  val exporting = model.protecting
  val mismatch = exporting && model.repeat.isNotEmpty() && model.repeat != model.passphrase
  BackupScreen(
    title = if (exporting) R.string.SettingsBackup__protect else R.string.SettingsBackup__unlock,
    onBack = onBack,
    action = if (exporting) R.string.SettingsBackup__save else R.string.SettingsBackup__preview,
    onAction = onContinue,
    enabled = if (exporting) {
      model.passphrase.length >= 12 && model.passphrase.isNotBlank() && model.repeat == model.passphrase
    } else {
      model.useKey || model.passphrase.isNotEmpty()
    },
    error = model.error
  ) {
    if (!exporting) {
      item {
        BackupPanel {
          CheckRow(model.useKey, {
            model.useKey = it
            model.clearPassphrase()
          }) {
            Text(stringResource(R.string.SettingsBackup__use_key).asCollieSettingTitle())
            BackupHint(stringResource(R.string.SettingsBackup__use_key_note))
          }
        }
      }
    }
    if (!model.useKey) {
      item { BackupHint(stringResource(if (exporting) R.string.SettingsBackup__protect_note else R.string.SettingsBackup__unlock_note)) }
      item { SecretField(model.passphrase, R.string.SettingsBackup__passphrase) { model.passphrase = it } }
      if (exporting) {
        item { SecretField(model.repeat, R.string.SettingsBackup__confirm_passphrase, mismatch) { model.repeat = it } }
      }
    }
  }
}

@Composable
private fun SecretField(value: String, label: Int, mismatch: Boolean = false, change: (String) -> Unit) {
  OutlinedTextField(
    value = value,
    onValueChange = change,
    modifier = Modifier.fillMaxWidth(),
    label = { Text(stringResource(label)) },
    singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    visualTransformation = PasswordVisualTransformation(),
    isError = mismatch,
    supportingText = if (mismatch) ({ Text(stringResource(R.string.SettingsBackup__mismatch)) }) else null
  )
}

@Composable
internal fun ChooseFileScreen(error: Int?, onBack: () -> Unit, onPick: () -> Unit) {
  BackupScreen(R.string.SettingsBackup__import, onBack, R.string.SettingsBackup__pick, onPick, error = error) {
    item { StatusHeader(CoreUiR.drawable.symbol_folder_24, R.string.SettingsBackup__pick_note) }
  }
}

@Composable
private fun StatusHeader(icon: Int, note: Int) {
  Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
    Icon(painterResource(icon), null, modifier = Modifier.size(44.dp), tint = MaterialTheme.colorScheme.primary)
    Text(stringResource(note), style = MaterialTheme.typography.bodyLarge)
  }
}

@Composable
internal fun SavedScreen(automatic: Boolean, stopped: Boolean, onBack: () -> Unit) {
  val note = when {
    !automatic -> R.string.SettingsBackup__saved_note
    stopped -> R.string.SettingsBackup__auto_stopped
    else -> R.string.SettingsBackup__auto_saved
  }
  BackupScreen(if (automatic) R.string.SettingsBackup__auto else R.string.SettingsBackup__saved, onBack, R.string.SettingsBackup__done) {
    item { StatusHeader(CoreUiR.drawable.symbol_check_circle_24, note) }
  }
}

@Composable
internal fun ImportFailureScreen(onBack: () -> Unit) {
  BackupScreen(R.string.SettingsBackup__import, onBack, R.string.SettingsBackup__done) {
    item { StatusHeader(CoreUiR.drawable.symbol_error_circle_24, R.string.SettingsBackup__apply_error) }
  }
}

@Composable
internal fun WorkingScreen() {
  Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
    CircularProgressIndicator()
    Text(stringResource(R.string.SettingsBackup__working), Modifier.padding(16.dp))
  }
}

@Composable
internal fun HeldGroupsScreen(onBack: () -> Unit) {
  val context = LocalContext.current
  // Reload on each resume: approving a group from its conversation releases it while this screen is stopped.
  var resumes by remember { mutableIntStateOf(0) }
  LifecycleResumeEffect(Unit) {
    resumes++
    onPauseOrDispose {}
  }
  val groups by produceState<List<Pair<String, android.content.Intent>>?>(null, resumes) {
    if (resumes > 0) value = withContext(Dispatchers.IO) { heldGroups(context) }
  }
  BackupScreen(R.string.SettingsBackup__held, onBack) {
    item { BackupHint(stringResource(R.string.SettingsBackup__held_body)) }
    if (groups == null) item { CircularProgressIndicator() }
    if (groups?.isEmpty() == true) item { Text(stringResource(R.string.SettingsBackup__no_held)) }
    items(groups.orEmpty()) { (name, intent) ->
      TextButton(onClick = { context.startActivity(intent) }) { Text(name) }
    }
  }
}

@Composable
internal fun SettingsResultScreen(result: SettingsResult, selectedKeys: Set<String>, onBack: () -> Unit) {
  val context = LocalContext.current
  BackupScreen(R.string.SettingsBackup__complete, onBack, R.string.SettingsBackup__done) {
    item { StatusHeader(CoreUiR.drawable.symbol_check_circle_24, R.string.SettingsBackup__complete_note) }
    item {
      BackupPanel {
        CountRow(R.string.SettingsBackup__applied, result.applied)
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        CountRow(R.string.SettingsBackup__kept, result.kept)
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        CountRow(R.string.SettingsBackup__dormant, result.dormant)
        HorizontalDivider(Modifier.padding(horizontal = 16.dp))
        CountRow(R.string.SettingsBackup__skipped, result.skipped)
      }
    }
    if (result.dormant > 0 && selectedKeys.any { it.startsWith("collie.passphrase.") || it.startsWith("pref_passphrase_lock_policy/") || it.endsWith("/lockNotifications") }) {
      item {
        TextButton(onClick = { context.startActivity(AppSettingsActivity.privacy(context)) }) { Text(stringResource(R.string.SettingsBackup__lock)) }
      }
    }
    if (result.dormant > 0 && "pref_backup_round_sync_enabled" in selectedKeys) {
      item {
        TextButton(onClick = { RoundSyncBackupSettings.show(context) {} }) { Text(stringResource(R.string.RoundSyncBackup__title)) }
      }
    }
    if ("network.proxy_and_delivery/proxy" in selectedKeys) {
      item {
        TextButton(onClick = { context.startActivity(AppSettingsActivity.proxy(context)) }) { Text(stringResource(R.string.SettingsBackup__connection)) }
      }
    }
    if ("network.proxy_and_delivery/delivery" in selectedKeys) {
      item {
        TextButton(onClick = { context.startActivity(AppSettingsActivity.pushNotifications(context)) }) { Text(stringResource(R.string.SettingsBackup__notifications)) }
      }
    }
  }
}

@Composable
private fun CountRow(label: Int, count: Int) {
  Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
    Text(
      count.toString(),
      style = MaterialTheme.typography.titleLarge,
      color = if (count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    )
  }
}
