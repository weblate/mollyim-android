/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import org.junit.Test
import org.signal.core.ui.SignalLayoutStressTest

class CallsSettingsLayoutTest : SignalLayoutStressTest() {

  @Test
  fun `calls settings screen with inline controls`() = assertPassesLayoutChecks {
    CallsSettingsScreen(
      state = CallsSettingsState(
        loading = false,
        available = true,
        onDemandAvailable = true,
        allowIncoming = true,
        allowGroups = false
      ),
      onEvent = {}
    )
  }

  @Test
  fun `per-chat override inline segmented row`() = assertPassesLayoutChecks {
    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
      CallPermissionOverrideRow(
        state = CallPermissionOverrideState(
          loading = false,
          available = true,
          choice = CallPermissionChoice.INHERIT,
          defaultAllowsCalls = true,
          group = false
        ),
        onSelected = {},
        onErrorDismissed = {},
        onRetry = {}
      )
    }
  }
}
