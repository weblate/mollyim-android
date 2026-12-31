/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import androidx.compose.runtime.Composable
import androidx.navigation.fragment.findNavController
import org.signal.appsettings.routes.AppSettingsRoute
import org.signal.core.ui.compose.ComposeFragment
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationActivity
import org.thoughtcrime.securesms.components.settings.app.appSettingsRouter
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.util.navigation.safeNavigate

class CollieSettingsFragment : ComposeFragment() {

  private val appSettingsRouter by appSettingsRouter(onNavigateToScreen = ::navigateToScreen)

  @Composable
  override fun FragmentContent() {
    CollieSettingsEntry(parentEventEmitter = appSettingsRouter::onEvent)
  }

  private fun navigateToScreen(route: AppSettingsRoute) {
    when (route) {
      AppSettingsRoute.AppUpdates -> findNavController().safeNavigate(R.id.action_collieSettingsFragment_to_appUpdatesFragment)
      AppSettingsRoute.CollieRoute.GroupPrivacy -> if (CollieFlags.groupAdmission) startActivity(AppSettingsNavigationActivity.createIntent(requireContext(), route))
      AppSettingsRoute.CollieRoute.UsbLock -> if (CollieFlags.usbLock) startActivity(AppSettingsNavigationActivity.createIntent(requireContext(), route))
      AppSettingsRoute.CollieRoute.RemoteRecovery -> if (CollieFlags.remoteRecovery) startActivity(AppSettingsNavigationActivity.createIntent(requireContext(), route))
      AppSettingsRoute.CollieRoute.AndroidAuto -> if (CollieFlags.androidAuto) startActivity(AppSettingsNavigationActivity.createIntent(requireContext(), route))
      AppSettingsRoute.CollieCalls -> if (CollieFlags.callSafety) findNavController().safeNavigate(R.id.action_collieSettingsFragment_to_callsSettingsFragment)
      else -> error("Unexpected route: ${route.javaClass.name}")
    }
  }
}
