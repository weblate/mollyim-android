/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.registration.v2

import android.Manifest
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.signal.core.models.AccountEntropyPool
import org.signal.core.models.backup.MessageBackupKey
import org.signal.core.util.Result
import org.signal.registration.screens.localbackuprestore.ComputerBackupSource
import org.signal.registration.screens.localbackuprestore.LocalBackupInfo
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.backup.v2.BackupRepository
import org.thoughtcrime.securesms.backup.v2.ImportResult
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupInvalidKeyException
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupOffer
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupRestoreRepository
import org.thoughtcrime.securesms.backup.v2.barkup.BarkupRestoreSession
import org.thoughtcrime.securesms.backup.v2.local.LocalArchiver
import org.thoughtcrime.securesms.components.settings.app.backups.local.BarkupScanner
import org.thoughtcrime.securesms.flags.CollieFlags
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/** An opaque handle keeps restore credentials out of registration arguments, logs and saved state. */
internal class BarkupRegistration : ComputerBackupSource {
  class Source(val root: Uri, val session: BarkupRestoreSession)
  private val active = java.util.concurrent.atomic.AtomicReference<Source>()
  val repository by lazy { BarkupRestoreRepository.createDefault() }

  @Composable
  override fun ComputerBackupPicker(onSelected: (Uri) -> Unit) {
    if (!CollieFlags.barkupRemoteBackup) return
    val scope = rememberCoroutineScope()
    var visible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
      visible = true
      error = if (allowed) null else R.string.BarkupQr__camera
    }
    TextButton(onClick = { permission.launch(Manifest.permission.CAMERA) }) {
      Text(stringResource(R.string.BarkupQr__restore))
    }
    if (visible) {
      AlertDialog(
        onDismissRequest = { if (!busy) visible = false },
        title = { Text(stringResource(R.string.BarkupQr__scan_restore)) },
        text = {
          when {
            error != null -> Text(stringResource(error!!))
            busy -> Text(stringResource(R.string.BarkupSettings__connecting))
            else -> BarkupScanner { code ->
              busy = true
              scope.launch {
                try {
                  val session = withContext(Dispatchers.IO) {
                    if (BarkupOffer.parse(code).privateRoutes == null) throw IOException("Expected a computer offer")
                    repository.redeemOfferCancellable(code)
                  }
                  val root = Uri.Builder().scheme("barkup").authority(UUID.randomUUID().toString()).build()
                  active.set(Source(root, session))
                  visible = false
                  onSelected(root)
                } catch (_: IOException) {
                  error = R.string.BarkupSettings__pairing_failed
                } finally {
                  busy = false
                }
              }
            }
          }
        },
        confirmButton = {
          TextButton(enabled = !busy, onClick = { visible = false }) { Text(stringResource(android.R.string.cancel)) }
        }
      )
    }
  }

  override fun releaseComputerBackup(uri: Uri) {
    active.get()?.takeIf { it.root == uri }?.let { active.compareAndSet(it, null) }
  }

  fun source(uri: Uri): Source {
    return active.get()?.takeIf { CollieFlags.barkupRemoteBackup && it.root == uri.buildUpon().path(null).build() }
      ?: throw IOException("Computer pairing expired")
  }

  suspend fun list(root: Uri): List<LocalBackupInfo> {
    val session = source(root).session
    return repository.listSnapshots(session).map { name ->
      val date = LocalDateTime.parse(name, DateTimeFormatter.ofPattern("uuuu-MM-dd-HH-mm-ss", java.util.Locale.US))
        .atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()
      LocalBackupInfo(LocalBackupInfo.BackupType.V2, date, name, root.buildUpon().appendPath(name).build())
    }
  }

  fun verifyKey(context: Context, backupUri: Uri, aep: AccountEntropyPool): Boolean {
    return try {
      repository.fetchSnapshot(
        source(backupUri).session, requireNotNull(backupUri.lastPathSegment),
        downloadMedia = false, checkActive = { source(backupUri) }, context = context, messageBackupKey = aep.deriveMessageBackupKey()
      )
      true
    } catch (_: BarkupInvalidKeyException) {
      false
    }
  }

  fun prepareRestore(
    context: Context,
    rootUri: Uri,
    backupUri: Uri,
    messageBackupKey: MessageBackupKey,
    checkGeneration: () -> Unit
  ): Source? {
    val remote = source(backupUri)
    require(rootUri == remote.root)
    return try {
      repository.fetchSnapshot(
        remote.session, requireNotNull(backupUri.lastPathSegment), downloadMedia = true,
        checkActive = {
          checkGeneration()
          source(backupUri)
        },
        context = context, messageBackupKey = messageBackupKey
      )
      remote
    } catch (_: BarkupInvalidKeyException) {
      null
    }
  }

  suspend fun importRestore(
    context: Context,
    remote: Source,
    backupUri: Uri,
    selfData: BackupRepository.SelfData,
    messageBackupKey: MessageBackupKey,
    runImport: suspend (() -> ImportResult) -> ImportResult
  ): Result<LocalArchiver.RestoreSuccess, LocalArchiver.RestoreFailure> {
    return repository.importSnapshot(
      context, remote.session, selfData, messageBackupKey, requireNotNull(backupUri.lastPathSegment),
      checkActive = { source(backupUri) },
      runImport = runImport
    )
  }
}
