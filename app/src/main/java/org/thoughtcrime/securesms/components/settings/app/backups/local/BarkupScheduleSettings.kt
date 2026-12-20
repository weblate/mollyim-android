/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.signal.appsettings.asCollieSettingTitle
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.jobs.BarkupConditions
import org.thoughtcrime.securesms.jobs.BarkupWait
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
internal fun BarkupScheduleSettings(enrollmentId: String) {
  val waiting by BarkupConditions.waiting.collectAsState()
  waiting?.takeIf { it.first == enrollmentId }?.second?.let {
    Text(stringResource(when (it) {
      BarkupWait.WINDOW -> R.string.BarkupSchedule__waiting_window
      BarkupWait.LOCAL -> R.string.BarkupSchedule__waiting_local
      BarkupWait.NETWORK -> R.string.BarkupSchedule__waiting_network
      BarkupWait.METERED -> R.string.BarkupSchedule__waiting_metered
      BarkupWait.POWER -> R.string.BarkupSchedule__waiting_power
    }))
  }
  var open by remember(enrollmentId) { mutableStateOf(false) }
  TextButton(onClick = { open = true }) {
    Text(stringResource(R.string.BarkupSchedule__title).asCollieSettingTitle())
  }
  if (!open) return
  var schedule by remember(enrollmentId) { mutableStateOf(SignalStore.collieBarkup.schedule(enrollmentId)) }
  AlertDialog(
    onDismissRequest = { open = false },
    title = { Text(stringResource(R.string.BarkupSchedule__title)) },
    text = {
      Column(Modifier.verticalScroll(rememberScrollState())) {
        ScheduleToggle(R.string.BarkupSchedule__window, schedule.start != schedule.end) {
          schedule = if (it) schedule.copy(start = 23 * 60, end = 6 * 60) else schedule.copy(start = 0, end = 0)
        }
        if (schedule.start != schedule.end) {
          ScheduleTime(R.string.BarkupSchedule__start, schedule.start) { if (it != schedule.end) schedule = schedule.copy(start = it) }
          ScheduleTime(R.string.BarkupSchedule__end, schedule.end) { if (it != schedule.start) schedule = schedule.copy(end = it) }
        }
        ScheduleToggle(R.string.BarkupSchedule__charging, schedule.charging) { schedule = schedule.copy(charging = it) }
        if (SignalStore.backup.newLocalBackupsEnabled) {
          ScheduleToggle(R.string.BarkupSchedule__local, schedule.afterLocal) { schedule = schedule.copy(afterLocal = it) }
        }
        ScheduleToggle(R.string.BarkupSchedule__unmetered, !schedule.allowMetered) { schedule = schedule.copy(allowMetered = !it) }
        if (!schedule.allowMetered) {
          ScheduleToggle(R.string.BarkupSchedule__vpn, schedule.vpnWifi) { schedule = schedule.copy(vpnWifi = it) }
        }
        Text(stringResource(R.string.BarkupSchedule__manual))
      }
    },
    confirmButton = {
      TextButton(onClick = {
        SignalStore.collieBarkup.setSchedule(enrollmentId, schedule)
        BarkupConditions.recheck(enrollmentId)
        open = false
      }) { Text(stringResource(android.R.string.ok)) }
    },
    dismissButton = { TextButton(onClick = { open = false }) { Text(stringResource(android.R.string.cancel)) } }
  )
}

@Composable
private fun ScheduleToggle(label: Int, checked: Boolean, change: (Boolean) -> Unit) {
  Row(Modifier.fillMaxWidth().toggleable(checked, onValueChange = change).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(stringResource(label).asCollieSettingTitle(), Modifier.weight(1f))
    Checkbox(checked, onCheckedChange = null)
  }
}

@Composable
private fun ScheduleTime(label: Int, minute: Int, change: (Int) -> Unit) {
  val context = LocalContext.current
  val time = LocalTime.ofSecondOfDay(minute * 60L)
  TextButton(onClick = {
    TimePickerDialog(context, { _, h, m -> change(h * 60 + m) }, time.hour, time.minute, DateFormat.is24HourFormat(context)).show()
  }) {
    Text(stringResource(label, time.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))).asCollieSettingTitle())
  }
}
