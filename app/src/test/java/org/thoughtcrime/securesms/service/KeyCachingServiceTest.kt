package org.thoughtcrime.securesms.service

import android.app.AlarmManager
import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.BatteryManager
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.appsettings.collie.UsbLockMode
import org.signal.core.util.eventbus.EventBus
import org.signal.core.util.logging.Log
import org.signal.devicetransfer.TransferStatus
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.crypto.MasterSecret
import org.thoughtcrime.securesms.events.WebRtcViewModel
import org.thoughtcrime.securesms.keyvalue.MollyValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.migrations.ApplicationMigrations
import org.thoughtcrime.securesms.notifications.NotificationChannels
import org.thoughtcrime.securesms.preferences.widgets.PassphraseLockTriggerPreference
import org.thoughtcrime.securesms.testutil.EmptyLogger
import org.thoughtcrime.securesms.util.DynamicTheme
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [33])
class KeyCachingServiceTest {
  private lateinit var molly: MollyValues

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    mockkStatic(NotificationChannels::class, DynamicTheme::class, ApplicationMigrations::class)
    mockkObject(SignalStore)
    // KeyCachingService reads the lock switch from PlainTextKeyValueStore and the trigger and timeout from MollyValues.
    val context = ApplicationProvider.getApplicationContext<Application>()
    PlainTextKeyValueStore.init(context.getSharedPreferences("key-caching-service-test", Context.MODE_PRIVATE), BuildConfig.VERSION_CODE)
    PlainTextKeyValueStore.passphraseLockEnabled = true
    molly = mockk<MollyValues>()
    every { SignalStore.molly } returns molly
    every { molly.passphraseLockTrigger } returns PassphraseLockTriggerPreference(setOf("timeout"))
    every { molly.passphraseLockTimeout } returns 60L
    every { molly.appInactivityLockEnabled } returns false
    every { molly.appInactivityLockTimeout } returns 10L
    every { molly.usbLockModes } returns 0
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
  fun `denied wipe service start stops the key cache and exits after clearing the key`() {
    val application = ApplicationProvider.getApplicationContext<Application>()
    val events = mutableListOf<String>()
    val context = object : ContextWrapper(application) {
      override fun startForegroundService(service: Intent): ComponentName {
        assertEquals(WipeMemoryService::class.java.name, service.component?.className)
        events += "start wipe"
        throw ForegroundServiceStartNotAllowedException("background start denied")
      }

      override fun stopService(service: Intent): Boolean {
        assertEquals(KeyCachingService::class.java.name, service.component?.className)
        assertTrue(KeyCachingService.isLocked())
        events += "stop cache"
        return true
      }
    }

    // ApplicationContext clears the master secret before requesting the restart.
    KeyCachingService.clearMasterSecret()
    WipeMemoryService.run(context, true) {
      assertTrue(KeyCachingService.isLocked())
      events += "exit"
    }

    assertEquals(listOf("start wipe", "stop cache", "exit"), events)
  }

  @Test
  fun `refused foreground promotion retains a timeout alarm after screen unlock and service destruction`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val controller = Robolectric.buildService(KeyCachingService::class.java).create()
    val service = controller.get()
    shadowOf(service).setThrowInStartForeground(ForegroundServiceStartNotAllowedException("refused"))
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val before = SystemClock.elapsedRealtime()

    KeyCachingService::class.java.getDeclaredMethod("foregroundService").apply { isAccessible = true }.invoke(service)

