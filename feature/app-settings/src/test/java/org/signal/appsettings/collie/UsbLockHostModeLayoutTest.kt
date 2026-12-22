/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import org.junit.Test
import org.signal.core.ui.SignalLayoutStressTest

class UsbLockHostModeLayoutTest : SignalLayoutStressTest() {

  @Test
  fun `host non-audio unchecked with passphrase disabled`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = 0,
      passphraseConfigured = false,
      onModeChanged = { _, _ -> },
      onBack = {}
    )
  }

  @Test
  fun `host non-audio and audio selected`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = UsbLockMode.HOST_NON_AUDIO.mask or UsbLockMode.HOST_AUDIO.mask,
      passphraseConfigured = true,
      onModeChanged = { _, _ -> },
      onBack = {}
    )
  }
}
