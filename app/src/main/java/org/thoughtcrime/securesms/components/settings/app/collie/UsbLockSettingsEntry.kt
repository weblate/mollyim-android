/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.collie

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import org.signal.appsettings.collie.UsbLockPreset
import org.signal.appsettings.collie.UsbLockSettingsScreen
import org.signal.appsettings.routes.AppSettingsNavigationEvent
import org.signal.appsettings.routes.AppSettingsRoute
import org.signal.appsettings.routes.navigateBack
import org.signal.appsettings.routes.navigateTo
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.keyvalue.SignalStore

@Composable
fun UsbLockSettingsEntry(parentEventEmitter: (AppSettingsNavigationEvent) -> Unit) {
  var selectedModes by remember { mutableIntStateOf(SignalStore.molly.usbLockModes) }
  var savedCustomModes by remember { mutableStateOf(storedCustomModes()) }
  var passphraseConfigured by remember { mutableStateOf(PlainTextKeyValueStore.passphraseLockEnabled) }

  LifecycleResumeEffect(Unit) {
    passphraseConfigured = PlainTextKeyValueStore.passphraseLockEnabled
    selectedModes = SignalStore.molly.usbLockModes
    savedCustomModes = storedCustomModes()
    onPauseOrDispose {}
  }

  fun persistCustom(mask: Int) {
    if (UsbLockPreset.forMask(mask) == null) {
      SignalStore.molly.usbLockCustomModes = mask
      savedCustomModes = mask
    }
  }

  UsbLockSettingsScreen(
    selectedModes = selectedModes,
    passphraseConfigured = passphraseConfigured,
    savedCustomModes = savedCustomModes,
    onModeChanged = { mode, selected ->
      val hasPassphrase = PlainTextKeyValueStore.passphraseLockEnabled
      passphraseConfigured = hasPassphrase
      val current = SignalStore.molly.usbLockModes
      val requested = if (selected) current or mode.mask else current and mode.mask.inv()
      val updatedModes = if (hasPassphrase) requested else requested and current
      if (updatedModes != current) {
        if (UsbLockPreset.forMask(current) == null && UsbLockPreset.forMask(updatedModes) != null) {
          persistCustom(current)
        }
        SignalStore.molly.usbLockModes = updatedModes
        persistCustom(updatedModes)
      }
      selectedModes = SignalStore.molly.usbLockModes
    },
    onPresetSelected = { presetMask ->
      val hasPassphrase = PlainTextKeyValueStore.passphraseLockEnabled
      passphraseConfigured = hasPassphrase
      val current = SignalStore.molly.usbLockModes
      val updatedModes = if (hasPassphrase) presetMask else presetMask and current
      if (updatedModes != current) {
        persistCustom(current)
        SignalStore.molly.usbLockModes = updatedModes
      }
      selectedModes = SignalStore.molly.usbLockModes
    },
    onSetupPassphraseClick = {
      parentEventEmitter.navigateTo(AppSettingsRoute.PrivacyRoute.Privacy)
    },
    onBack = { parentEventEmitter.navigateBack() }
  )
}

private fun storedCustomModes(): Int? {
  val stored = SignalStore.molly.usbLockCustomModes ?: return null
  return stored.takeIf { UsbLockPreset.forMask(it) == null }
}
