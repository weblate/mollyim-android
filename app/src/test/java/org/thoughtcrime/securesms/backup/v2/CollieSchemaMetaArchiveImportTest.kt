/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup.v2

import android.app.Application
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.archive.proto.BackupInfo
import org.signal.archive.proto.Frame
import org.signal.archive.proto.Recipient as ArchiveRecipient
import org.signal.archive.proto.Self
import org.signal.archive.stream.PlainTextBackupWriter
import org.signal.core.database.SqlUtil
import org.signal.core.database.getIndexes
import org.signal.core.models.ServiceId.ACI
import org.signal.core.util.logging.Log
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.zkgroup.profiles.ProfileKey
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.thoughtcrime.securesms.backup.v2.importer.ChatItemArchiveImporter
import org.thoughtcrime.securesms.backup.v2.processor.ChatItemArchiveProcessor
import org.thoughtcrime.securesms.crypto.ProfileKeyUtil
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.helpers.CollieDatabaseMigrations
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.keyvalue.UnifiedPushValues
import org.thoughtcrime.securesms.recipients.LiveRecipientCache
import org.thoughtcrime.securesms.testutil.DirectExecutor
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SignalDatabaseRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.thoughtcrime.securesms.util.ProfileUtil
import im.molly.unifiedpush.lifecycle.UnifiedPushLifecycle
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, manifest = Config.NONE)
class CollieSchemaMetaArchiveImportTest {
  private val store = MockSignalStoreRule()
  private val dependencies = MockAppDependenciesRule()
  private val database = SignalDatabaseRule()

  @get:Rule
  val rules: RuleChain = RuleChain.outerRule(store).around(dependencies).around(database)

  private val selfAci = mockk<ACI>()
  private val profileKey = mockk<ProfileKey>()

  @Before
  fun setUp() {
    Log.initialize(SystemOutLogger())
    UnifiedPushLifecycle.resetForTests()
    val values = UnifiedPushValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor()))
    every { SignalStore.unifiedpush } returns values
    every { SignalStore.account.aci } returns selfAci
    every { SignalStore.account.pni } returns null
    every { SignalStore.account.e164 } returns null
    every { SignalStore.account.isRegistered } returns true
    every { SignalStore.account.hasAciIdentityKey() } returns true
    every { SignalStore.account.deviceId } returns 1
    every { SignalStore.account.servicePassword } returns "synthetic-test-password"
    val identity = mockk<IdentityKeyPair>()
    val publicKey = mockk<IdentityKey>()
    every { SignalStore.account.aciIdentityKey } returns identity
    every { identity.publicKey } returns publicKey
    every { publicKey.serialize() } returns byteArrayOf(1, 2, 3)
    every { SignalStore.registration.isRegistrationComplete } returns false
    every { SignalStore.account.isUnauthorizedReceived } returns false
    every { SignalStore.account.isLinkedDevice } returns false
    every { SignalStore.settings.isPreferSystemContactPhotos } returns false
    every { SignalStore.settings.isReadReceiptsEnabled } returns false
    every { SignalStore.releaseChannel.releaseChannelRecipientId } returns null
    justRun { SignalStore.releaseChannel.clearReleaseChannelRecipientId() }
    every { SignalStore.svr.pin } returns null
    every { SignalStore.backup.hasInvalidBackupVersion = any() } answers { }
    every { SignalStore.backup.mediaRootBackupKey = any() } answers { }
    every { SignalStore.backup.firstAppVersion = any() } answers { }
    every { SignalStore.internal.importedBackupDebugInfo = any() } answers { }
    every { selfAci.toString() } returns "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    every { selfAci.toByteArray() } returns ByteArray(16) { 1 }
    every { profileKey.serialize() } returns ByteArray(32) { 7 }

    mockkObject(ACI.Companion)
    every { ACI.parseOrNull("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa") } returns selfAci
    mockkStatic(AppDependencies::class)
    every { AppDependencies.recipientCache } returns LiveRecipientCache(DirectExecutor())
    mockkStatic(ProfileKeyUtil::class)
    every { ProfileKeyUtil.profileKeyOrNull(any<String>()) } returns profileKey
    mockkStatic(ProfileUtil::class)
    justRun { ProfileUtil.handleSelfProfileKeyChange() }
    mockkObject(ChatItemArchiveProcessor)
    every { ChatItemArchiveProcessor.beginImport(any()) } returns mockk<ChatItemArchiveImporter>(relaxed = true)
  }

  @After
  fun tearDown() {
    unmockkObject(ChatItemArchiveProcessor)
    unmockkStatic(ProfileUtil::class)
    unmockkStatic(ProfileKeyUtil::class)
    unmockkStatic(AppDependencies::class)
    unmockkObject(ACI.Companion)
    UnifiedPushLifecycle.resetForTests()
  }

  @Test
  fun `v2 archive import preserves collie schema metadata and collie message schema`() {
    val output = ByteArrayOutputStream()
    PlainTextBackupWriter(output).use { writer ->
      writer.write(BackupInfo(version = 1, backupTimeMs = 1000, mediaRootBackupKey = ByteArray(32).toByteString()))
      writer.write(Frame(recipient = ArchiveRecipient(id = 17, self = Self())))
    }
    val archive = output.toByteArray()

    val result = BackupRepository.importPlaintextTest(
      length = archive.size.toLong(),
      inputStreamFactory = { archive.inputStream() },
      selfData = BackupRepository.SelfData(selfAci, null, null, profileKey)
    )

    assertTrue(result is ImportResult.Success)
    val db = SignalDatabase.readableDatabase
    assertEquals(CollieDatabaseMigrations.DATABASE_VERSION, CollieDatabaseMigrations.getAppliedVersion(db))
    val columns = SqlUtil.getAllColumns(db, MessageTable.TABLE_NAME)
    assertTrue(MessageTable.SOURCE_KIND in columns)
    assertTrue(MessageTable.SOURCE_DEVICE_ID in columns)
    assertTrue(MessageTable.LOCAL_EVENT_EXPIRES_AT in columns)
    val indexes = db.getIndexes().filter { it.table == MessageTable.TABLE_NAME }.map { it.name }
    assertTrue(MessageTable.INDEX_LOCAL_EVENT_EXPIRY in indexes)
    assertTrue(MessageTable.INDEX_SHARED_LINK_DATE in indexes)
    assertTrue(MessageTable.INDEX_THREAD_SHARED_LINK_DATE in indexes)
  }
}
