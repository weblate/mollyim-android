/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.jobs.BarkupConditions
import org.thoughtcrime.securesms.jobs.BarkupSchedule
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BarkupScheduleSettings(enrollmentId: String) {
  var schedule by remember(enrollmentId) { mutableStateOf(SignalStore.collieBarkup.schedule(enrollmentId)) }
  var showAdvanced by rememberSaveable(enrollmentId) { mutableStateOf(false) }

  fun update(next: BarkupSchedule) {
    schedule = next
    SignalStore.collieBarkup.setSchedule(enrollmentId, next)
    BarkupConditions.recheck(enrollmentId)
  }

  Column(
    modifier = Modifier.fillMaxWidth(),
    verticalArrangement = Arrangement.spacedBy(10.dp)
  ) {
    Text(
      text = stringResource(R.string.BarkupSchedule__title),
      style = MaterialTheme.typography.titleSmall,
      color = MaterialTheme.colorScheme.primary
    )

    FlowRow(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
      FilterChip(
        selected = !schedule.allowMetered,
        onClick = { update(schedule.copy(allowMetered = !schedule.allowMetered)) },
        label = { Text(stringResource(R.string.BarkupSchedule__chip_unmetered)) }
      )
      FilterChip(
        selected = schedule.charging,
        onClick = { update(schedule.copy(charging = !schedule.charging)) },
        label = { Text(stringResource(R.string.BarkupSchedule__chip_charging)) }
      )
      FilterChip(
        selected = schedule.start != schedule.end,
        onClick = {
          val enabled = schedule.start != schedule.end
          update(if (enabled) schedule.copy(start = 0, end = 0) else schedule.copy(start = 23 * 60, end = 6 * 60))
        },
        label = { Text(stringResource(R.string.BarkupSchedule__chip_hours)) }
      )
    }

    if (schedule.start != schedule.end) {
      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
      ) {
        ScheduleTime(R.string.BarkupSchedule__start, schedule.start) {
          if (it != schedule.end) update(schedule.copy(start = it))
        }
        ScheduleTime(R.string.BarkupSchedule__end, schedule.end) {
          if (it != schedule.start) update(schedule.copy(end = it))
        }
      }
    }

    val hasAdvancedOptions = SignalStore.backup.newLocalBackupsEnabled || !schedule.allowMetered
    if (hasAdvancedOptions) {
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = 48.dp)
          .clickable { showAdvanced = !showAdvanced }
          .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Text(
          text = stringResource(R.string.BarkupSchedule__advanced),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
          text = if (showAdvanced) "−" else "+",
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      }

      if (showAdvanced) {
        if (SignalStore.backup.newLocalBackupsEnabled) {
          ScheduleToggle(R.string.BarkupSchedule__local, schedule.afterLocal) {
            update(schedule.copy(afterLocal = it))
          }
        }
        if (!schedule.allowMetered) {
          ScheduleToggle(R.string.BarkupSchedule__vpn, schedule.vpnWifi) {
            update(schedule.copy(vpnWifi = it))
          }
        }
        Text(
          text = stringResource(R.string.BarkupSchedule__manual),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      }
    }
  }
}

@Composable
private fun ScheduleToggle(label: Int, checked: Boolean, change: (Boolean) -> Unit) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .heightIn(min = 48.dp)
      .toggleable(value = checked, role = Role.Checkbox, onValueChange = change)
      .padding(vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Text(
      text = stringResource(label),
      style = MaterialTheme.typography.bodyMedium,
      modifier = Modifier.weight(1f)
    )
    Checkbox(checked = checked, onCheckedChange = null)
  }
}

@Composable
private fun ScheduleTime(label: Int, minute: Int, change: (Int) -> Unit) {
  val context = LocalContext.current
  val time = LocalTime.ofSecondOfDay(minute * 60L)
  OutlinedButton(
    onClick = {
      TimePickerDialog(context, { _, h, m -> change(h * 60 + m) }, time.hour, time.minute, DateFormat.is24HourFormat(context)).show()
    }
  ) {
    Text(stringResource(label, time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))))
  }
}
