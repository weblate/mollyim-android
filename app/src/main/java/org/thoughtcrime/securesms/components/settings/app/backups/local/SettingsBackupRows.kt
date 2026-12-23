/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.signal.appsettings.asCollieSettingTitle
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.settings.SettingsBackup
import org.thoughtcrime.securesms.conversation.ConversationIntents
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.groups.BadGroupIdException
import org.thoughtcrime.securesms.groups.GroupId
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.signal.core.ui.R as CoreUiR

@Composable
internal fun SettingsBackupRows(backupsEnabled: Boolean, open: (SettingsBackupRoute) -> Unit) {
  if (!CollieFlags.settingsBackup) return

  val context = LocalContext.current
  val count = remember { SettingsBackup.automatic(context).size }
  Text(
    stringResource(R.string.SettingsBackup__title),
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(start = 24.dp, top = 20.dp, bottom = 4.dp)
  )
  BackupRow(CoreUiR.drawable.symbol_save_android_24, stringResource(R.string.SettingsBackup__export), stringResource(R.string.SettingsBackup__export_note)) { open(SettingsBackupRoute.EXPORT) }
  BackupRow(CoreUiR.drawable.symbol_folder_24, stringResource(R.string.SettingsBackup__import), stringResource(R.string.SettingsBackup__import_note)) { open(SettingsBackupRoute.IMPORT) }
  val label = when {
    count == 0 -> stringResource(R.string.SettingsBackup__auto_off)
    !backupsEnabled -> stringResource(R.string.SettingsBackup__auto_paused)
    else -> pluralStringResource(R.plurals.SettingsBackup__auto_on, count, count)
  }
  BackupRow(CoreUiR.drawable.symbol_refresh_24, stringResource(R.string.SettingsBackup__auto), label) { open(SettingsBackupRoute.AUTOMATIC) }
}

@Composable
private fun BackupRow(icon: Int, title: String, description: String, onClick: () -> Unit) {
  Row(
    modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(16.dp)
  ) {
    Icon(painterResource(icon), null, tint = MaterialTheme.colorScheme.primary)
    Column(Modifier.weight(1f)) {
      Text(title.asCollieSettingTitle(), style = MaterialTheme.typography.bodyLarge)
      Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
  }
}

internal data class SettingsRestore(val summary: String, val companionFound: Boolean, val hasHeldGroups: Boolean, val dismiss: () -> Unit)

@Composable
internal fun rememberSettingsRestore(): SettingsRestore? {
  val context = LocalContext.current
  var summary by remember { mutableStateOf(SettingsBackup.restoreSummary(context)) }
  val text = summary ?: return null
  val companionFound = remember(text) { SettingsBackup.companionUri(context) != null }
  val hasHeldGroups by produceState(false, text) {
    value = withContext(Dispatchers.IO) { heldGroupIds().isNotEmpty() }
  }
  return SettingsRestore(text, companionFound, hasHeldGroups) {
    SettingsBackup.dismissSummary(context)
    summary = null
  }
}

@Composable
internal fun SettingsRestoreCard(restore: SettingsRestore, open: (SettingsBackupRoute) -> Unit) {
  Surface(
    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    shape = MaterialTheme.shapes.extraLarge,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    color = MaterialTheme.colorScheme.surfaceContainer
  ) {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(painterResource(CoreUiR.drawable.symbol_check_circle_24), null, tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(R.string.SettingsBackup__restored), style = MaterialTheme.typography.titleMedium)
      }
      Text(restore.summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
      ) {
        if (restore.companionFound) {
          FilledTonalButton(onClick = { open(SettingsBackupRoute.COMPANION) }) { Text(stringResource(R.string.SettingsBackup__review)) }
        }
        if (restore.hasHeldGroups) {
          TextButton(onClick = { open(SettingsBackupRoute.GROUPS) }) { Text(stringResource(R.string.SettingsBackup__held)) }
        }
      }
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = restore.dismiss) { Text(stringResource(R.string.SettingsBackup__dismiss)) }
      }
    }
  }
}

private fun heldGroupIds(): List<String> {
  if (!CollieFlags.groupAdmission) return emptyList()
  val account = SignalStore.account.aci?.toString() ?: return emptyList()
  val state = SignalStore.groupAdmission.read(account)
  return state.records.keys.filter(state::isHeld)
}

internal fun heldGroups(context: Context) = heldGroupIds().mapNotNull { group ->
  val groupId = try {
    GroupId.parse(group)
  } catch (_: BadGroupIdException) {
    return@mapNotNull null
  }
  val id = SignalDatabase.recipients.getByGroupId(groupId).orElse(null) ?: return@mapNotNull null
  val thread = SignalDatabase.threads.getThreadIdIfExistsFor(id)
  if (thread <= 0) return@mapNotNull null
  Recipient.resolved(id).getDisplayName(context) to ConversationIntents.createBuilderSync(context, id, thread).build()
}
