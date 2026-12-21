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
      UsbManager.ACTION_USB_DEVICE_ATTACHED -> updateHostDeviceAttached(intent)
      UsbManager.ACTION_USB_DEVICE_DETACHED -> updateHostDeviceDetached(intent)
      else -> 0
    }

    // Consume every observed edge, even with no selected triggers or a locked key cache.
    if (!isInitialStickyBroadcast && risingModes != 0) {
      KeyCachingService.onUsbModesConnected(context, risingModes)
    }
  }

  internal fun seedAttachedDevices(devices: Collection<UsbDevice>) {
    for (device in devices) {
      if (isPureAudioUsbDevice(device)) {
        attachedAudioDevices.add(device.deviceName)
      } else {
        attachedNonAudioDevices.add(device.deviceName)
      }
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

  private fun updateHostDeviceAttached(intent: Intent): Int {
    val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java) ?: return 0
    return if (isPureAudioUsbDevice(device)) {
      if (attachedAudioDevices.add(device.deviceName)) UsbLockMode.HOST_AUDIO.mask else 0
    } else {
      if (attachedNonAudioDevices.add(device.deviceName)) UsbLockMode.HOST_NON_AUDIO.mask else 0
    }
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

    /**
     * Returns true only when [device] exposes a non-empty set of strictly [UsbConstants.USB_CLASS_AUDIO]
     * interfaces and no non-audio device class. USB_CLASS_MISC is allowed at the device level because
     * Interface Association Descriptor (IAD) audio-only DACs commonly report it.
     */
    internal fun isPureAudioUsbDevice(device: UsbDevice): Boolean {
      val interfaceClasses = List(device.interfaceCount.coerceAtLeast(0)) { index ->
        device.getInterface(index).interfaceClass
      }
      return isPureAudioUsbDevice(device.deviceClass, interfaceClasses)
    }

    internal fun isPureAudioUsbDevice(deviceClass: Int, interfaceClasses: List<Int>): Boolean {
      val allowedDeviceClass = deviceClass == UsbConstants.USB_CLASS_PER_INTERFACE ||
        deviceClass == UsbConstants.USB_CLASS_AUDIO ||
        deviceClass == UsbConstants.USB_CLASS_MISC
      return allowedDeviceClass &&
        interfaceClasses.isNotEmpty() &&
        interfaceClasses.all { it == UsbConstants.USB_CLASS_AUDIO }
    }

    @JvmStatic
    @MainThread
    fun register(application: Application) {
      val receiver = UsbLockReceiver()
      application.getSystemService(UsbManager::class.java)?.deviceList?.values?.let { devices ->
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
    }
  }
}
