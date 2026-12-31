/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.help

import androidx.compose.runtime.Composable
import androidx.navigation.fragment.findNavController
import org.signal.appsettings.help.PermissionsHelpScreen
import org.signal.core.ui.compose.ComposeFragment

class PermissionsHelpFragment : ComposeFragment() {
  @Composable
  override fun FragmentContent() {
    PermissionsHelpScreen(onNavigateBack = { findNavController().navigateUp() })
  }
}
