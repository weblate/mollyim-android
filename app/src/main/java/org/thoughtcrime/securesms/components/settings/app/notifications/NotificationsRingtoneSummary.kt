/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.notifications

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.withContext
import org.signal.core.util.concurrent.SignalDispatchers
import org.thoughtcrime.securesms.R

/** Keep the lookup alive across lazy row disposal. The system default can change without a new URI. */
@Composable
internal fun NotificationsSettingsCallbacks.rememberRingtoneSummary(uri: Uri): State<String> {
  if (uri.toString().isBlank()) {
    return rememberUpdatedState(stringResource(R.string.preferences__silent))
  }

  val lifecycle = LocalLifecycleOwner.current.lifecycle
  // Use a space because an empty string can collapse the label while the title loads.
  val title = remember(uri) { mutableStateOf(" ") }
  LaunchedEffect(lifecycle, uri, this) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
      title.value = withContext(SignalDispatchers.IO) { getRingtoneSummary(uri) }
    }
  }
  return title
}
