package org.thoughtcrime.securesms.backup.v2.processor

import android.app.Application
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.Optional
import org.signal.core.models.ServiceId.ACI
import org.signal.core.models.recipients.RecipientId
import org.signal.archive.proto.Frame
import org.thoughtcrime.securesms.backup.v2.BackupMode
import org.thoughtcrime.securesms.backup.v2.ExportState
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.model.RecipientRecord
import org.thoughtcrime.securesms.profiles.ProfileName
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Rule
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.signal.storage.keyvalue.KeyValueStore
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.testutil.MasterSecretRule
import org.thoughtcrime.securesms.util.SecurePreferenceManager
import org.thoughtcrime.securesms.conversation.colors.ChatColors
import org.thoughtcrime.securesms.database.model.databaseprotos.Wallpaper
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testutil.DirectExecutor
import org.thoughtcrime.securesms.testutil.SnapshotKeyValuePersistentStorage

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class AccountDataExportValuesTest {
  @get:Rule val masterSecret = MasterSecretRule()
  @Before fun setUp() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    PlainTextKeyValueStore.init(SecurePreferenceManager.getSecurePreferences(context), BuildConfig.VERSION_CODE)
  }
  @After fun tearDown() = SignalStore.testInject(null)

  private fun open(data: KeyValueDataSet) = SignalStore(ApplicationProvider.getApplicationContext(), KeyValueStore(SnapshotKeyValuePersistentStorage(data), DirectExecutor()))

  @Test fun `export reads snapshot even when live values change`() {
    val wallpaper = Wallpaper(singleColor = Wallpaper.SingleColor(color = 42))
    val backing = SnapshotKeyValuePersistentStorage(KeyValueDataSet().apply {
      putString("kbs.pin", "1234")
      putBlob("wallpaper.wallpaper", wallpaper.encode())
    })
    val liveStore = KeyValueStore(backing, DirectExecutor())
    val live = SignalStore(ApplicationProvider.getApplicationContext(), liveStore)
    live.chatColorsValues.chatColors = ChatColors.forColor(ChatColors.Id.BuiltIn, 42)
    live.settingsValues.mobileMediaDownloadAllowed = setOf("image")
    live.settingsValues.wifiMediaDownloadAllowed = setOf("video")
    live.settingsValues.isTypingIndicatorsEnabled = false
    live.settingsValues.isReadReceiptsEnabled = false
    live.settingsValues.isShowUnidentifiedDeliveryIndicatorsEnabled = true
    live.settingsValues.isUniversalUnidentifiedAccess = true
    live.settingsValues.isScreenSecurityEnabled = false
    live.backupValues.importedEmptyAndroidSettings = true
    val snapshot = open(backing.getDataSet())
    SignalStore.testInject(live)
    liveStore.beginWrite().putString("kbs.pin", "9876").putBlob("wallpaper.wallpaper", Wallpaper(singleColor = Wallpaper.SingleColor(color = 99)).encode()).commit()
    live.chatColorsValues.chatColors = ChatColors.forColor(ChatColors.Id.BuiltIn, 99)
    live.settingsValues.mobileMediaDownloadAllowed = setOf("audio")
    live.settingsValues.wifiMediaDownloadAllowed = emptySet()
    live.settingsValues.isTypingIndicatorsEnabled = true
    live.settingsValues.isReadReceiptsEnabled = true
    live.settingsValues.isShowUnidentifiedDeliveryIndicatorsEnabled = false
    live.settingsValues.isUniversalUnidentifiedAccess = false
    live.settingsValues.isScreenSecurityEnabled = true
    live.backupValues.importedEmptyAndroidSettings = false
    val values = AccountDataExportValues(snapshot)
    assertEquals("1234", values.pin)
    assertEquals(42, values.chatColors?.singleColor)
    assertEquals(wallpaper, values.chatWallpaper)
    assertEquals(setOf("image"), values.mobileMediaDownloadAllowed)
    assertEquals(setOf("video"), values.wifiMediaDownloadAllowed)
    assertFalse(values.isTypingIndicatorsEnabled)
    assertFalse(values.isReadReceiptsEnabled)
    assertTrue(values.isShowUnidentifiedDeliveryIndicatorsEnabled)
    assertTrue(values.isUniversalUnidentifiedAccess)
    assertFalse(values.isScreenSecurityEnabled)
    assertTrue(values.importedEmptyAndroidSettings)
  }

  @Test fun `missing legacy fields use store defaults rather than live values`() {
    val live = open(KeyValueDataSet().apply { putString("kbs.pin", "9876") })
    live.settingsValues.isTypingIndicatorsEnabled = false
    live.settingsValues.isReadReceiptsEnabled = false
    live.settingsValues.isUniversalUnidentifiedAccess = true
    live.settingsValues.mobileMediaDownloadAllowed = emptySet()
    SignalStore.testInject(live)
    val snapshot = open(KeyValueDataSet())
    val values = AccountDataExportValues(snapshot)
    assertEquals("", values.pin)
    assertNull(values.chatColors)
    assertNull(values.chatWallpaper)
    assertEquals(snapshot.settingsValues.mobileMediaDownloadAllowed, values.mobileMediaDownloadAllowed)
    assertEquals(snapshot.settingsValues.wifiMediaDownloadAllowed, values.wifiMediaDownloadAllowed)
    assertTrue(values.isTypingIndicatorsEnabled)
    assertTrue(values.isReadReceiptsEnabled)
    assertFalse(values.isShowUnidentifiedDeliveryIndicatorsEnabled)
    assertFalse(values.isUniversalUnidentifiedAccess)
    assertFalse(values.importedEmptyAndroidSettings)
  }
  @Test fun `account frame serializes snapshot values after live changes`() {
    assertExportedSnapshot("1234")
    assertExportedSnapshot(null)
  }

  private fun assertExportedSnapshot(pin: String?) {
    val aci = mockk<ACI>()
    mockkObject(ACI.Companion)
    every { ACI.parseOrNull(any<String>()) } returns aci
    val backing = SnapshotKeyValuePersistentStorage(KeyValueDataSet().apply {
      putString("account.aci", "00000000-0000-0000-0000-000000000001")
      if (pin != null) putString("kbs.pin", pin)
    })
    val liveStore = KeyValueStore(backing, DirectExecutor())
    val live = SignalStore(ApplicationProvider.getApplicationContext(), liveStore)
    live.settingsValues.isTypingIndicatorsEnabled = false
    live.settingsValues.mobileMediaDownloadAllowed = setOf("image")
    val snapshot = open(backing.getDataSet())
    SignalStore.testInject(live)
    liveStore.beginWrite().putString("kbs.pin", "9876").commit()
    live.settingsValues.isTypingIndicatorsEnabled = true
    live.settingsValues.mobileMediaDownloadAllowed = emptySet()
    val id = RecipientId.from(1)
    val record = mockk<RecipientRecord>(relaxed = true)
    every { record.signalProfileName } returns ProfileName.EMPTY
    val db = mockk<SignalDatabase>(relaxed = true)
    every { db.recipientTable.getByAci(aci) } returns Optional.of(id)
    every { db.recipientTable.getRecordForSync(id) } returns record
    every { db.chatColorsTable.getSavedChatColors() } returns emptyList()
    var result: Frame? = null
    AccountDataArchiveProcessor.export(db, snapshot, ExportState(0L, BackupMode.LOCAL, id)) { result = Frame.ADAPTER.decode(it.encode()) }
    val account = requireNotNull(result?.account)
    assertEquals(pin ?: "", account.svrPin)
    assertFalse(requireNotNull(account.accountSettings).typingIndicators)
    assertEquals(org.signal.archive.proto.AccountData.AutoDownloadSettings.AutoDownloadOption.WIFI_AND_CELLULAR, account.accountSettings?.autoDownloadSettings?.images)
    unmockkObject(ACI.Companion)
  }

}
