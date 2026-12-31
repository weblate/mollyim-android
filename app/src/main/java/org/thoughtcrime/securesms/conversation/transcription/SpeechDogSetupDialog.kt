/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.conversation.transcription

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.signal.core.ui.compose.theme.SignalTheme
import org.thoughtcrime.securesms.R
import java.util.Locale

internal const val SPEECHDOG_RELEASES_URL = "https://github.com/0cwa/SpeechDog/releases"

@VisibleForTesting
internal object SpeechDogSetupDialogTestTags {
  const val STATUS_CARD = "speechdog-setup-status-card"
  const val SIGNER_FINGERPRINT = "speechdog-setup-signer-fingerprint"
  const val COPY_FINGERPRINT_BUTTON = "speechdog-setup-copy-fingerprint"
  const val RELEASES_LINK = "speechdog-setup-releases-link"
  const val OPEN_BUTTON = "speechdog-setup-open-button"
  const val CLOSE_BUTTON = "speechdog-setup-close-button"
}

/**
 * Formats a SHA-256 hex digest into space-separated 4-character uppercase groups so it wraps
 * cleanly on narrow 360dp screens without splitting byte pairs or clipping horizontally.
 */
internal fun formatSpeechDogSignerFingerprint(sha256: String): String {
  val normalized = canonicalSpeechDogSignerFingerprint(sha256).uppercase(Locale.US)
  if (normalized.isEmpty()) return ""
  return normalized.chunked(4).joinToString(" ")
}

internal fun canonicalSpeechDogSignerFingerprint(sha256: String): String =
  sha256.filterNot { it == ':' || it.isWhitespace() }.lowercase(Locale.US)

internal fun openSpeechDogIntent(context: Context, intent: Intent?): Boolean {
  val launch = intent?.let(::Intent) ?: return false
  if (context !is Activity) {
    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  }
  return runCatching { context.startActivity(launch) }.isSuccess
}

internal fun copySpeechDogFingerprint(context: Context, sha256: String): Boolean {
  val canonical = canonicalSpeechDogSignerFingerprint(sha256)
  if (canonical.isEmpty()) return false
  val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
  val label = context.getString(R.string.CollieVoiceTranscription__expected_signer_label)
  return runCatching {
    clipboard.setPrimaryClip(ClipData.newPlainText(label, canonical))
  }.isSuccess
}

@Composable
internal fun rememberSpeechDogStatus(
  identity: SpeechDogIdentity,
  refresh: Int
): SpeechDogInstallStatus? {
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  var status by remember { mutableStateOf<SpeechDogInstallStatus?>(null) }

  LaunchedEffect(identity, lifecycle, refresh) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      status = withContext(Dispatchers.IO) { identity.status() }
    }
  }

  return status
}

@Composable
internal fun speechDogStatusLabel(status: SpeechDogInstallStatus?): String {
  return when (status) {
    null -> stringResource(R.string.CollieVoiceTranscription__status_checking)
    SpeechDogInstallStatus.NotInstalled -> stringResource(R.string.CollieVoiceTranscription__status_not_installed)
    is SpeechDogInstallStatus.UpdateRequired -> stringResource(R.string.CollieVoiceTranscription__status_update_required)
    is SpeechDogInstallStatus.WrongKey -> stringResource(R.string.CollieVoiceTranscription__status_wrong_key)
    is SpeechDogInstallStatus.Verified -> stringResource(R.string.CollieVoiceTranscription__status_ready)
  }
}

@Composable
internal fun SpeechDogSetupDialog(
  status: SpeechDogInstallStatus?,
  expectedSignerSha256: String,
  onOpenSpeechDog: () -> Unit,
  onOpenReleases: () -> Unit,
  onDismiss: () -> Unit,
  onCopyFingerprint: ((String) -> Boolean)? = null
) {
  val context = LocalContext.current
  val canonicalSigner = remember(expectedSignerSha256) { canonicalSpeechDogSignerFingerprint(expectedSignerSha256) }
  val formattedSigner = remember(expectedSignerSha256) { formatSpeechDogSignerFingerprint(expectedSignerSha256) }
  var copied by remember(canonicalSigner) { mutableStateOf(false) }
  val needsSetup = status is SpeechDogInstallStatus.NotInstalled ||
    status is SpeechDogInstallStatus.UpdateRequired ||
    status is SpeechDogInstallStatus.WrongKey

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.CollieVoiceTranscription__setup_title)) },
    text = {
      val scroll = remember(status) { ScrollState(0) }
      Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.verticalScroll(scroll)
      ) {
        Text(
          text = stringResource(R.string.CollieVoiceTranscription__setup_intro),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        if (status == null) {
          CheckingSpeechDog()
        } else {
          SpeechDogStatusCard(
            status = status,
            modifier = Modifier.testTag(SpeechDogSetupDialogTestTags.STATUS_CARD)
          )
        }

        if (needsSetup) {
          if (formattedSigner.isNotEmpty()) {
            ExpectedSignerCard(
              formattedSigner = formattedSigner,
              copied = copied,
              onCopyClick = {
                val didCopy = onCopyFingerprint?.invoke(canonicalSigner)
                  ?: copySpeechDogFingerprint(context, canonicalSigner)
                if (didCopy) {
                  copied = true
                }
              }
            )
          }

          ExternalReleasesLink(onClick = onOpenReleases)
        }
      }
    },
    confirmButton = {
      if (status is SpeechDogInstallStatus.Verified) {
        TextButton(
          onClick = onOpenSpeechDog,
          modifier = Modifier.testTag(SpeechDogSetupDialogTestTags.OPEN_BUTTON)
        ) {
          Text(stringResource(R.string.CollieVoiceTranscription__open_speechdog))
        }
      } else {
        TextButton(
          onClick = onDismiss,
          modifier = Modifier.testTag(SpeechDogSetupDialogTestTags.CLOSE_BUTTON)
        ) {
          Text(stringResource(R.string.CollieVoiceTranscription__close))
        }
      }
    },
    dismissButton = if (status is SpeechDogInstallStatus.Verified) {
      {
        TextButton(
          onClick = onDismiss,
          modifier = Modifier.testTag(SpeechDogSetupDialogTestTags.CLOSE_BUTTON)
        ) {
          Text(stringResource(R.string.CollieVoiceTranscription__close))
        }
      }
    } else {
      null
    }
  )
}

