/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.help

import org.junit.Test
import org.signal.core.ui.SignalLayoutStressTest

class PermissionsHelpLayoutTest : SignalLayoutStressTest() {

  @Test
  fun `collapsed`() = assertPassesLayoutChecks {
    PermissionsHelpScreen(onNavigateBack = {})
  }

  @Test
  fun `expanded`() = assertPassesLayoutChecks {
    PermissionsHelpScreen(
      onNavigateBack = {},
      initialExpandedIds = setOf(
        PermissionsHelpCatalog.ID_SENSORS,
        PermissionsHelpCatalog.ID_NEARBY_DEVICES
      )
    )
  }
}