    val alarm = requireNotNull(shadowOf(alarmManager).peekNextScheduledAlarm())
    assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.type)
    assertTrue(alarm.triggerAtTime >= before + 60_000L)
    assertTrue(alarm.triggerAtTime <= SystemClock.elapsedRealtime() + 60_000L)
    assertEquals(KeyCachingService::class.java.name, shadowOf(alarm.operation).savedIntent.component?.className)
    assertEquals(BuildConfig.APPLICATION_ID + ".service.action.PASSPHRASE_EXPIRED_EVENT", shadowOf(alarm.operation).savedIntent.action)
    context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
    context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
    controller.destroy()
    assertNotNull(shadowOf(alarmManager).peekNextScheduledAlarm())
  }

  @Test
  fun `successful retry cancels fallback alarm when screen is on and unlocked`() {
    assertRetryAlarm(interactive = true, locked = false, expectAlarm = false)
  }

  @Test
  fun `successful retry keeps fallback alarm when screen is off`() {
    assertRetryAlarm(interactive = false, locked = false, expectAlarm = true)
  }

  @Test
  fun `successful retry keeps fallback alarm when keyguard is locked`() {
    assertRetryAlarm(interactive = true, locked = true, expectAlarm = true)
  }

  @Test
  fun `locked actionless request stops without promoting the service or caching a key`() {
    KeyCachingService.clearMasterSecret()
    mockkStatic(PlainTextKeyValueStore::class)
    val controller = Robolectric.buildService(KeyCachingService::class.java).create()
    val service = controller.get()

    try {
      val shadow = shadowOf(service)
      assertEquals(
        KeyCachingService.START_NOT_STICKY,
        service.onStartCommand(Intent(service, KeyCachingService::class.java), 0, 42)
      )

      assertTrue(KeyCachingService.isLocked())
      assertTrue(shadow.isStoppedBySelf)
      verify(exactly = 0) { PlainTextKeyValueStore.passphraseLockEnabled }
      verify(exactly = 0) { NotificationChannels.getInstance() }
    } finally {
      controller.destroy()
      unmockkStatic(PlainTextKeyValueStore::class)
    }
  }

  @Test
  fun `app interaction extends inactivity deadline without scheduling a screen-off alarm`() {
    withInactivityLock { context ->
      val alarmManager = context.getSystemService(AlarmManager::class.java)
      idle(9)
      KeyCachingService.onAppInteraction()
      idle(9)
      assertFalse(KeyCachingService.isLocked())
      assertNull(shadowOf(alarmManager).peekNextScheduledAlarm())
      idle(1)
      assertTrue(KeyCachingService.isLocked())
    }
  }

  @Test
  fun `import replaces the existing screen off alarm and disarms it when disabled`() {
    withInactivityLock { context ->
      val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
      context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
      idle(0)
      assertNotNull(alarms.peekNextScheduledAlarm())
      every { molly.passphraseLockTimeout } returns 15L
      KeyCachingService.onScreenOffSettingsChanged()
      assertEquals(SystemClock.elapsedRealtime() + 15_000L, requireNotNull(alarms.peekNextScheduledAlarm()).triggerAtTime)
      every { molly.passphraseLockTrigger } returns PassphraseLockTriggerPreference(emptySet())
      KeyCachingService.onScreenOffSettingsChanged()
      assertNull(alarms.peekNextScheduledAlarm())
    }
  }

  @Test
  fun `screen off and keyguard suspend inactivity until the device is unlocked`() {
    withInactivityLock { context ->
      every { molly.passphraseLockTrigger } returns PassphraseLockTriggerPreference(emptySet())
      val keyguard = context.getSystemService(KeyguardManager::class.java)
      idle(7)
      context.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
      idle(15)
      assertFalse(KeyCachingService.isLocked())

      shadowOf(keyguard).setKeyguardLocked(true)
      context.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
      idle(15)
      assertFalse(KeyCachingService.isLocked())

      shadowOf(keyguard).setKeyguardLocked(false)
      context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
      idle(9)
      assertFalse(KeyCachingService.isLocked())
      idle(1)
      assertTrue(KeyCachingService.isLocked())
    }
  }

  @Test
  fun `active user call pauses inactivity lock and restarts countdown after call ends`() {
    withInactivityLock(scheduleFallback = true) { context ->
      val alarmManager = context.getSystemService(AlarmManager::class.java)
      val screenOffAlarm = requireNotNull(shadowOf(alarmManager).peekNextScheduledAlarm())
      val call = mockk<WebRtcViewModel> {
        every { state } returns WebRtcViewModel.State.CALL_CONNECTED
        every { groupState } returns WebRtcViewModel.GroupCallState.IDLE
      }
      EventBus.default.postSticky(call)
      try {
        idle(20)
        assertFalse(KeyCachingService.isLocked())
        assertEquals(screenOffAlarm, shadowOf(alarmManager).peekNextScheduledAlarm())
      } finally {
        EventBus.default.removeStickyEvent(call)
      }

      // After the call ends, the full inactivity timeout runs from the last in-call check.
      idle(9)
      assertFalse(KeyCachingService.isLocked())
      idle(1)
      assertTrue(KeyCachingService.isLocked())
      assertNull(shadowOf(alarmManager).peekNextScheduledAlarm())
    }
  }

  @Test
  fun `connected group call pauses inactivity lock`() {
    withInactivityLock {
      val call = mockk<WebRtcViewModel> {
        every { state } returns WebRtcViewModel.State.CALL_PRE_JOIN
        every { groupState } returns WebRtcViewModel.GroupCallState.CONNECTED_AND_JOINED
      }
      EventBus.default.postSticky(call)
      try {
        idle(20)
        assertFalse(KeyCachingService.isLocked())
      } finally {
        EventBus.default.removeStickyEvent(call)
      }
    }
  }

  @Test
  fun `unanswered incoming call does not prevent inactivity lock`() {
    withInactivityLock {
      val call = mockk<WebRtcViewModel> {
        every { state } returns WebRtcViewModel.State.CALL_INCOMING
        every { groupState } returns WebRtcViewModel.GroupCallState.IDLE
      }
      EventBus.default.postSticky(call)
      try {
        idle(10)
        assertTrue(KeyCachingService.isLocked())
      } finally {
        EventBus.default.removeStickyEvent(call)
      }
    }
  }

  @Test
  fun `guarded inactivity keeps the independent screen-off alarm until locking succeeds`() {
    withInactivityLock(scheduleFallback = true) { context ->
      val alarmManager = context.getSystemService(AlarmManager::class.java)
      val screenOffAlarm = requireNotNull(shadowOf(alarmManager).peekNextScheduledAlarm())
      every { ApplicationMigrations.isUpdate(any()) } returns true
      every { ApplicationMigrations.isUiBlockingMigrationRunning() } returns true
      idle(10)
      assertFalse(KeyCachingService.isLocked())
      assertEquals(screenOffAlarm, shadowOf(alarmManager).peekNextScheduledAlarm())
      every { ApplicationMigrations.isUiBlockingMigrationRunning() } returns false
      val transfer = TransferStatus.networkConnected()
      EventBus.default.postSticky(transfer)
      try {
        idle(5)
        assertFalse(KeyCachingService.isLocked())
        assertEquals(screenOffAlarm, shadowOf(alarmManager).peekNextScheduledAlarm())
      } finally {
        EventBus.default.removeStickyEvent(transfer)
      }
      idle(5)
      assertTrue(KeyCachingService.isLocked())
      assertNull(shadowOf(alarmManager).peekNextScheduledAlarm())
    }
  }

  @Test
  @Suppress("DEPRECATION")
  fun `USB power present at registration is only a baseline and reconnect locks without a running service`() {
    val application = ApplicationProvider.getApplicationContext<Application>()
    every { molly.usbLockModes } returns UsbLockMode.POWER.mask
    val initialBatteryState = batteryState(BatteryManager.BATTERY_PLUGGED_USB)
    application.sendStickyBroadcast(initialBatteryState)
    try {
      UsbLockReceiver.register(application)
      idle(0)
      application.sendBroadcast(batteryState(BatteryManager.BATTERY_PLUGGED_USB))
      idle(0)
      assertFalse(KeyCachingService.isLocked())

      application.sendBroadcast(batteryState(BatteryManager.BATTERY_PLUGGED_AC))
      idle(0)
      assertFalse(KeyCachingService.isLocked())

      application.sendBroadcast(batteryState(BatteryManager.BATTERY_PLUGGED_USB))
      idle(0)
      assertTrue(KeyCachingService.isLocked())
      val lockEvents = shadowOf(application).broadcastIntents.filter { it.action == KeyCachingService.CLEAR_KEY_EVENT }
      assertEquals(1, lockEvents.size)
      assertFalse(lockEvents.single().getBooleanExtra(KeyCachingService.EXTRA_KEY_EXPIRED, true))

      unlockForTest()
      application.sendBroadcast(batteryState(BatteryManager.BATTERY_PLUGGED_USB))
      idle(0)
      assertFalse(KeyCachingService.isLocked())
    } finally {
      application.removeStickyBroadcast(initialBatteryState)
    }
  }

  @Test
  fun `enabling USB power lock while connected waits for a new connection`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val receiver = UsbLockReceiver()
    receiver.onReceive(context, batteryState(BatteryManager.BATTERY_PLUGGED_USB))
    assertFalse(KeyCachingService.isLocked())

    every { molly.usbLockModes } returns UsbLockMode.POWER.mask
    receiver.onReceive(context, batteryState(BatteryManager.BATTERY_PLUGGED_USB))
    assertFalse(KeyCachingService.isLocked())

    receiver.onReceive(context, batteryState(0))
    receiver.onReceive(context, batteryState(BatteryManager.BATTERY_PLUGGED_WIRELESS))
    assertFalse(KeyCachingService.isLocked())
    receiver.onReceive(context, batteryState(BatteryManager.BATTERY_PLUGGED_USB))
    assertTrue(KeyCachingService.isLocked())
  }

  @Test
  fun `a USB power connection is ignored when there is no configured passphrase or the key is locked`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val receiver = UsbLockReceiver()
    every { molly.usbLockModes } returns UsbLockMode.POWER.mask
    PlainTextKeyValueStore.passphraseLockEnabled = false
    receiver.onReceive(context, batteryState(BatteryManager.BATTERY_PLUGGED_USB))
    assertFalse(KeyCachingService.isLocked())

    PlainTextKeyValueStore.passphraseLockEnabled = true
    KeyCachingService.clearMasterSecret()
    receiver.onReceive(context, batteryState(0))
    receiver.onReceive(context, batteryState(BatteryManager.BATTERY_PLUGGED_USB))
    assertTrue(KeyCachingService.isLocked())

    unlockForTest()
    receiver.onReceive(context, batteryState(BatteryManager.BATTERY_PLUGGED_USB))
    assertFalse(KeyCachingService.isLocked())
  }

  @Test
  @Suppress("DEPRECATION")
  fun `sticky USB functions are consumed and one snapshot locks once for multiple matching edges`() {
    val application = ApplicationProvider.getApplicationContext<Application>()
    every { molly.usbLockModes } returns (UsbLockMode.POWER.mask or UsbLockMode.MTP.mask or UsbLockMode.ADB.mask or UsbLockMode.PTP.mask)
    val initialModes = usbState(true, "mtp")
    val initialPower = batteryState(BatteryManager.BATTERY_PLUGGED_USB)
    application.sendStickyBroadcast(initialModes)
    application.sendStickyBroadcast(initialPower)
    try {
      UsbLockReceiver.register(application)
      idle(0)
      application.sendBroadcast(usbState(true, "mtp"))
      application.sendBroadcast(batteryState(BatteryManager.BATTERY_PLUGGED_USB))
      idle(0)
      assertFalse(KeyCachingService.isLocked())

      application.sendBroadcast(usbState(true, "mtp", "adb", "ptp"))
      idle(0)
      assertTrue(KeyCachingService.isLocked())
      assertEquals(1, shadowOf(application).broadcastIntents.count { it.action == KeyCachingService.CLEAR_KEY_EVENT })
    } finally {
      application.removeStickyBroadcast(initialModes)
      application.removeStickyBroadcast(initialPower)
    }
  }

  @Test
  fun `gadget edges survive power overlap while RNDIS and NCM share one trigger`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val receiver = UsbLockReceiver()
    every { molly.usbLockModes } returns (UsbLockMode.POWER.mask or UsbLockMode.TETHERING.mask or UsbLockMode.ACCESSORY.mask)

    receiver.onReceive(context, batteryState(BatteryManager.BATTERY_PLUGGED_USB))
    assertTrue(KeyCachingService.isLocked())
    receiver.onReceive(context, usbState(true, "rndis"))
    unlockForTest()
    receiver.onReceive(context, usbState(true, "ncm"))
    assertFalse(KeyCachingService.isLocked())
    receiver.onReceive(context, usbState(true, "ncm", "accessory"))
    assertTrue(KeyCachingService.isLocked())
    unlockForTest()

    receiver.onReceive(context, usbState(false, "ncm", "accessory"))
    assertFalse(KeyCachingService.isLocked())
    receiver.onReceive(context, usbState(true, "ncm"))
    assertTrue(KeyCachingService.isLocked())
  }

  private fun usbState(connected: Boolean, vararg functions: String): Intent =
    Intent(UsbLockReceiver.USB_STATE).putExtra("connected", connected).apply {
      functions.forEach { putExtra(it, true) }
    }

  private fun batteryState(powerSource: Int): Intent =
    Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_PLUGGED, powerSource)

  private fun unlockForTest() {
    KeyCachingService.clearMasterSecret()
    KeyCachingService.setMasterSecret(mockk<MasterSecret>(relaxed = true))
  }

  @Test
  fun `service recreation with a cached key starts a fresh inactivity countdown`() {
    withInactivityLock {
      idle(9)
      assertFalse(KeyCachingService.isLocked())
    }
    val controller = Robolectric.buildService(KeyCachingService::class.java).create()
    try {
      idle(9)
      assertFalse(KeyCachingService.isLocked())
      idle(1)
      assertTrue(KeyCachingService.isLocked())
    } finally {
      controller.destroy()
    }
  }

  private fun withInactivityLock(scheduleFallback: Boolean = false, test: (Context) -> Unit) {
    val context = ApplicationProvider.getApplicationContext<Application>()
    shadowOf(context.getSystemService(PowerManager::class.java)).setIsInteractive(true)
    shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
    every { molly.appInactivityLockEnabled } returns true
    val controller = Robolectric.buildService(KeyCachingService::class.java).create()
    try {
      if (scheduleFallback) {
        shadowOf(controller.get()).setThrowInStartForeground(ForegroundServiceStartNotAllowedException("refused"))
        KeyCachingService::class.java.getDeclaredMethod("foregroundService").apply { isAccessible = true }.invoke(controller.get())
      }
      test(context)
    } finally {
      controller.destroy()
    }
  }

  private fun idle(seconds: Long) {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
  }

  private fun assertRetryAlarm(interactive: Boolean, locked: Boolean, expectAlarm: Boolean) {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val controller = Robolectric.buildService(KeyCachingService::class.java).create()
    val service = controller.get()
    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    shadowOf(powerManager).setIsInteractive(interactive)
    shadowOf(keyguardManager).setKeyguardLocked(locked)
    val foregroundService = KeyCachingService::class.java.getDeclaredMethod("foregroundService").apply { isAccessible = true }

    try {
      shadowOf(service).setThrowInStartForeground(ForegroundServiceStartNotAllowedException("refused"))
      foregroundService.invoke(service)
      val fallback = shadowOf(alarmManager).peekNextScheduledAlarm()
      assertNotNull(fallback)

      shadowOf(service).setThrowInStartForeground(null)
      foregroundService.invoke(service)

      if (expectAlarm) {
        assertEquals(fallback, shadowOf(alarmManager).peekNextScheduledAlarm())
      } else {
        assertNull(shadowOf(alarmManager).peekNextScheduledAlarm())
      }
    } finally {
      controller.destroy()
    }
  }
}
