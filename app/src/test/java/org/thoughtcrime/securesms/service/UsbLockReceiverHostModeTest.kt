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
  fun `pure audio dongles are skipped across audio device classes`() {
    assertTrue(UsbLockReceiver.isPureAudioUsbDevice(UsbConstants.USB_CLASS_PER_INTERFACE, listOf(UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_AUDIO)))
    assertTrue(UsbLockReceiver.isPureAudioUsbDevice(UsbConstants.USB_CLASS_AUDIO, listOf(UsbConstants.USB_CLASS_AUDIO)))
    assertTrue(UsbLockReceiver.isPureAudioUsbDevice(UsbConstants.USB_CLASS_MISC, listOf(UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_AUDIO)))

    val context = ApplicationProvider.getApplicationContext<Application>()
    val receiver = UsbLockReceiver()
    receiver.onReceive(context, attached(fakeDevice("/dev/bus/usb/001/002", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_AUDIO)))
    assertFalse(KeyCachingService.isLocked())

    receiver.onReceive(context, attached(fakeDevice("/dev/bus/usb/001/003", UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_AUDIO)))
    assertFalse(KeyCachingService.isLocked())

    receiver.onReceive(context, attached(fakeDevice("/dev/bus/usb/001/004", UsbConstants.USB_CLASS_MISC, UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_AUDIO)))
    assertFalse(KeyCachingService.isLocked())
  }

  @Test
  fun `composite audio plus HID device triggers lock`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val receiver = UsbLockReceiver()
    val composite = fakeDevice(
      name = "/dev/bus/usb/001/005",
      deviceClass = UsbConstants.USB_CLASS_PER_INTERFACE,
      UsbConstants.USB_CLASS_AUDIO,
      UsbConstants.USB_CLASS_AUDIO,
      UsbConstants.USB_CLASS_HID
    )

    assertFalse(UsbLockReceiver.isPureAudioUsbDevice(composite))
    receiver.onReceive(context, attached(composite))
    assertTrue(KeyCachingService.isLocked())
  }

  @Test
  fun `HID, storage, CDC, hub, vendor-specific, spoofed device class, and empty interfaces trigger lock`() {
    val nonAudioDevices = listOf(
      fakeDevice("/dev/bus/usb/001/010", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_HID),
      fakeDevice("/dev/bus/usb/001/011", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_MASS_STORAGE),
      fakeDevice("/dev/bus/usb/001/012", UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA),
      fakeDevice("/dev/bus/usb/001/013", UsbConstants.USB_CLASS_HUB, UsbConstants.USB_CLASS_HUB),
      fakeDevice("/dev/bus/usb/001/014", UsbConstants.USB_CLASS_VENDOR_SPEC, UsbConstants.USB_CLASS_VENDOR_SPEC),
      fakeDevice("/dev/bus/usb/001/015", UsbConstants.USB_CLASS_HUB, UsbConstants.USB_CLASS_AUDIO),
      fakeDevice("/dev/bus/usb/001/016", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_VENDOR_SPEC),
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
    val existingAudio = fakeDevice("/dev/bus/usb/001/050", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_AUDIO)
    val newAudio = fakeDevice("/dev/bus/usb/001/051", UsbConstants.USB_CLASS_MISC, UsbConstants.USB_CLASS_AUDIO)
    val composite = fakeDevice("/dev/bus/usb/001/052", UsbConstants.USB_CLASS_PER_INTERFACE, UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_HID)

    val receiver = UsbLockReceiver()
    receiver.seedAttachedDevices(listOf(existingAudio))
    receiver.onReceive(application, attached(existingAudio))
    assertFalse(KeyCachingService.isLocked())

    // Composite audio + HID emits HOST_NON_AUDIO, not HOST_AUDIO.
    receiver.onReceive(application, attached(composite))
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

  private fun fakeDevice(name: String, deviceClass: Int, vararg interfaceClasses: Int): UsbDevice {
    val interfaces = interfaceClasses.map { interfaceClass ->
      mockk<UsbInterface> {
        every { this@mockk.interfaceClass } returns interfaceClass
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
