package org.thoughtcrime.securesms.backup

import android.app.Application
import android.content.ContentValues
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.database.SqlUtil
import org.signal.core.models.ServiceId
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.KeyValueDatabase
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.signal.storage.protos.SignalStoreList
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.backup.proto.SharedPreference
import org.thoughtcrime.securesms.backup.proto.SqlStatement
import org.thoughtcrime.securesms.calls.permissions.CallPermissions
import org.thoughtcrime.securesms.database.helpers.CollieDatabaseMigrations
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.MollyValues
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SystemOutLogger
import org.thoughtcrime.securesms.util.SecurePreferenceManager
import java.io.ByteArrayOutputStream
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class FullBackupImporterTest {

  @get:Rule
  val store = MockSignalStoreRule()

  @Test
  fun `computeTableOrder - empty`() {
    val order = FullBackupImporter.computeTableDropOrder(mapOf())

    assertEquals(listOf<String>(), order)
  }

  /**
   * A B C
   */
  @Test
  fun `computeTableOrder - no dependencies`() {
    val order = FullBackupImporter.computeTableDropOrder(
      mapOf(
        "A" to setOf(),
        "B" to setOf(),
        "C" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C"), order)
  }

  /**
   * A
   * |
   * B
   * |
   * C
   */
  @Test
  fun `computeTableOrder - single chain`() {
    val order = FullBackupImporter.computeTableDropOrder(
      mapOf(
        "A" to setOf("B"),
        "B" to setOf("C")
      )
    )

    assertEquals(listOf("A", "B", "C"), order)
  }

  /**
   *   ┌──A──┐    B   C
   * ┌─D   ┌─E─┐
   * F     G   H
   */
  @Test
  fun `computeTableOrder - complex 1`() {
    val order = FullBackupImporter.computeTableDropOrder(
      mapOf(
        "A" to setOf("D", "E"),
        "B" to setOf(),
        "C" to setOf(),
        "D" to setOf("F"),
        "E" to setOf("G", "H"),
        "F" to setOf(),
        "G" to setOf(),
        "H" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D", "E", "F", "G", "H"), order)
  }

  /**
   *   ┌────A────┐
   *   │    |    │
   * ┌─B─┐  C  ┌─D─┐
   * │   │  |  │   │
   * E   F  G  H   I
   */
  @Test
  fun `computeTableOrder - complex 2`() {
    val order = FullBackupImporter.computeTableDropOrder(
      mapOf(
        "A" to setOf("B", "C", "D"),
        "B" to setOf("E", "F"),
        "C" to setOf("G"),
        "D" to setOf("H", "I"),
        "E" to setOf(),
        "F" to setOf(),
        "G" to setOf(),
        "H" to setOf(),
        "I" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D", "E", "F", "G", "H", "I"), order)
  }

  /**
   * ┌─A─┐  B  ┌─C─┐
   * │   │  |  │   │
   * D   E  F  G   H
   */
  @Test
  fun `computeTableOrder - multiple roots`() {
    val order = FullBackupImporter.computeTableDropOrder(
      mapOf(
        "A" to setOf("D", "E"),
        "B" to setOf("F"),
        "C" to setOf("G", "H"),
        "D" to setOf(),
        "E" to setOf(),
        "F" to setOf(),
        "G" to setOf(),
        "H" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D", "E", "F", "G", "H"), order)
  }

  /**
   * ┌─A─┐  B  ┌─C─┐
   * │   │  |  │   │
   * D   E  D  D   E
   */
  @Test
  fun `computeTableOrder - multiple roots, dupes across graphs`() {
    val order = FullBackupImporter.computeTableDropOrder(
      mapOf(
        "A" to setOf("D", "E"),
        "B" to setOf("D"),
        "C" to setOf("D", "E"),
        "D" to setOf(),
        "E" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D", "E"), order)
  }

  /**
   * A  B
   * │  │
   * D  C
   *    │
   *    D
   */
  @Test
  fun `computeTableOrder - multiple roots, new dependencies across roots`() {
    val order = FullBackupImporter.computeTableDropOrder(
      mapOf(
        "A" to setOf("D"),
        "B" to setOf("C"),
        "C" to setOf("D"),
        "D" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D"), order)
  }

  @Test
  fun `legacy theme and system-emoji preferences populate their SignalStore entries`() {
    val themeMirror = FullBackupImporter.getLegacyPreferenceMirror(legacyPreference(PlainTextKeyValueStore.THEME, BuildConfig.SIGNAL_PACKAGE_NAME + "_preferences").value_("dark").build())!!
    val systemEmojiMirror = FullBackupImporter.getLegacyPreferenceMirror(legacyPreference(PlainTextKeyValueStore.SYSTEM_EMOJI_PREFERRED, BuildConfig.SIGNAL_PACKAGE_NAME + "_preferences").booleanValue(true).build())!!

    assertEquals("dark", themeMirror.getString(SettingsValues.THEME, null))
    assertTrue(systemEmojiMirror.getBoolean(SettingsValues.PREFER_SYSTEM_EMOJI, false))
  }

  @Test
  fun `false bootstrap booleans are retained during conversion`() {
    val preference = legacyPreference(PlainTextKeyValueStore.SYSTEM_EMOJI_PREFERRED, BuildConfig.SIGNAL_PACKAGE_NAME + "_preferences")
      .booleanValue(false)
      .build()

    val mirror = FullBackupImporter.getLegacyPreferenceMirror(preference)!!

    assertFalse(mirror.getBoolean(SettingsValues.PREFER_SYSTEM_EMOJI, true))
  }

  @Test
  fun `legacy privacy preferences populate their SignalStore mirrors`() {
    val booleanMappings = mapOf(
      "pref_screen_security" to SettingsValues.SCREEN_SECURITY_ENABLED,
      "pref_incognito_keyboard" to SettingsValues.INCOGNITO_KEYBOARD_ENABLED,
      "pref_read_receipts" to SettingsValues.READ_RECEIPTS_ENABLED,
      "pref_typing_indicators" to SettingsValues.TYPING_INDICATORS_ENABLED,
      "pref_show_unidentifed_delivery_indicators" to SettingsValues.SHOW_UNIDENTIFIED_DELIVERY_INDICATORS,
      "pref_universal_unidentified_access" to SettingsValues.UNIVERSAL_UNIDENTIFIED_ACCESS,
      "pref_turn_only" to SettingsValues.ALWAYS_RELAY_CALLS,
    )

    for ((legacyKey, storeKey) in booleanMappings) {
      val mirror = FullBackupImporter.getLegacyPreferenceMirror(legacyPreference(legacyKey, BuildConfig.SIGNAL_PACKAGE_NAME + "_preferences").booleanValue(true).build())!!
      assertTrue(legacyKey, mirror.getBoolean(storeKey, false))
    }

    val privacyMirror = FullBackupImporter.getLegacyPreferenceMirror(legacyPreference("pref_notification_privacy", BuildConfig.SIGNAL_PACKAGE_NAME + "_preferences").value_("none").build())!!
    assertEquals("none", privacyMirror.getString(SettingsValues.MESSAGE_NOTIFICATION_PRIVACY, null))
  }

  @Test
  fun `legacy Molly scalar preferences retain their values and types`() {
    val booleanKeys = listOf(
      MollyValues.LOG_ENABLED,
      MollyValues.UPDATE_APK_ENABLED,
      MollyValues.UPDATE_APK_INCLUDE_BETA,
      MollyValues.BLOCK_UNKNOWN,
    )
    for (key in booleanKeys) {
      val mirror = FullBackupImporter.getLegacyPreferenceMirror(legacyPreference(key).booleanValue(false).build())!!
      assertFalse(key, mirror.getBoolean(key, true))
    }
  }

  @Test
  fun `legacy passphrase trigger string sets retain their values and type`() {
    val triggers = setOf("timeout", "screen")
    val preference = legacyPreference(MollyValues.PASSPHRASE_LOCK_TRIGGER)
      .isStringSetValue(true)
      .stringSetValue(triggers.toList())
      .build()

    val mirror = FullBackupImporter.getLegacyPreferenceMirror(preference)!!
    val encoded = mirror.getBlob(MollyValues.PASSPHRASE_LOCK_TRIGGER, null)!!
    val decoded = SignalStoreList.ADAPTER.decode(encoded)

    assertEquals(triggers, decoded.contents.toSet())
  }

  @Test
  fun `preference-only empty or unrecognized records do not create SignalStore entries`() {
    val dynamicColorsPreference = legacyPreference(PlainTextKeyValueStore.DYNAMIC_COLORS_ENABLED)
      .booleanValue(true)
      .build()
    val unrelatedPreference = legacyPreference("pref_unrelated")
      .booleanValue(true)
      .build()
    val emptyThemePreference = legacyPreference(PlainTextKeyValueStore.THEME).build()
    val wrongFilePreference = SharedPreference.Builder()
      .file_("unrelated_preferences")
      .key(PlainTextKeyValueStore.THEME)
      .value_("dark")
      .build()

    assertNull(FullBackupImporter.getLegacyPreferenceMirror(dynamicColorsPreference))
    assertNull(FullBackupImporter.getLegacyPreferenceMirror(unrelatedPreference))
    assertNull(FullBackupImporter.getLegacyPreferenceMirror(emptyThemePreference))
    assertNull(FullBackupImporter.getLegacyPreferenceMirror(wrongFilePreference))
  }

  @Test
  fun `collie schema metadata statements in legacy backups are ignored`() {
    JdbcSqliteDatabase.createInMemory().use { db ->
      FullBackupImporter.processStatement(
        db,
        SqlStatement(statement = "CREATE TABLE ${CollieDatabaseMigrations.META_TABLE_NAME} (id INTEGER PRIMARY KEY, schema_version INTEGER NOT NULL)"),
        false
      )
      FullBackupImporter.processStatement(
        db,
        SqlStatement(statement = "INSERT INTO ${CollieDatabaseMigrations.META_TABLE_NAME} VALUES (1, 99)"),
        false
      )
      assertFalse(SqlUtil.tableExists(db, CollieDatabaseMigrations.META_TABLE_NAME))
    }
  }

  @Test
  fun `beta 1 v1 backup with header 335 and collie columns succeeds and normalizes version to 333`() {
    val passphrase = "123456789012345678901234567890"
    val backupBytes = buildLegacyBackupStream(
      passphrase = passphrase,
      version = 335,
      includeCollieMeta = false,
      statements = listOf(
        "CREATE TABLE message (_id INTEGER PRIMARY KEY, body TEXT, date_received INTEGER, thread_id INTEGER, link_previews TEXT, source_kind INTEGER NOT NULL DEFAULT 0, source_device_id INTEGER DEFAULT NULL, local_event_expires_at INTEGER NOT NULL DEFAULT 0)",
        "INSERT INTO message (_id, body, source_kind, source_device_id, local_event_expires_at) VALUES (1, 'from-beta1', 1, 7, 987654321)"
      )
    )

    for (targetDbVersion in listOf(333, 335, 336)) {
      withLegacyImportEnvironment {
        JdbcSqliteDatabase.createInMemory().use { backing ->
          backing.version = targetDbVersion
          val targetDb = mockSqlCipherBackedBy(backing)

          FullBackupImporter.importFile(
            ApplicationProvider.getApplicationContext(),
            mockk(),
            targetDb,
            backupBytes.inputStream(),
            passphrase,
            false
          )

          assertEquals(333, backing.version)
          // Without this marker, a later start can mistake a partly upgraded database for an unrepaired Beta 1 one.
          assertEquals(CollieDatabaseMigrations.DATABASE_VERSION, CollieDatabaseMigrations.getAppliedVersion(backing))
          backing.query("SELECT _id, body, source_kind, source_device_id, local_event_expires_at FROM message").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1L, cursor.getLong(0))
            assertEquals("from-beta1", cursor.getString(1))
            assertEquals(0, cursor.getInt(2))
            assertTrue(cursor.isNull(3))
            assertEquals(987654321L, cursor.getLong(4))
            assertFalse(cursor.moveToNext())
          }
        }
      }
    }
  }

  @Test
  fun `future signal v1 backup with header 335 without collie columns is rejected and rolls back`() {
    val passphrase = "123456789012345678901234567890"
    val backupBytes = buildLegacyBackupStream(
      passphrase = passphrase,
      version = 335,
      includeCollieMeta = false,
      statements = listOf(
        "CREATE TABLE message (_id INTEGER PRIMARY KEY, body TEXT)",
        "INSERT INTO message (_id, body) VALUES (1, 'from-signal-335')"
      )
    )

    withLegacyImportEnvironment {
      JdbcSqliteDatabase.createInMemory().use { backing ->
        backing.version = 333
        backing.execSQL("CREATE TABLE sentinel (id INTEGER PRIMARY KEY)")
        backing.execSQL("INSERT INTO sentinel (id) VALUES (42)")
        val targetDb = mockSqlCipherBackedBy(backing)

        assertThrows(FullBackupImporter.DatabaseDowngradeException::class.java) {
          FullBackupImporter.importFile(
            ApplicationProvider.getApplicationContext(),
            mockk(),
            targetDb,
            backupBytes.inputStream(),
            passphrase,
            false
          )
        }

        assertEquals(333, backing.version)
        assertTrue(SqlUtil.tableExists(backing, "sentinel"))
        backing.query("SELECT id FROM sentinel").use { cursor ->
          assertTrue(cursor.moveToFirst())
          assertEquals(42L, cursor.getLong(0))
        }
      }
    }
  }

  @Test
  fun `post-alignment collie v1 backup with header 335 and collie schema meta is rejected on 333`() {
    val passphrase = "123456789012345678901234567890"
    val backupBytes = buildLegacyBackupStream(
      passphrase = passphrase,
      version = 335,
      includeCollieMeta = true,
      statements = listOf(
        "CREATE TABLE message (_id INTEGER PRIMARY KEY, body TEXT, source_kind INTEGER NOT NULL DEFAULT 0, source_device_id INTEGER DEFAULT NULL, local_event_expires_at INTEGER NOT NULL DEFAULT 0)",
        "INSERT INTO message (_id, body, source_kind, source_device_id, local_event_expires_at) VALUES (1, 'from-future-collie', 1, 7, 123)"
      )
    )

    withLegacyImportEnvironment {
      JdbcSqliteDatabase.createInMemory().use { backing ->
        backing.version = 333
        backing.execSQL("CREATE TABLE sentinel (id INTEGER PRIMARY KEY)")
        backing.execSQL("INSERT INTO sentinel (id) VALUES (99)")
        val targetDb = mockSqlCipherBackedBy(backing)

        assertThrows(FullBackupImporter.DatabaseDowngradeException::class.java) {
          FullBackupImporter.importFile(
            ApplicationProvider.getApplicationContext(),
            mockk(),
            targetDb,
            backupBytes.inputStream(),
            passphrase,
            false
          )
        }

        assertEquals(333, backing.version)
        assertTrue(SqlUtil.tableExists(backing, "sentinel"))
        backing.query("SELECT id FROM sentinel").use { cursor ->
          assertTrue(cursor.moveToFirst())
          assertEquals(99L, cursor.getLong(0))
        }
      }
    }
  }

  private fun buildLegacyBackupStream(
    passphrase: String,
    version: Int,
    includeCollieMeta: Boolean,
    statements: List<String>
  ): ByteArray {
    val exported = ByteArrayOutputStream()
    val writer = BackupFrameOutputStream(exported, passphrase)
    try {
      writer.writeDatabaseVersion(version)
      if (includeCollieMeta) {
        writer.write(SqlStatement(statement = "CREATE TABLE ${CollieDatabaseMigrations.META_TABLE_NAME} (id INTEGER PRIMARY KEY CHECK (id = 1), schema_version INTEGER NOT NULL)"))
        writer.write(SqlStatement(statement = "INSERT INTO ${CollieDatabaseMigrations.META_TABLE_NAME} VALUES (1, 2)"))
      }
      for (statement in statements) {
        writer.write(SqlStatement(statement = statement))
      }
      writer.writeEnd()
    } finally {
      writer.close()
    }
    return exported.toByteArray()
  }

  private fun mockSqlCipherBackedBy(backing: JdbcSqliteDatabase): SQLiteDatabase {
    return mockk(relaxed = true) {
      every { beginTransaction() } answers { backing.beginTransaction() }
      every { endTransaction() } answers { backing.endTransaction() }
      every { setTransactionSuccessful() } answers { backing.setTransactionSuccessful() }
      every { inTransaction() } answers { backing.inTransaction() }
      every { insertWithOnConflict(any(), any(), any(), any()) } answers { backing.insert(firstArg(), arg(3), thirdArg<ContentValues>()) }
      every { version } answers { backing.version }
      every { version = any() } answers { backing.version = firstArg() }
      every { execSQL(any<String>()) } answers { backing.execSQL(firstArg<String>()) }
      every { execSQL(any<String>(), any<Array<Any?>>()) } answers { backing.execSQL(firstArg<String>(), secondArg<Array<Any?>>()) }
      every { query(any<String>()) } answers { backing.query(firstArg<String>()) }
      every { query(any<String>(), any<Array<out Any?>>()) } answers { backing.query(firstArg<String>(), secondArg<Array<out Any?>>()) }
      every { rawQuery(any<String>(), isNull()) } answers { backing.query(firstArg<String>()) }
      every { rawQuery(any<String>(), any<Array<out Any?>>()) } answers { backing.query(firstArg<String>(), secondArg<Array<out Any?>>()) }
      every { rawQuery(any<String>(), *anyVararg()) } answers { backing.query(firstArg<String>(), secondArg<Array<out Any?>>()) }
      every { update(any(), any(), any(), any(), any()) } answers {
        backing.update(firstArg(), secondArg(), thirdArg(), arg(3), arg(4))
      }
      every { delete(any(), any(), any()) } answers {
        backing.delete(firstArg(), secondArg(), thirdArg())
      }
    }
  }

  private fun withLegacyImportEnvironment(block: () -> Unit) {
    Log.initialize(SystemOutLogger())
    CallPermissions.setRevocationListener(Runnable {})
    val rawKeyValueDatabase = mockk<SQLiteDatabase>(relaxed = true)
    val keyValueDatabase = mockk<KeyValueDatabase>(relaxed = true)
    every { keyValueDatabase.sqlCipherDatabase } returns rawKeyValueDatabase
    every { SignalStore.account.aci } returns ServiceId.ACI.from(UUID.fromString("10000000-0000-0000-0000-000000000002"))
    justRun { SignalStore.blockUntilAllWritesFinished() }

    mockkObject(KeyValueDatabase.Companion)
    mockkStatic(KeyValueDatabase::class, AppDependencies::class)
    every { AppDependencies.application } returns ApplicationProvider.getApplicationContext()
    every { KeyValueDatabase.getInstance(any()) } returns keyValueDatabase
    try {
      block()
    } finally {
      CallPermissions.endAllSessions()
      unmockkStatic(KeyValueDatabase::class, AppDependencies::class)
      unmockkObject(KeyValueDatabase.Companion)
    }
  }

  private fun legacyPreference(key: String, file: String = SecurePreferenceManager.getSecurePreferencesName()): SharedPreference.Builder {
    return SharedPreference.Builder()
      .file_(file)
      .key(key)
  }
}
