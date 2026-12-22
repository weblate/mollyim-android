/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.service

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.BatteryManager
import android.os.Build
import androidx.annotation.MainThread
import androidx.core.content.IntentCompat
import org.signal.appsettings.collie.UsbLockMode

/** Observes Android's USB power, gadget-function, and host-mode peripheral snapshots while the process is alive. */
internal class UsbLockReceiver : BroadcastReceiver() {
  private var onUsbPower = false
  private var gadgetModes = 0
  private val attachedNonAudioDevices = mutableSetOf<String>()
  private val attachedAudioDevices = mutableSetOf<String>()

  override fun onReceive(context: Context, intent: Intent) {
    val risingModes = when (intent.action) {
      Intent.ACTION_BATTERY_CHANGED -> updateUsbPower(intent)
      USB_STATE -> updateGadgetModes(intent)
      UsbManager.ACTION_USB_DEVICE_ATTACHED -> updateHostDeviceAttached(context, intent)
      UsbManager.ACTION_USB_DEVICE_DETACHED -> updateHostDeviceDetached(intent)
      else -> 0
    }

    // Consume every observed edge, even with no selected triggers or a locked key cache.
    if (!isInitialStickyBroadcast && risingModes != 0) {
      KeyCachingService.onUsbModesConnected(context, risingModes)
    }
  }

  internal fun seedAttachedDevices(devices: Collection<UsbDevice>) {
    attachedAudioDevices.clear()
    attachedNonAudioDevices.clear()
    for (device in devices) {
      if (isPureAudioUsbDevice(device)) {
        attachedAudioDevices.add(device.deviceName)
      } else {
        attachedNonAudioDevices.add(device.deviceName)
      }
    }
  }

  /**
   * Reconciles tracked host devices against a fresh [UsbManager.deviceList] snapshot after registration,
   * removing stale names and returning any rising modes for devices attached during the registration window.
   */
  internal fun reconcileAttachedDevices(devices: Collection<UsbDevice>): Int {
    val currentNames = devices.mapTo(HashSet(devices.size)) { it.deviceName }
    attachedAudioDevices.retainAll(currentNames)
    attachedNonAudioDevices.retainAll(currentNames)

    var risingModes = 0
    for (device in devices) {
      val mode = recordAttachedDevice(device)
      risingModes = risingModes or mode
    }
    return risingModes
  }

  private fun recordAttachedDevice(device: UsbDevice): Int {
    return if (isPureAudioUsbDevice(device)) {
      attachedNonAudioDevices.remove(device.deviceName)
      if (attachedAudioDevices.add(device.deviceName)) UsbLockMode.HOST_AUDIO.mask else 0
    } else {
      attachedAudioDevices.remove(device.deviceName)
      if (attachedNonAudioDevices.add(device.deviceName)) UsbLockMode.HOST_NON_AUDIO.mask else 0
    }
  }

  private fun updateUsbPower(intent: Intent): Int {
    val powerSource = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
    if (powerSource == -1) return 0

    val previous = onUsbPower
    onUsbPower = powerSource == BatteryManager.BATTERY_PLUGGED_USB
    return if (onUsbPower && !previous) UsbLockMode.POWER.mask else 0
  }

  private fun updateGadgetModes(intent: Intent): Int {
    val previous = gadgetModes
    gadgetModes = 0
    if (intent.getBooleanExtra("connected", false)) {
      if (intent.getBooleanExtra("mtp", false)) gadgetModes = gadgetModes or UsbLockMode.MTP.mask
      if (intent.getBooleanExtra("ptp", false)) gadgetModes = gadgetModes or UsbLockMode.PTP.mask
      if (intent.getBooleanExtra("adb", false)) gadgetModes = gadgetModes or UsbLockMode.ADB.mask
      if (intent.getBooleanExtra("rndis", false) || intent.getBooleanExtra("ncm", false)) gadgetModes = gadgetModes or UsbLockMode.TETHERING.mask
      if (intent.getBooleanExtra("accessory", false)) gadgetModes = gadgetModes or UsbLockMode.ACCESSORY.mask
    }
    return gadgetModes and previous.inv()
  }

