/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2.processor

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.archive.proto.AccountData
import org.signal.archive.proto.Frame
import org.signal.core.models.ServiceId
import org.signal.core.models.backup.MediaRootBackupKey
import org.signal.core.models.recipients.RecipientId
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.backup.v2.BackupMode
import org.thoughtcrime.securesms.backup.v2.ExportState
import org.thoughtcrime.securesms.backup.v2.ImportState
import org.thoughtcrime.securesms.backup.v2.database.restoreSelfFromBackup
import org.thoughtcrime.securesms.database.ChatColorsTable
import org.thoughtcrime.securesms.database.InAppPaymentSubscriberTable
import org.thoughtcrime.securesms.database.RecipientTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.RecipientRecord
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.preferences.widgets.PassphraseLockTriggerPreference
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.LiveRecipient
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testutil.DirectExecutor
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.thoughtcrime.securesms.util.Environment
import org.thoughtcrime.securesms.util.ProfileUtil
import java.util.Currency
import java.util.Optional
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class AccountDataArchiveProcessorTest {

  @get:Rule
  val appDependencies = MockAppDependenciesRule()

  private val selfAci = ServiceId.ACI.from(UUID.fromString("00000000-0000-4000-8000-000000000001"))
  private val selfId = RecipientId.from(1L)

  private lateinit var signalStore: SignalStore
  private lateinit var db: SignalDatabase
  private lateinit var recipientTable: RecipientTable
  private lateinit var inAppPaymentSubscriberTable: InAppPaymentSubscriberTable
  private lateinit var chatColorsTable: ChatColorsTable
  private var originalInstrumentation = false

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    originalInstrumentation = Environment.IS_INSTRUMENTATION
    Environment.IS_INSTRUMENTATION = false

    val context = ApplicationProvider.getApplicationContext<Application>()
    val preferences = context.getSharedPreferences("account-data-archive-processor-test", Context.MODE_PRIVATE)
    preferences.edit().clear().commit()
    PlainTextKeyValueStore.init(preferences, BuildConfig.VERSION_CODE)

    val keyValueStore = KeyValueStore(
      MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()),
      DirectExecutor()
    )
    signalStore = SignalStore(context, keyValueStore)
    SignalStore.testInject(signalStore)
    SignalStore.account.setAci(selfAci)
    SignalStore.inAppPayments.setRecurringDonationCurrency(Currency.getInstance("USD"))

    recipientTable = mockk(relaxed = true)
    inAppPaymentSubscriberTable = mockk(relaxed = true)
    chatColorsTable = mockk(relaxed = true)
    db = mockk(relaxed = true)

    val selfRecord = mockk<RecipientRecord>(relaxed = true)
    every { selfRecord.profileKey } returns null
    every { selfRecord.signalProfileName } returns ProfileName.EMPTY
    every { selfRecord.signalProfileAvatar } returns null
    every { selfRecord.username } returns null
    every { selfRecord.about } returns null
    every { selfRecord.aboutEmoji } returns null

    every { db.recipientTable } returns recipientTable
    every { db.inAppPaymentSubscriberTable } returns inAppPaymentSubscriberTable
    every { db.chatColorsTable } returns chatColorsTable
    every { recipientTable.getByAci(selfAci) } returns Optional.of(selfId)
    every { recipientTable.getRecordForSync(selfId) } returns selfRecord
    every { inAppPaymentSubscriberTable.getByCurrencyCode(any()) } returns null
    every { inAppPaymentSubscriberTable.getBackupsSubscriber() } returns null
    every { chatColorsTable.getSavedChatColors() } returns emptyList()

    mockkObject(SignalDatabase)
    every { SignalDatabase.recipients } returns recipientTable
    every { SignalDatabase.chatColors } returns chatColorsTable

    mockkStatic("org.thoughtcrime.securesms.backup.v2.database.RecipientTableArchiveExtensionsKt")
    justRun { recipientTable.restoreSelfFromBackup(any(), any()) }

    mockkStatic(ProfileUtil::class)
    justRun { ProfileUtil.handleSelfProfileKeyChange() }

    val selfRecipient = mockk<Recipient>(relaxed = true)
    val liveSelfRecipient = mockk<LiveRecipient>(relaxed = true)
    every { selfRecipient.live() } returns liveSelfRecipient
    mockkStatic(Recipient::class)
    every { Recipient.self() } returns selfRecipient
  }

  @After
  fun tearDown() {
    unmockkStatic(Recipient::class)
    unmockkStatic(ProfileUtil::class)
    unmockkStatic("org.thoughtcrime.securesms.backup.v2.database.RecipientTableArchiveExtensionsKt")
    unmockkObject(SignalDatabase)
    SignalStore.testInject(null)
    Environment.IS_INSTRUMENTATION = originalInstrumentation
  }

  @Test
  fun `screenLockTimeoutMinutes round trips without modifying MollyValues lock settings`() {
    seedDeviceLocalLockSettings(timeoutSeconds = 789L)

    importAccountData(screenLockTimeoutMinutes = 15)

    assertEquals(15L, SignalStore.settings.syncedScreenLockTimeoutMinutes)
    assertDeviceLocalLockSettingsUnchanged(expectedTimeoutSeconds = 789L)

    val exported = exportAccountData()
    assertEquals(15, exported.accountSettings?.screenLockTimeoutMinutes)
    assertDeviceLocalLockSettingsUnchanged(expectedTimeoutSeconds = 789L)
  }

  @Test
  fun `zero screenLockTimeoutMinutes round trips distinctly from unset`() {
    seedDeviceLocalLockSettings(timeoutSeconds = 420L)

    importAccountData(screenLockTimeoutMinutes = 0)

    assertEquals(0L, SignalStore.settings.syncedScreenLockTimeoutMinutes)
    assertDeviceLocalLockSettingsUnchanged(expectedTimeoutSeconds = 420L)

    val exported = exportAccountData()
    assertEquals(0, exported.accountSettings?.screenLockTimeoutMinutes)
  }

  @Test
  fun `absent screenLockTimeoutMinutes clears synced timeout while keeping MollyValues independent`() {
    seedDeviceLocalLockSettings(timeoutSeconds = 789L)
    SignalStore.settings.syncedScreenLockTimeoutMinutes = 30L

    importAccountData(screenLockTimeoutMinutes = null)

    assertNull(SignalStore.settings.syncedScreenLockTimeoutMinutes)
    assertDeviceLocalLockSettingsUnchanged(expectedTimeoutSeconds = 789L)

    val exported = exportAccountData()
    assertNull(exported.accountSettings?.screenLockTimeoutMinutes)
  }

  @Test
  fun `export emits syncedScreenLockTimeoutMinutes independent of MollyValues passphraseLockTimeout`() {
    seedDeviceLocalLockSettings(timeoutSeconds = 900L)
    assertNull(SignalStore.settings.syncedScreenLockTimeoutMinutes)

    assertNull(exportAccountData().accountSettings?.screenLockTimeoutMinutes)

    importAccountData(screenLockTimeoutMinutes = 10)
    SignalStore.molly.passphraseLockTimeout = 45L

    assertEquals(10, exportAccountData().accountSettings?.screenLockTimeoutMinutes)
    assertEquals(45L, SignalStore.molly.passphraseLockTimeout)
  }

  private fun seedDeviceLocalLockSettings(timeoutSeconds: Long) {
    SignalStore.settings.screenLockEnabled = true
    SignalStore.settings.screenLockTimeout = 123L
    SignalStore.settings.passphraseTimeoutEnabled = true
    SignalStore.settings.passphraseTimeout = 456
    SignalStore.molly.passphraseLockTimeout = timeoutSeconds
    SignalStore.molly.passphraseLockTrigger = PassphraseLockTriggerPreference(setOf("timeout", "screen_off"))
    SignalStore.molly.appInactivityLockEnabled = true
    SignalStore.molly.appInactivityLockTimeout = 654L
  }

  private fun assertDeviceLocalLockSettingsUnchanged(expectedTimeoutSeconds: Long) {
    assertTrue(SignalStore.settings.screenLockEnabled)
    assertEquals(123L, SignalStore.settings.screenLockTimeout)
    assertTrue(SignalStore.settings.passphraseTimeoutEnabled)
    assertEquals(456, SignalStore.settings.passphraseTimeout)
    assertEquals(expectedTimeoutSeconds, SignalStore.molly.passphraseLockTimeout)
    assertEquals(setOf("timeout", "screen_off"), SignalStore.molly.passphraseLockTrigger.triggers)
    assertTrue(SignalStore.molly.appInactivityLockEnabled)
    assertEquals(654L, SignalStore.molly.appInactivityLockTimeout)
  }

  private fun importAccountData(screenLockTimeoutMinutes: Int?) {
    val accountData = AccountData(
      accountSettings = AccountData.AccountSettings(
        screenLockTimeoutMinutes = screenLockTimeoutMinutes
      )
    )
    val importState = ImportState(
      mediaRootBackupKey = MediaRootBackupKey(ByteArray(32) { 1 }),
      backupMode = BackupMode.LOCAL
    )
    AccountDataArchiveProcessor.import(accountData, selfId, importState)
  }

  private fun exportAccountData(): AccountData {
    val frames = mutableListOf<Frame>()
    val exportState = ExportState(
      backupTime = 1_000L,
      backupMode = BackupMode.LOCAL,
      selfRecipientId = selfId
    )
    AccountDataArchiveProcessor.export(db, signalStore, exportState) { frame ->
      frames += frame
    }
    return requireNotNull(frames.single().account)
  }
}