@Composable
private fun CheckingSpeechDog(modifier: Modifier = Modifier) {
  Row(
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
    modifier = modifier.padding(vertical = 8.dp)
  ) {
    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
    Text(
      text = stringResource(R.string.CollieVoiceTranscription__setup_checking),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurface
    )
  }
}

@Composable
private fun SpeechDogStatusCard(
  status: SpeechDogInstallStatus,
  modifier: Modifier = Modifier
) {
  val title: String
  val body: String
  when (status) {
    SpeechDogInstallStatus.NotInstalled -> {
      title = stringResource(R.string.CollieVoiceTranscription__not_installed_title)
      body = stringResource(R.string.CollieVoiceTranscription__not_installed_body)
    }
    is SpeechDogInstallStatus.UpdateRequired -> {
      title = stringResource(R.string.CollieVoiceTranscription__update_required_title)
      body = stringResource(
        R.string.CollieVoiceTranscription__update_required_body,
        status.installedVersion,
        status.minimumVersion
      )
    }
    is SpeechDogInstallStatus.WrongKey -> {
      if (status.revoked) {
        title = stringResource(R.string.CollieVoiceTranscription__wrong_key_blocked_title)
        body = stringResource(R.string.CollieVoiceTranscription__wrong_key_blocked_body)
      } else {
        title = stringResource(R.string.CollieVoiceTranscription__wrong_key_setup_title)
        body = stringResource(R.string.CollieVoiceTranscription__wrong_key_setup_body)
      }
    }
    is SpeechDogInstallStatus.Verified -> {
      if (status.unofficialAllowed) {
        title = stringResource(R.string.CollieVoiceTranscription__setup_ready_unofficial_title)
        body = stringResource(R.string.CollieVoiceTranscription__setup_ready_unofficial_body)
      } else {
        title = stringResource(R.string.CollieVoiceTranscription__setup_ready_title)
        body = stringResource(R.string.CollieVoiceTranscription__setup_ready_body)
      }
    }
  }

  Surface(
    shape = RoundedCornerShape(12.dp),
    color = SignalTheme.colors.colorSurface2,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = modifier.fillMaxWidth()
  ) {
    Column(
      verticalArrangement = Arrangement.spacedBy(4.dp),
      modifier = Modifier.padding(14.dp)
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface
      )
      Text(
        text = body,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
    }
  }
}

@Composable
private fun ExpectedSignerCard(
  formattedSigner: String,
  copied: Boolean,
  onCopyClick: () -> Unit
) {
  Surface(
    shape = RoundedCornerShape(12.dp),
    color = SignalTheme.colors.colorSurface2,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    modifier = Modifier.fillMaxWidth()
  ) {
    Column(
      verticalArrangement = Arrangement.spacedBy(6.dp),
      modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 6.dp)
    ) {
      Text(
        text = stringResource(R.string.CollieVoiceTranscription__expected_signer_label),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
      )
      Text(
        text = formattedSigner,
        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
          .fillMaxWidth()
          .testTag(SpeechDogSetupDialogTestTags.SIGNER_FINGERPRINT)
      )
      TextButton(
        onClick = onCopyClick,
        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
        modifier = Modifier
          .defaultMinSize(minHeight = 48.dp)
          .testTag(SpeechDogSetupDialogTestTags.COPY_FINGERPRINT_BUTTON)
      ) {
        Text(
          text = stringResource(
            if (copied) {
              R.string.CollieVoiceTranscription__copied
            } else {
              R.string.CollieVoiceTranscription__copy_fingerprint
            }
          )
        )
      }
    }
  }
}

@Composable
private fun ExternalReleasesLink(onClick: () -> Unit) {
  Column(
    verticalArrangement = Arrangement.spacedBy(2.dp),
    modifier = Modifier
      .fillMaxWidth()
      .defaultMinSize(minHeight = 48.dp)
      .clip(RoundedCornerShape(8.dp))
      .clickable(role = Role.Button, onClick = onClick)
      .padding(horizontal = 4.dp, vertical = 6.dp)
      .testTag(SpeechDogSetupDialogTestTags.RELEASES_LINK)
  ) {
    Text(
      text = stringResource(R.string.CollieVoiceTranscription__get_speechdog_releases),
      style = MaterialTheme.typography.bodyMedium.copy(textDecoration = TextDecoration.Underline),
      color = MaterialTheme.colorScheme.primary
    )
    Text(
      text = SPEECHDOG_RELEASES_URL,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant
    )
  }
}