  private fun updateHostDeviceAttached(context: Context, intent: Intent): Int {
    val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return 0
    // Prune any stale device names missed during an earlier detach so bus-path reuse cannot suppress locks.
    val liveDevices = context.getSystemService(UsbManager::class.java)?.deviceList
    if (liveDevices != null && liveDevices.isNotEmpty()) {
      val liveNames = liveDevices.values.mapTo(HashSet(liveDevices.size)) { it.deviceName }
      attachedAudioDevices.retainAll(liveNames)
      attachedNonAudioDevices.retainAll(liveNames)
    }
    return recordAttachedDevice(device)
  }

  private fun updateHostDeviceDetached(intent: Intent): Int {
    val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return 0
    attachedAudioDevices.remove(device.deviceName)
    attachedNonAudioDevices.remove(device.deviceName)
    return 0
  }

  companion object {
    // AOSP defines this protected sticky action outside the public SDK. OEM support may vary.
    const val USB_STATE = "android.hardware.usb.action.USB_STATE"

    // USB Audio Class interface subclasses (AOSP UsbDescriptor).
    internal const val USB_SUBCLASS_AUDIO_CONTROL = 0x01
    internal const val USB_SUBCLASS_AUDIO_STREAMING = 0x02
    internal const val USB_SUBCLASS_MIDI_STREAMING = 0x03

    /**
     * Returns true only when [device] exposes a non-empty set of strictly [UsbConstants.USB_CLASS_AUDIO]
     * interfaces restricted to AudioControl (0x01) and AudioStreaming (0x02), includes at least one
     * AudioStreaming interface, and carries no non-audio device class. MIDI streaming (0x03),
     * unknown audio subclasses, and AudioControl-only stubs are classified as non-audio.
     * USB_CLASS_MISC is allowed at the device level because IAD audio-only DACs commonly report it.
     */
    internal fun isPureAudioUsbDevice(device: UsbDevice): Boolean {
      val interfaces = List(device.interfaceCount.coerceAtLeast(0)) { index ->
        val usbInterface = device.getInterface(index)
        usbInterface.interfaceClass to usbInterface.interfaceSubclass
      }
      return isPureAudioUsbDevice(device.deviceClass, interfaces)
    }

    internal fun isPureAudioUsbDevice(deviceClass: Int, interfaces: List<Pair<Int, Int>>): Boolean {
      val allowedDeviceClass = deviceClass == UsbConstants.USB_CLASS_PER_INTERFACE ||
        deviceClass == UsbConstants.USB_CLASS_AUDIO ||
        deviceClass == UsbConstants.USB_CLASS_MISC
      if (!allowedDeviceClass || interfaces.isEmpty()) return false

      var hasAudioStreaming = false
      for ((interfaceClass, interfaceSubclass) in interfaces) {
        if (interfaceClass != UsbConstants.USB_CLASS_AUDIO) return false
        when (interfaceSubclass) {
          USB_SUBCLASS_AUDIO_CONTROL -> Unit
          USB_SUBCLASS_AUDIO_STREAMING -> hasAudioStreaming = true
          else -> return false
        }
      }
      return hasAudioStreaming
    }

    @JvmStatic
    @MainThread
    fun register(application: Application) {
      val receiver = UsbLockReceiver()
      val usbManager = application.getSystemService(UsbManager::class.java)
      usbManager?.deviceList?.values?.let { devices ->
        receiver.seedAttachedDevices(devices)
      }
      val filter = IntentFilter().apply {
        addAction(Intent.ACTION_BATTERY_CHANGED)
        addAction(USB_STATE)
        addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
      }
      // The receiver gets both initial stickies as callbacks. The registration result holds only one.
      if (Build.VERSION.SDK_INT >= 33) {
        application.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
      } else {
        application.registerReceiver(receiver, filter)
      }
      // Reconcile immediately after registration to catch devices attached during the registration window.
      val risingAfterRegister = usbManager?.deviceList?.values?.let { devices ->
        receiver.reconcileAttachedDevices(devices)
      } ?: 0
      if (risingAfterRegister != 0) {
        KeyCachingService.onUsbModesConnected(application, risingAfterRegister)
      }
    }
  }
}
