/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package org.thoughtcrime.securesms.backup.settings

import android.app.Application
import android.app.KeyguardManager
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.core.models.recipients.RecipientId
import org.signal.core.models.storage.KeepMessagesDuration
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.calls.permissions.CallContext
import org.thoughtcrime.securesms.calls.permissions.CallPermission
import org.thoughtcrime.securesms.calls.permissions.CallPermissions
import org.thoughtcrime.securesms.database.SQLiteDatabase
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.net.ProxyType
import org.thoughtcrime.securesms.preferences.widgets.PassphraseLockTriggerPreference
import org.thoughtcrime.securesms.testutil.DirectExecutor
import org.thoughtcrime.securesms.testutil.MasterSecretRule
import org.thoughtcrime.securesms.util.SecurePreferenceManager

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class DeviceSettingsTest {
  @get:Rule val masterSecret = MasterSecretRule()

  private val context: Application
    get() = ApplicationProvider.getApplicationContext()

  @Before
  fun setUp() {
    PlainTextKeyValueStore.init(SecurePreferenceManager.getSecurePreferences(context), BuildConfig.VERSION_CODE)
    SignalStore.testInject(SignalStore(context, KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())))
    mockkObject(CollieFlags)
    every { CollieFlags.eventRetention } returns false
    every { CollieFlags.textOnlyMode } returns false
    every { CollieFlags.callSafety } returns false
    every { CollieFlags.inlineTranslation } returns false
  }

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
    SignalStore.testInject(null)
  }

  @Test
  fun selectedPoliciesStayDormantAndPreserveLocalTriggersAndTask() {
    PlainTextKeyValueStore.passphraseLockEnabled = false
    SignalStore.molly.passphraseLockTrigger = PassphraseLockTriggerPreference(setOf("future-trigger"))
    SignalStore.molly.roundSyncTaskId = 987654
    val enabled = "collie.passphrase.inactivity/enabled"
    val trigger = "pref_passphrase_lock_policy/screenOff"
    val sync = "pref_backup_round_sync_enabled"
    val applied = DeviceSettings.apply(
      context,
      mapOf(
        enabled to "true",
        trigger to "true",
        sync to "true",
        "pref_backup_round_sync_task_id" to "1",
        "pref_passphrase_lock" to "true",
        "collie.passphrase.inactivity/seconds" to "0",
        "pref_biometric_and_lock_notifications/lockNotifications" to "yes"
      )
    )
    assertEquals(setOf(enabled, trigger, sync), applied)
    assertTrue(DeviceSettings.dormant(context, enabled))
    assertFalse(PlainTextKeyValueStore.passphraseLockEnabled)
    assertEquals(setOf("timeout", "future-trigger"), SignalStore.molly.passphraseLockTrigger.triggers)
    assertEquals(300L, SignalStore.molly.appInactivityLockTimeout)
    assertEquals(987654, SignalStore.molly.roundSyncTaskId)
    val captured = DeviceSettings.capture(context)
    assertEquals("true", captured[enabled])
    assertEquals("true", captured[trigger])
    assertEquals("true", captured[sync])
    assertFalse(captured.containsKey("pref_backup_round_sync_task_id"))
    assertFalse(captured.values.any { it.contains("987654") })
    assertFalse(captured.containsKey("pref_passphrase_lock"))
  }

  @Test
  fun timerOverridesUseTheResolvedRecipientAndSkipUnmatchedChats() {
    every { CollieFlags.eventRetention } returns true
    val identity = "aci:10000000-0000-0000-0000-000000000001"
    val timer = DeviceChatSettings.TIMER
    val source = RecipientId.from(42)
    val target = RecipientId.from(73)
    mockkObject(StableRecipientKeys, SignalDatabase.Companion)
    try {
      every { StableRecipientKeys.forEachRecipient(any()) } answers { firstArg<(Long, Boolean) -> Unit>()(source.toLong(), false) }
      every { StableRecipientKeys.key(source) } returns identity
      every { StableRecipientKeys.resolve(identity) } returns target
      every { StableRecipientKeys.resolve("e164:+12345678") } returns null
      every { SignalDatabase.runInTransaction<Boolean>(any()) } answers { firstArg<(SQLiteDatabase) -> Boolean>()(mockk()) }
      SignalStore.settings.setExpireTimerNoticesOverride(source.toLong(), false)
      val captured = DeviceSettings.capture(context).filterKeys { it.startsWith("$timer/") }
      assertEquals(mapOf("$timer/$identity" to "false"), captured)
      SignalStore.settings.setExpireTimerNoticesOverride(source.toLong(), null)
      val applied = DeviceSettings.apply(context, captured + ("$timer/e164:+12345678" to "true"))
      assertEquals(captured.keys, applied)
      assertNull(SignalStore.settings.getExpireTimerNoticesOverride(source.toLong()))
      assertEquals(false, SignalStore.settings.getExpireTimerNoticesOverride(target.toLong()))
    } finally {
      unmockkObject(StableRecipientKeys, SignalDatabase.Companion)
    }
  }

  @Test
  fun textOnlyModeOverridesRoundTripByStableRecipientAndSkipUnmatchedChats() {
    every { CollieFlags.textOnlyMode } returns true
    val identity = "aci:10000000-0000-0000-0000-000000000001"
    val textOnly = DeviceChatSettings.TEXT_ONLY
    val source = RecipientId.from(42)
    val target = RecipientId.from(73)
    mockkObject(StableRecipientKeys, SignalDatabase.Companion)
    try {
      every { StableRecipientKeys.forEachRecipient(any()) } answers { firstArg<(Long, Boolean) -> Unit>()(source.toLong(), false) }
      every { StableRecipientKeys.key(source) } returns identity
      every { StableRecipientKeys.resolve(identity) } returns target
      every { StableRecipientKeys.resolve("e164:+12345678") } returns null
      every { SignalDatabase.runInTransaction<Boolean>(any()) } answers { firstArg<(SQLiteDatabase) -> Boolean>()(mockk()) }
      SignalStore.settings.setChatTextOnlyModeEnabled(source.toLong(), true)
      val captured = DeviceSettings.capture(context).filterKeys { it.startsWith("$textOnly/") }
      assertEquals(mapOf("$textOnly/$identity" to "true"), captured)
      SignalStore.settings.setChatTextOnlyModeEnabled(source.toLong(), false)
      val applied = DeviceSettings.apply(context, captured + ("$textOnly/e164:+12345678" to "true"))
      assertEquals(captured.keys, applied)
      assertFalse(SignalStore.settings.isChatTextOnlyModeEnabled(source.toLong()))
      assertTrue(SignalStore.settings.isChatTextOnlyModeEnabled(target.toLong()))
    } finally {
      unmockkObject(StableRecipientKeys, SignalDatabase.Companion)
    }
  }

  @Test
  fun importedCallPolicyKeepsTheLocalAnchorAndUnselectedBlocks() {
    every { CollieFlags.callSafety } returns true
    CallPermissions.setDefault(CallContext.GROUP, CallPermission.BLOCK)
    val before = SignalStore.callPermissions.read()
    val generation = CallPermissions.generation()
    mockkObject(SignalDatabase.Companion)
    try {
      every { SignalDatabase.runInTransaction<Unit>(any()) } answers { firstArg<(SQLiteDatabase) -> Unit>()(mockk()) }
      val selection = mapOf(DeviceCallSettings.DISABLED to "true", DeviceCallSettings.DIRECT to "BLOCK", DeviceCallSettings.ON_DEMAND to "true")
      assertEquals(selection.keys, DeviceSettings.apply(context, selection))
      val after = SignalStore.callPermissions.read()
      assertTrue(CallPermissions.generation() > generation)
      assertTrue(after.allCallingDisabled)
      assertTrue(SignalStore.callPermissions.isOnDemandCallingEnabled())
      assertEquals(CallPermission.BLOCK, after.directDefault)
      assertEquals(CallPermission.BLOCK, after.groupDefault)
      assertEquals(before.installation, after.installation)
      assertFalse(DeviceSettings.capture(context).containsValue(checkNotNull(after.installation)))
    } finally {
      unmockkObject(SignalDatabase.Companion)
    }
  }

  @Test
  fun proxyIsOneReviewedRouteWithNoCredentialsOrInvalidPorts() {
    val key = "network.proxy_and_delivery/proxy"
    val route = DeviceProxy(ProxyType.SOCKS5, "127.0.0.1", 9150)
    assertEquals(route.encode(), DeviceSettings.validate(context, key, route.encode()))
    assertTrue(DeviceSettings.warning(context, key, null, route.encode())!!.contains("127.0.0.1:9150"))
    for (invalid in listOf(route.copy(host = "user:pass@proxy"), route.copy(port = 0), route.copy(port = 65536), route.copy(host = "host/path"))) {
      assertNull(DeviceSettings.validate(context, key, invalid.encode()))
    }
    assertNull(DeviceSettings.validate(context, key, route.encode().replace("SOCKS5", "UNKNOWN")))
    assertNull(DeviceSettings.validate(context, "network.proxy_and_delivery/delivery", "UNIFIEDPUSH"))
  }

  @Test
  fun unsupportedOrMalformedPolicyDoesNotEnableABetaFeature() {
    val days = "settings.keep_messages_custom_days"
    val modes = "collie.passphrase.usb_modes"
    every { CollieFlags.usbLock } returns false
    every { CollieFlags.customMessageRetention } returns false
    assertNull(DeviceSettings.validate(context, days, "7"))
    assertNull(DeviceSettings.validate(context, modes, "MTP"))
    assertNull(DeviceSettings.validate(context, DeviceCallSettings.DISABLED, "false"))
    every { CollieFlags.usbLock } returns true
    every { CollieFlags.customMessageRetention } returns true
    assertEquals("POWER,ADB", DeviceSettings.validate(context, modes, "ADB,POWER"))
    assertEquals("HOST_NON_AUDIO", DeviceSettings.validate(context, modes, "HOST_NON_AUDIO"))
    assertEquals("HOST_AUDIO", DeviceSettings.validate(context, modes, "HOST_AUDIO"))
    assertEquals(
      "POWER,MTP,PTP,ADB,TETHERING,ACCESSORY,HOST_NON_AUDIO,HOST_AUDIO",
      DeviceSettings.validate(context, modes, "HOST_AUDIO,HOST_NON_AUDIO,ACCESSORY,TETHERING,ADB,PTP,MTP,POWER")
    )
    assertNull(DeviceSettings.validate(context, modes, "ADB,ADB"))
    assertNull(DeviceSettings.validate(context, modes, "UNKNOWN"))
    assertNull(DeviceSettings.validate(context, days, "0"))
    assertNull(DeviceSettings.validate(context, days, "-1"))
    assertNull(DeviceSettings.validate(context, days, (KeepMessagesDuration.MAX_CUSTOM_DAYS + 1).toString()))
    assertNull(DeviceSettings.validate(context, days, "106751992"))
    assertNull(DeviceSettings.validate(context, days, Int.MAX_VALUE.toString()))
    assertNull(DeviceSettings.validate(context, days, "9999999999"))
    assertEquals("7", DeviceSettings.validate(context, days, "007"))
    assertEquals(KeepMessagesDuration.MAX_CUSTOM_DAYS.toString(), DeviceSettings.validate(context, days, KeepMessagesDuration.MAX_CUSTOM_DAYS.toString()))
    assertTrue(DeviceSettings.warning(context, days, null, "7")!!.contains("7 days"))
    assertTrue(DeviceSettings.warning(context, DeviceCallSettings.DISABLED, "true", "false")!!.contains("Re-enables"))
    assertTrue(DeviceSettings.warning(context, DeviceCallSettings.GROUP, "BLOCK", "ALLOW")!!.contains("Confirm"))
  }

  @Test
  fun backupAuthAllowsDisablingWithoutScreenLockAndRequiresLockToEnable() {
    val key = "collie_backup_key_authentication"
    val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))

    keyguard.setIsDeviceSecure(false)
    assertEquals("false", DeviceSettings.validate(context, key, "false"))
    assertNull(DeviceSettings.validate(context, key, "true"))

    keyguard.setIsDeviceSecure(true)
    assertEquals("true", DeviceSettings.validate(context, key, "true"))
  }
}
