/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupClient
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupProgress
import org.thoughtcrime.securesms.jobs.BarkupConditions
import org.thoughtcrime.securesms.jobs.BarkupWait
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.IOException
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BarkupProgressPanel(
  current: CollieBarkupValues.Summary,
  busy: Boolean,
  onBackupNow: () -> Unit
) {
  val latest by BarkupProgress.latest.collectAsState()
  val waiting by BarkupConditions.waiting.collectAsState()
  val progress = latest?.takeIf { it.enrollmentId == current.enrollmentId && current.status == CollieBarkupValues.Status.WORKING }
  val activeRoute = if (progress == null) rememberComputerConnection(current.enrollmentId) else progress.route

  OutlinedCard(
    modifier = Modifier.fillMaxWidth(),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
      FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        itemVerticalAlignment = Alignment.CenterVertically
      ) {
        Text(
          text = current.host,
          style = MaterialTheme.typography.titleMedium,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis
        )
        activeRoute?.let { route ->
          val offline = route.isEmpty()
          val pillText = when {
            offline -> stringResource(R.string.BarkupProgress__offline)
            route.equals(current.host, ignoreCase = true) -> stringResource(R.string.BarkupProgress__online_short)
            else -> stringResource(R.string.BarkupProgress__online_via, route)
          }
          Surface(
            shape = RoundedCornerShape(999.dp),
            color = if (offline) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
            contentColor = if (offline) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
          ) {
            Text(
              text = pillText,
              style = MaterialTheme.typography.labelMedium,
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
          }
        }
      }

      if (current.lastSuccess > 0) {
        Text(
          text = stringResource(
            R.string.BarkupProgress__last,
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(current.lastSuccess))
          ),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      } else if (current.status == CollieBarkupValues.Status.READY) {
        Text(
          text = stringResource(R.string.BarkupSettings__no_backup),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )
      }

      waiting?.takeIf { it.first == current.enrollmentId }?.second?.let { waitReason ->
        Text(
          text = stringResource(
            when (waitReason) {
              BarkupWait.WINDOW -> R.string.BarkupSchedule__waiting_window
              BarkupWait.LOCAL -> R.string.BarkupSchedule__waiting_local
              BarkupWait.NETWORK -> R.string.BarkupSchedule__waiting_network
              BarkupWait.METERED -> R.string.BarkupSchedule__waiting_metered
              BarkupWait.POWER -> R.string.BarkupSchedule__waiting_power
            }
          ),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.primary
        )
      }

      when (current.status) {
        CollieBarkupValues.Status.MISSING_MEDIA -> {
          Text(
            text = stringResource(R.string.BarkupProgress__missing),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
          )
        }
        CollieBarkupValues.Status.FAILED -> {
          Text(
            text = stringResource(R.string.BarkupSettings__backup_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error
          )
        }
        CollieBarkupValues.Status.READY -> Unit
        CollieBarkupValues.Status.WORKING -> {
          if (progress == null) {
            Text(
              text = stringResource(R.string.BarkupSettings__backup_pending),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
          } else {
            val context = LocalContext.current
            fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)
            if (progress.finishing) {
              Text(
                text = stringResource(R.string.BarkupProgress__finishing),
                style = MaterialTheme.typography.bodyMedium
              )
              LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else if (progress.incremental > 0) {
              Text(
                text = stringResource(R.string.BarkupProgress__increment, bytes(progress.confirmed), bytes(progress.incremental)),
                style = MaterialTheme.typography.bodyMedium
              )
              LinearProgressIndicator(
                progress = { (progress.confirmed.toFloat() / progress.incremental).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
              )
            } else {
              Text(
                text = stringResource(R.string.BarkupSettings__backup_pending),
                style = MaterialTheme.typography.bodyMedium
              )
              LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            if (progress.reused > 0) {
              Text(
                text = stringResource(R.string.BarkupProgress__reused_caption, bytes(progress.reused)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
              )
            }
          }
        }
      }

      FilledTonalButton(
        onClick = onBackupNow,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth()
      ) {
        Text(stringResource(R.string.BarkupSettings__backup_now))
      }
    }
  }
}

/** Only probe a paired private computer while its details are visible. */
@Composable
private fun rememberComputerConnection(id: String): String? {
  var route by remember(id) { mutableStateOf<String?>(null) }
  LaunchedEffect(id) {
    withContext(Dispatchers.IO) {
      fun active() = CollieRemoteArchiveJob.account()?.let(SignalStore.collieBarkup::enrollment)?.takeIf { it.id == id }
      val enrollment = active() ?: return@withContext
      val routes = enrollment.privateRoutes ?: return@withContext
      val client = BarkupClient(enrollment.api, enrollment.token, privateRoutes = routes, checkActive = {
        if (active() == null) throw IOException("Pairing changed")
      })
      try {
        while (active() != null) {
          route = try {
            client.snapshotsCancellable()
            client.activeRoute?.host
          } catch (_: IOException) {
            ""
          }
          delay(30_000)
        }
      } finally {
        client.cancel()
      }
    }
  }
  return route
}
