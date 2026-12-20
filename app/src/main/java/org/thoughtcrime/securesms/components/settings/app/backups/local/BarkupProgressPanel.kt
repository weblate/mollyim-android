/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.components.settings.app.backups.local

import android.text.format.Formatter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupClient
import org.thoughtcrime.securesms.jobs.CollieRemoteArchiveJob
import org.thoughtcrime.securesms.keyvalue.SignalStore
import java.io.IOException
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupProgress
import org.thoughtcrime.securesms.keyvalue.CollieBarkupValues
import java.text.DateFormat
import java.util.Date

@Composable
internal fun BarkupProgressPanel(current: CollieBarkupValues.Summary) {
  val latest by BarkupProgress.latest.collectAsState()
  val progress = latest?.takeIf { it.enrollmentId == current.enrollmentId && current.status == CollieBarkupValues.Status.WORKING }
  Text(stringResource(R.string.BarkupSettings__connected_to, current.host))
  if (progress == null) ComputerConnection(current.enrollmentId)
  if (current.lastSuccess > 0) {
    Text(stringResource(R.string.BarkupProgress__last, DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(current.lastSuccess))))
  }
  when (current.status) {
    CollieBarkupValues.Status.MISSING_MEDIA -> Text(stringResource(R.string.BarkupProgress__missing))
    CollieBarkupValues.Status.FAILED -> Text(stringResource(R.string.BarkupSettings__backup_failed))
    CollieBarkupValues.Status.READY -> if (current.lastSuccess == 0L) Text(stringResource(R.string.BarkupSettings__no_backup))
    CollieBarkupValues.Status.WORKING -> if (progress == null) {
      Text(stringResource(R.string.BarkupSettings__backup_pending))
    } else {
      Text(stringResource(R.string.BarkupProgress__route, progress.route))
      if (progress.total > 0) {
        val context = LocalContext.current
        fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)
        val colors = MaterialTheme.colorScheme
        Text(stringResource(R.string.BarkupProgress__media, bytes(progress.reused), bytes(progress.confirmed), bytes(progress.remaining)))
        Canvas(Modifier.fillMaxWidth().height(10.dp)) {
          val scale = size.width / progress.total
          drawRect(colors.surfaceVariant)
          drawRect(colors.primary, size = Size(progress.reused * scale, size.height))
          drawRect(colors.tertiary, Offset(progress.reused * scale, 0f), Size(progress.confirmed * scale, size.height))
        }
        if (progress.incremental > 0 && !progress.finishing) {
          Text(stringResource(R.string.BarkupProgress__increment, bytes(progress.confirmed), bytes(progress.incremental)))
          LinearProgressIndicator(progress = { progress.confirmed.toFloat() / progress.incremental }, modifier = Modifier.fillMaxWidth())
        }
      }
      if (progress.finishing) Text(stringResource(R.string.BarkupProgress__finishing))
    }
  }
}

/** Only probe a paired private computer while its details are visible. */
@Composable
private fun ComputerConnection(id: String) {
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
            client.snapshots()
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
  route?.let { host ->
    Text(if (host.isEmpty()) stringResource(R.string.BarkupProgress__offline) else stringResource(R.string.BarkupProgress__online, host))
  }
}
