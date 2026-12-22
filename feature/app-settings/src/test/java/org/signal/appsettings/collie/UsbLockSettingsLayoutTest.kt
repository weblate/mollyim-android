/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import org.junit.Test
import org.signal.core.ui.SignalLayoutStressTest

class UsbLockSettingsLayoutTest : SignalLayoutStressTest() {

  @Test
  fun `passphrase required card and slider`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = 0,
      passphraseConfigured = false,
      onModeChanged = { _, _ -> },
      onPresetSelected = {},
      onSetupPassphraseClick = {},
      onBack = {}
    )
  }

  @Test
  fun `computer connections preset selected`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = UsbLockPreset.COMPUTER_CONNECTIONS.mask,
      passphraseConfigured = true,
      onModeChanged = { _, _ -> },
      onPresetSelected = {},
      onSetupPassphraseClick = {},
      onBack = {}
    )
  }

  @Test
  fun `data connections preset selected`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = UsbLockPreset.DATA_CONNECTIONS.mask,
      passphraseConfigured = true,
      onModeChanged = { _, _ -> },
      onPresetSelected = {},
      onSetupPassphraseClick = {},
      onBack = {}
    )
  }

  @Test
  fun `custom selection`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = UsbLockPreset.COMPUTER_CONNECTIONS.mask or UsbLockMode.POWER.mask,
      passphraseConfigured = true,
      onModeChanged = { _, _ -> },
      onPresetSelected = {},
      onSetupPassphraseClick = {},
      onBack = {}
    )
  }

  @Test
  fun `all preset selected`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = UsbLockPreset.ALL.mask,
      passphraseConfigured = true,
      onModeChanged = { _, _ -> },
      onPresetSelected = {},
      onSetupPassphraseClick = {},
      onBack = {}
    )
  }
}
