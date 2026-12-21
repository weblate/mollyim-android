/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.collie

import org.junit.Test
import org.signal.core.ui.SignalLayoutStressTest

class UsbLockSettingsLayoutTest : SignalLayoutStressTest() {

  @Test
  fun `passphrase required card and presets`() = assertPassesLayoutChecks {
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
  fun `data and debug preset selected`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = UsbLockPreset.DATA_AND_DEBUG.mask,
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
      selectedModes = UsbLockMode.MTP.mask or UsbLockMode.ADB.mask,
      passphraseConfigured = true,
      onModeChanged = { _, _ -> },
      onPresetSelected = {},
      onSetupPassphraseClick = {},
      onBack = {}
    )
  }

  @Test
  fun `strict preset selected`() = assertPassesLayoutChecks {
    UsbLockSettingsScreen(
      selectedModes = UsbLockPreset.STRICT.mask,
      passphraseConfigured = true,
      onModeChanged = { _, _ -> },
      onPresetSelected = {},
      onSetupPassphraseClick = {},
      onBack = {}
    )
  }
}
