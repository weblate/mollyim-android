/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.donate

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.fragment.app.FragmentManager
import kotlinx.coroutines.withContext
import org.signal.core.ui.compose.ComposeFullScreenDialogFragment
import org.signal.core.util.concurrent.SignalDispatchers
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.main.setup.ProjectLogRepository
import org.thoughtcrime.securesms.megaphone.Megaphones
import org.thoughtcrime.securesms.util.CommunicationActions

/** One place to donate, opened from Settings, the setup screens and the donation reminder. */
class DonateDialogFragment : ComposeFullScreenDialogFragment() {

  companion object {
    private const val TAG = "DonateDialogFragment"

    fun show(fragmentManager: FragmentManager) {
      if (!fragmentManager.isStateSaved && fragmentManager.findFragmentByTag(TAG) == null) {
        DonateDialogFragment().show(fragmentManager, TAG)
      }
    }
  }

  override val padForSafeDrawing: Boolean = false

  @Composable
  override fun DialogContent() {
    val context = LocalContext.current
    val progress by produceState<Result<DonateProgress?>?>(initialValue = null) {
      value = withContext(SignalDispatchers.IO) {
        Result.success(DonateProgress.from(ProjectLogRepository.load(context.applicationContext)))
      }
    }

    val loaded = progress
    if (loaded == null) {
      Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background))
      return
    }

    DonateScreen(
      progress = loaded.getOrNull(),
      onOpenLink = { CommunicationActions.tryOpenBrowserLink(requireActivity(), it) },
      onDonated = { AppDependencies.megaphoneRepository.markFinished(Megaphones.Event.DONATE_MOLLY) },
      onClose = { dismissAllowingStateLoss() }
    )
  }
}
