/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.service

import android.app.Application
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.appsettings.collie.UsbLockMode
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.crypto.MasterSecret
import org.thoughtcrime.securesms.keyvalue.MollyValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.migrations.ApplicationMigrations
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.preferences.widgets.PassphraseLockTriggerPreference
import org.thoughtcrime.securesms.testutil.EmptyLogger
import org.thoughtcrime.securesms.util.DynamicTheme

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [33])
class UsbLockReceiverHostModeTest {
  private lateinit var molly: MollyValues

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    mockkStatic(NotificationChannels::class, DynamicTheme::class, ApplicationMigrations::class)
    mockkObject(SignalStore)
    val context = ApplicationProvider.getApplicationContext<Application>()
    PlainTextKeyValueStore.init(context.getSharedPreferences("usb-lock-host-mode-test", Context.MODE_PRIVATE), BuildConfig.VERSION_CODE)
    PlainTextKeyValueStore.passphraseLockEnabled = true
    molly = mockk<MollyValues>()
    every { SignalStore.molly } returns molly
    every { molly.passphraseLockTrigger } returns PassphraseLockTriggerPreference(setOf("timeout"))
    every { molly.passphraseLockTimeout } returns 60L
    every { molly.appInactivityLockEnabled } returns false
    every { molly.appInactivityLockTimeout } returns 10L
    every { molly.usbLockModes } returns UsbLockMode.HOST_NON_AUDIO.mask
    every { ApplicationMigrations.isUpdate(any()) } returns false
    every { NotificationChannels.getInstance() } returns mockk()
    every { DynamicTheme.resolveColor(any(), any()) } returns 0
    KeyCachingService.setMasterSecret(mockk<MasterSecret>(relaxed = true))
  }

  @After
  fun tearDown() {
    KeyCachingService.clearMasterSecret()
    unmockkObject(SignalStore)
    unmockkStatic(NotificationChannels::class, DynamicTheme::class, ApplicationMigrations::class)
  }

  @Test
  fun `pure audio streaming dongles are skipped across allowed device classes`() {
    val audioControl = UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_AUDIO_CONTROL
    val audioStreaming = UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_AUDIO_STREAMING

    assertTrue(UsbLockReceiver.isPureAudioUsbDevice(UsbConstants.USB_CLASS_PER_INTERFACE, listOf(audioControl, audioStreaming)))
    assertTrue(UsbLockReceiver.isPureAudioUsbDevice(UsbConstants.USB_CLASS_AUDIO, listOf(audioStreaming)))
    assertTrue(UsbLockReceiver.isPureAudioUsbDevice(UsbConstants.USB_CLASS_MISC, listOf(audioControl, audioStreaming)))

    val context = ApplicationProvider.getApplicationContext<Application>()
    val receiver = UsbLockReceiver()
    receiver.onReceive(context, attached(fakeAudioDevice("/dev/bus/usb/001/002", UsbConstants.USB_CLASS_PER_INTERFACE, audioControl, audioStreaming)))
    assertFalse(KeyCachingService.isLocked())

    receiver.onReceive(context, attached(fakeAudioDevice("/dev/bus/usb/001/003", UsbConstants.USB_CLASS_AUDIO, audioStreaming)))
    assertFalse(KeyCachingService.isLocked())

    receiver.onReceive(context, attached(fakeAudioDevice("/dev/bus/usb/001/004", UsbConstants.USB_CLASS_MISC, audioControl, audioStreaming)))
    assertFalse(KeyCachingService.isLocked())
  }

  @Test
  fun `MIDI, audio-plus-MIDI, AudioControl-only, unknown audio subclass, and composite audio-plus-HID trigger HOST_NON_AUDIO`() {
    val audioControl = UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_AUDIO_CONTROL
    val audioStreaming = UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_AUDIO_STREAMING
    val midiStreaming = UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_MIDI_STREAMING
    val unknownAudio = UsbConstants.USB_CLASS_AUDIO to 0x7f
    val hid = UsbConstants.USB_CLASS_HID to 0x00

    val nonPureAudioDevices = listOf(
      fakeAudioDevice("/dev/bus/usb/001/005", UsbConstants.USB_CLASS_PER_INTERFACE, audioControl, audioStreaming, hid),
      fakeAudioDevice("/dev/bus/usb/001/006", UsbConstants.USB_CLASS_PER_INTERFACE, audioControl, midiStreaming),
      fakeAudioDevice("/dev/bus/usb/001/007", UsbConstants.USB_CLASS_PER_INTERFACE, audioControl, audioStreaming, midiStreaming),
      fakeAudioDevice("/dev/bus/usb/001/008", UsbConstants.USB_CLASS_PER_INTERFACE, audioControl),
      fakeAudioDevice("/dev/bus/usb/001/009", UsbConstants.USB_CLASS_PER_INTERFACE, audioStreaming, unknownAudio)
    )
    val context = ApplicationProvider.getApplicationContext<Application>()

    for (device in nonPureAudioDevices) {
      unlockForTest()
      val receiver = UsbLockReceiver()
      assertFalse(device.deviceName, UsbLockReceiver.isPureAudioUsbDevice(device))
      receiver.onReceive(context, attached(device))
      assertTrue(device.deviceName, KeyCachingService.isLocked())
    }
  }

  @Test
  fun `HID, storage, CDC, hub, vendor-specific, spoofed device class, and empty interfaces trigger lock`() {
    val nonAudioDevices = listOf(
      fakeDevice("/dev/bus/usb/001/010", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_HID),
      fakeDevice("/dev/bus/usb/001/011", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_MASS_STORAGE),
      fakeDevice("/dev/bus/usb/001/012", UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA),
      fakeDevice("/dev/bus/usb/001/013", UsbConstants.USB_CLASS_HUB, UsbConstants.USB_CLASS_HUB),
      fakeDevice("/dev/bus/usb/001/014", UsbConstants.USB_CLASS_VENDOR_SPEC, UsbConstants.USB_CLASS_VENDOR_SPEC),
      fakeAudioDevice("/dev/bus/usb/001/015", UsbConstants.USB_CLASS_HUB, UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_AUDIO_STREAMING),
      fakeAudioDevice("/dev/bus/usb/001/016", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_AUDIO_STREAMING, UsbConstants.USB_CLASS_VENDOR_SPEC to 0),
      fakeDevice("/dev/bus/usb/001/017", UsbConstants.USB_CLASS_AUDIO),
      fakeDevice("/dev/bus/usb/001/018", UsbConstants.USB_CLASS_MISC)
    )
    val context = ApplicationProvider.getApplicationContext<Application>()

    for (device in nonAudioDevices) {
      unlockForTest()
      val receiver = UsbLockReceiver()
      assertFalse(device.deviceName, UsbLockReceiver.isPureAudioUsbDevice(device))
      receiver.onReceive(context, attached(device))
      assertTrue(device.deviceName, KeyCachingService.isLocked())
    }
  }

  @Test
  fun `devices already attached at registration do not trigger a spurious lock`() {
    val application = ApplicationProvider.getApplicationContext<Application>()
    val existing = fakeDevice("/dev/bus/usb/001/020", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_HID)
    val usbManager = application.getSystemService(UsbManager::class.java)
    shadowOf(usbManager).addOrUpdateUsbDevice(existing, false)

    UsbLockReceiver.register(application)
    shadowOf(Looper.getMainLooper()).idle()
    assertFalse(KeyCachingService.isLocked())

    application.sendBroadcast(attached(existing))
    shadowOf(Looper.getMainLooper()).idle()
    assertFalse(KeyCachingService.isLocked())

    application.sendBroadcast(detached(existing))
    shadowOf(Looper.getMainLooper()).idle()
    assertFalse(KeyCachingService.isLocked())

    application.sendBroadcast(attached(existing))
    shadowOf(Looper.getMainLooper()).idle()
    assertTrue(KeyCachingService.isLocked())
    assertEquals(1, shadowOf(application).broadcastIntents.count { it.action == KeyCachingService.CLEAR_KEY_EVENT })
  }

  @Test
  fun `reconcile removes stale names and dispatches newly observed devices once`() {
    val receiver = UsbLockReceiver()
    val stale = fakeDevice("/dev/bus/usb/001/025", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_MASS_STORAGE)
    val arrived = fakeDevice("/dev/bus/usb/001/026", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_HID)

    receiver.seedAttachedDevices(listOf(stale))
    assertEquals(UsbLockMode.HOST_NON_AUDIO.mask, receiver.reconcileAttachedDevices(listOf(arrived)))
    assertEquals(0, receiver.reconcileAttachedDevices(listOf(arrived)))
    // Because stale was pruned when missing from snapshot, a later attachment on that path rises again.
    assertEquals(UsbLockMode.HOST_NON_AUDIO.mask, receiver.reconcileAttachedDevices(listOf(arrived, stale)))
  }

  @Test
  fun `detach and reattach or attaching a second non-audio device triggers a rising edge`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val receiver = UsbLockReceiver()
    val first = fakeDevice("/dev/bus/usb/001/030", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_MASS_STORAGE)
    val second = fakeDevice("/dev/bus/usb/001/031", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_HID)

    receiver.seedAttachedDevices(listOf(first))
    receiver.onReceive(context, attached(first))
    assertFalse(KeyCachingService.isLocked())

    // A second distinct non-audio device attached alongside the first triggers a lock.
    receiver.onReceive(context, attached(second))
    assertTrue(KeyCachingService.isLocked())
    unlockForTest()

    // Duplicate attach without detach does not trigger again.
    receiver.onReceive(context, attached(second))
    assertFalse(KeyCachingService.isLocked())

    // Detach clears tracking so reattach triggers a fresh rising edge.
    receiver.onReceive(context, detached(second))
    assertFalse(KeyCachingService.isLocked())
    receiver.onReceive(context, attached(second))
    assertTrue(KeyCachingService.isLocked())
  }

  @Test
  fun `missing device extra, disabled mode, and missing passphrase do not lock`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val receiver = UsbLockReceiver()
    val hid = fakeDevice("/dev/bus/usb/001/040", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_HID)

    receiver.onReceive(context, Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED))
    receiver.onReceive(context, Intent(UsbManager.ACTION_USB_DEVICE_DETACHED))
    assertFalse(KeyCachingService.isLocked())

    every { molly.usbLockModes } returns UsbLockMode.ADB.mask
    receiver.onReceive(context, attached(hid))
    assertFalse(KeyCachingService.isLocked())

    // Enabling HOST_NON_AUDIO after attach waits for detach + reattach.
    every { molly.usbLockModes } returns UsbLockMode.HOST_NON_AUDIO.mask
    receiver.onReceive(context, attached(hid))
    assertFalse(KeyCachingService.isLocked())

    PlainTextKeyValueStore.passphraseLockEnabled = false
    receiver.onReceive(context, detached(hid))
    receiver.onReceive(context, attached(hid))
    assertFalse(KeyCachingService.isLocked())
  }

  @Test
  fun `pure audio host devices lock only when HOST_AUDIO is enabled and seed without spurious lock`() {
    val application = ApplicationProvider.getApplicationContext<Application>()
    every { molly.usbLockModes } returns UsbLockMode.HOST_AUDIO.mask
    val audioControl = UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_AUDIO_CONTROL
    val audioStreaming = UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_AUDIO_STREAMING
    val midiStreaming = UsbConstants.USB_CLASS_AUDIO to UsbLockReceiver.USB_SUBCLASS_MIDI_STREAMING

    val existingAudio = fakeAudioDevice("/dev/bus/usb/001/050", UsbConstants.USB_CLASS_PER_INTERFACE, audioControl, audioStreaming)
    val newAudio = fakeAudioDevice("/dev/bus/usb/001/051", UsbConstants.USB_CLASS_MISC, audioControl, audioStreaming)
    val composite = fakeAudioDevice("/dev/bus/usb/001/052", UsbConstants.USB_CLASS_PER_INTERFACE, audioControl, audioStreaming, UsbConstants.USB_CLASS_HID to 0)
    val midi = fakeAudioDevice("/dev/bus/usb/001/053", UsbConstants.USB_CLASS_PER_INTERFACE, audioControl, midiStreaming)

    val receiver = UsbLockReceiver()
    receiver.seedAttachedDevices(listOf(existingAudio))
    receiver.onReceive(application, attached(existingAudio))
    assertFalse(KeyCachingService.isLocked())

    // Composite audio + HID and MIDI devices emit HOST_NON_AUDIO, not HOST_AUDIO.
    receiver.onReceive(application, attached(composite))
    receiver.onReceive(application, attached(midi))
    assertFalse(KeyCachingService.isLocked())

    // Newly attached pure audio adapter triggers HOST_AUDIO.
    receiver.onReceive(application, attached(newAudio))
    assertTrue(KeyCachingService.isLocked())
    unlockForTest()

    // Duplicate attach without detach does not trigger again; detach + reattach does.
    receiver.onReceive(application, attached(newAudio))
    assertFalse(KeyCachingService.isLocked())
    receiver.onReceive(application, detached(newAudio))
    receiver.onReceive(application, attached(newAudio))
    assertTrue(KeyCachingService.isLocked())
  }

  private fun attached(device: UsbDevice): Intent =
    Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device)

  private fun detached(device: UsbDevice): Intent =
    Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, device)

  private fun fakeDevice(name: String, deviceClass: Int, vararg interfaceClasses: Int): UsbDevice =
    fakeAudioDevice(name, deviceClass, *interfaceClasses.map { it to 0 }.toTypedArray())

  private fun fakeAudioDevice(name: String, deviceClass: Int, vararg interfacesSpec: Pair<Int, Int>): UsbDevice {
    val interfaces = interfacesSpec.map { (interfaceClass, interfaceSubclass) ->
      mockk<UsbInterface> {
        every { this@mockk.interfaceClass } returns interfaceClass
        every { this@mockk.interfaceSubclass } returns interfaceSubclass
      }
    }
    return mockk<UsbDevice> {
      every { deviceName } returns name
      every { this@mockk.deviceClass } returns deviceClass
      every { interfaceCount } returns interfaces.size
      interfaces.forEachIndexed { index, usbInterface ->
        every { getInterface(index) } returns usbInterface
      }
    }
  }

  private fun unlockForTest() {
    KeyCachingService.clearMasterSecret()
    KeyCachingService.setMasterSecret(mockk<MasterSecret>(relaxed = true))
  }
}
