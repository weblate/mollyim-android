/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database.helpers

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import assertk.assertThat
import assertk.assertions.containsAll
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.mockk.every
import io.mockk.spyk
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.database.SqlUtil
import org.signal.core.database.getIndexes
import org.signal.core.database.select
import org.signal.core.database.withinTransaction
import org.signal.core.util.crypto.AttachmentSecret
import org.signal.core.util.readToList
import org.signal.core.util.readToSingleObject
import org.signal.core.util.requireInt
import org.signal.core.util.requireIntOrNull
import org.signal.core.util.requireLong
import org.signal.core.util.requireString
import org.signal.storage.database.DatabaseSecret
import org.thoughtcrime.securesms.database.CollieDeleteSanitizer
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.SQLiteDatabase
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import org.thoughtcrime.securesms.testing.TestSignalSQLiteDatabase
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.thoughtcrime.securesms.testutil.SignalDatabaseMigrationRule
import org.thoughtcrime.securesms.testutil.SignalDatabaseRule

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class CollieDatabaseMigrationsTest {

  @get:Rule
  val appDependencies = MockAppDependenciesRule()

  @get:Rule
  val freshDatabaseRule = SignalDatabaseRule()

  @get:Rule
  val signal333MigrationRule = SignalDatabaseMigrationRule(333)

  private val context: Application
    get() = ApplicationProvider.getApplicationContext()

  private fun createSignalDatabaseHelper(): SignalDatabase {
    return SignalDatabase(
      context = context,
      databaseSecret = DatabaseSecret.fromBytes(ByteArray(32)),
      attachmentSecret = AttachmentSecret(null, null, ByteArray(32)),
      name = "collie-migrations-test.db"
    )
  }

  private fun insertMessage(
    db: SQLiteDatabase,
    id: Long = 30L,
    body: String = "existing-message"
  ) {
    db.execSQL("PRAGMA foreign_keys = OFF")
    db.execSQL("INSERT OR IGNORE INTO recipient (_id) VALUES (10)")
    db.execSQL("INSERT OR IGNORE INTO thread (_id, recipient_id) VALUES (20, 10)")
    db.execSQL(
      "INSERT INTO message (_id, date_sent, date_received, thread_id, from_recipient_id, to_recipient_id, type, body) VALUES (?, ?, 101, 20, 10, 10, 1, ?)",
      arrayOf(id, id, body)
    )
  }

  private fun hasLocalEventExpiryIndex(db: SQLiteDatabase): Boolean {
    return db.getIndexes().any { index ->
      index.table == MessageTable.TABLE_NAME && index.name == MessageTable.INDEX_LOCAL_EVENT_EXPIRY
    }
  }

  @Test
  fun signalDatabaseVersionStaysAlignedWithUpstream342() {
    assertThat(SignalDatabaseMigrations.DATABASE_VERSION).isEqualTo(342)
    assertThat(CollieDatabaseMigrations.DATABASE_VERSION).isEqualTo(6)
  }

  @Test
  fun freshInstall_createsCollieSchemaAndRecordsVersionAtSignal342() {
    val db = freshDatabaseRule.readableDatabase

    assertThat(SqlUtil.tableExists(db, CollieDatabaseMigrations.META_TABLE_NAME)).isTrue()
    assertThat(CollieDatabaseMigrations.getAppliedVersion(db)).isEqualTo(CollieDatabaseMigrations.DATABASE_VERSION)
    assertThat(SqlUtil.getAllColumns(db, MessageTable.TABLE_NAME)).containsAll(
      MessageTable.SOURCE_KIND,
      MessageTable.SOURCE_DEVICE_ID,
      MessageTable.LOCAL_EVENT_EXPIRES_AT,
      MessageTable.LOCAL_EXPIRES_IN,
      MessageTable.LOCAL_EXPIRE_STARTED
    )
    assertThat(hasLocalEventExpiryIndex(db)).isTrue()
    assertThat(db.getIndexes().map { it.name }).containsAll(
      MessageTable.INDEX_SHARED_LINK_DATE,
      MessageTable.INDEX_THREAD_SHARED_LINK_DATE,
      MessageTable.INDEX_LOCAL_MESSAGE_EXPIRY
    )
  }

  @Test
  fun collieVersionThreeIndexesExistingLinksWithoutChangingSignalVersion() {
    val db = freshDatabaseRule.writeableDatabase
    db.version = SignalDatabaseMigrations.DATABASE_VERSION
    db.execSQL("DROP INDEX ${MessageTable.INDEX_SHARED_LINK_DATE}")
    db.execSQL("DROP INDEX ${MessageTable.INDEX_THREAD_SHARED_LINK_DATE}")
    db.execSQL("UPDATE ${CollieDatabaseMigrations.META_TABLE_NAME} SET schema_version = 3")
    insertMessage(db, id = 30)
    insertMessage(db, id = 31, body = "See HtTpS://signal.org")

    createSignalDatabaseHelper().ensureCollieSchemaOnOpen(db)

    assertThat(db.version).isEqualTo(SignalDatabaseMigrations.DATABASE_VERSION)
    assertThat(CollieDatabaseMigrations.getAppliedVersion(db)).isEqualTo(CollieDatabaseMigrations.DATABASE_VERSION)
    val candidates = db.query("SELECT _id FROM message INDEXED BY ${MessageTable.INDEX_SHARED_LINK_DATE} WHERE ${MessageTable.SHARED_LINK_CANDIDATE}")
      .readToList { it.requireLong(MessageTable.ID) }
    assertThat(candidates).isEqualTo(listOf(31L))
    assertThat(db.getIndexes().any { it.name == MessageTable.INDEX_THREAD_SHARED_LINK_DATE }).isTrue()
  }

  @Test
  fun collieVersionFourAddsThreadSeekAndKeepsAllChatsIndex() {
    val db = freshDatabaseRule.writeableDatabase
    db.execSQL("DROP INDEX ${MessageTable.INDEX_THREAD_SHARED_LINK_DATE}")
    db.execSQL("UPDATE ${CollieDatabaseMigrations.META_TABLE_NAME} SET schema_version = 4")
    insertMessage(db, body = "https://signal.org")

    createSignalDatabaseHelper().ensureCollieSchemaOnOpen(db)

    val indexes = db.getIndexes().associateBy { it.name }
    assertThat(indexes.getValue(MessageTable.INDEX_SHARED_LINK_DATE).columns).isEqualTo(listOf(MessageTable.DATE_RECEIVED, MessageTable.THREAD_ID))
    assertThat(indexes.getValue(MessageTable.INDEX_THREAD_SHARED_LINK_DATE).columns).isEqualTo(listOf(MessageTable.THREAD_ID, MessageTable.DATE_RECEIVED))
    val links = db.query("SELECT _id FROM message INDEXED BY ${MessageTable.INDEX_THREAD_SHARED_LINK_DATE} WHERE thread_id = 20 AND ${MessageTable.SHARED_LINK_CANDIDATE}")
      .readToList { it.requireLong(MessageTable.ID) }
    assertThat(links).isEqualTo(listOf(30L))
    assertThat(CollieDatabaseMigrations.getAppliedVersion(db)).isEqualTo(CollieDatabaseMigrations.DATABASE_VERSION)
  }

  @Test
  fun collieVersionTwoUpgradesCleanupMetadataWithoutChangingSignalVersion() {
    val db = freshDatabaseRule.writeableDatabase
    db.version = 333
    insertMessage(db)
    db.execSQL("DROP TABLE ${CollieDeleteSanitizer.TABLE_NAME}")
    db.execSQL("UPDATE ${CollieDatabaseMigrations.META_TABLE_NAME} SET schema_version = 2")

    createSignalDatabaseHelper().ensureCollieSchemaOnOpen(db)

    assertThat(db.version).isEqualTo(333)
    assertThat(CollieDatabaseMigrations.getAppliedVersion(db)).isEqualTo(CollieDatabaseMigrations.DATABASE_VERSION)
    assertThat(SqlUtil.tableExists(db, CollieDeleteSanitizer.TABLE_NAME)).isTrue()
    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isNull()
    db.query("SELECT body FROM message WHERE _id = 30").use {
      check(it.moveToFirst())
      assertThat(it.getString(0)).isEqualTo("existing-message")
    }
  }

  @Test
  fun cleanupMarkerRollsBackWithMessageDelete() {
    val db = freshDatabaseRule.writeableDatabase
    insertMessage(db)
    val delete = "DELETE FROM message WHERE _id = 30"
    val count = "SELECT count(*) FROM message WHERE _id = 30"

    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isNull()
    db.beginTransaction()
    try {
      db.execSQL(delete)
      CollieDeleteSanitizer.recordPending(db)
      assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isEqualTo(1L)
    } finally {
      db.endTransaction()
    }
    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isNull()
    db.query(count).use {
      check(it.moveToFirst())
      assertThat(it.getInt(0)).isEqualTo(1)
    }

    db.withinTransaction {
      it.execSQL(delete)
      CollieDeleteSanitizer.recordPending(it)
    }
    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isEqualTo(1L)
    db.query(count).use {
      check(it.moveToFirst())
      assertThat(it.getInt(0)).isEqualTo(0)
    }
  }

  @Test
  fun cleanupOfOlderGenerationCannotAcknowledgeAConcurrentDelete() {
    val db = freshDatabaseRule.writeableDatabase
    db.withinTransaction(CollieDeleteSanitizer::recordPending)
    val captured = checkNotNull(CollieDeleteSanitizer.pendingGeneration(db))
    db.withinTransaction(CollieDeleteSanitizer::recordPending)

    CollieDeleteSanitizer.acknowledge(db, captured)
    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isEqualTo(captured + 1)

    CollieDeleteSanitizer.acknowledge(db, captured + 1)
    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isNull()
    db.withinTransaction(CollieDeleteSanitizer::recordPending)
    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isEqualTo(captured + 2)
  }

  @Test
  fun upgradeFromStable333_preservesHistoryAndAppliesCollieSchemaIdempotently() {
    val db = signal333MigrationRule.database
    db.version = 333
    insertMessage(db, id = 30L, body = "stable-row")

    assertThat(SqlUtil.tableExists(db, CollieDatabaseMigrations.META_TABLE_NAME)).isFalse()

    val helper = createSignalDatabaseHelper()
    helper.ensureCollieSchemaOnOpen(db, isReadOnly = false)

    assertThat(db.version).isEqualTo(333)
    assertThat(CollieDatabaseMigrations.getAppliedVersion(db)).isEqualTo(CollieDatabaseMigrations.DATABASE_VERSION)
    assertThat(hasLocalEventExpiryIndex(db)).isTrue()

    val row = checkNotNull(
      db.select(MessageTable.BODY, MessageTable.SOURCE_KIND, MessageTable.SOURCE_DEVICE_ID, MessageTable.LOCAL_EVENT_EXPIRES_AT)
        .from(MessageTable.TABLE_NAME)
        .where("${MessageTable.ID} = ?", 30L)
        .run()
        .readToSingleObject {
          listOf(
            it.requireString(MessageTable.BODY),
            it.requireInt(MessageTable.SOURCE_KIND),
            it.requireIntOrNull(MessageTable.SOURCE_DEVICE_ID),
            it.requireLong(MessageTable.LOCAL_EVENT_EXPIRES_AT)
          )
        }
    )

    assertThat(row[0]).isEqualTo("stable-row")
    assertThat(row[1]).isEqualTo(0)
    assertThat(row[2]).isNull()
    assertThat(row[3]).isEqualTo(0L)

    // Subsequent writable and read-only opens must succeed as no-ops.
    helper.ensureCollieSchemaOnOpen(db, isReadOnly = false)
    helper.ensureCollieSchemaOnOpen(db, isReadOnly = true)
    assertThat(db.version).isEqualTo(333)
  }

  @Test
  fun upgradeFromPartialCollieSchema_completesMissingColumnsAndIndex() {
    val db = signal333MigrationRule.database
    db.version = 333
    db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.SOURCE_KIND} INTEGER NOT NULL DEFAULT 0")
    db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.SOURCE_DEVICE_ID} INTEGER DEFAULT NULL")

    val helper = createSignalDatabaseHelper()
    helper.ensureCollieSchemaOnOpen(db, isReadOnly = false)

    assertThat(db.version).isEqualTo(333)
    assertThat(CollieDatabaseMigrations.getAppliedVersion(db)).isEqualTo(CollieDatabaseMigrations.DATABASE_VERSION)
    assertThat(SqlUtil.getAllColumns(db, MessageTable.TABLE_NAME)).containsAll(
      MessageTable.SOURCE_KIND,
      MessageTable.SOURCE_DEVICE_ID,
      MessageTable.LOCAL_EVENT_EXPIRES_AT
    )
    assertThat(hasLocalEventExpiryIndex(db)).isTrue()
  }

  @Test
  fun readOnlyOpenWithUnappliedCollieSchema_throwsSQLiteException() {
    val db = signal333MigrationRule.database
    db.version = 333

    val helper = createSignalDatabaseHelper()
    assertThrows(SQLiteException::class.java) {
      helper.ensureCollieSchemaOnOpen(db, isReadOnly = true)
    }
    assertThat(SqlUtil.tableExists(db, CollieDatabaseMigrations.META_TABLE_NAME)).isFalse()
  }

  @Test
  fun upgradeFromBeta1_335_recoversViaOnConfigureAndRunsUpstreamMigrationsThrough336() {
    for (targetVersion in listOf(333, 334, 335, 336)) {
      JdbcSqliteDatabase.createInMemory().use { jdbcDb ->
        val db = createBase333Database(jdbcDb)
        applyBeta1Schema(db, version = 335, includeProvenance = true, includeLocalEventExpiry = true)

        db.execSQL("PRAGMA foreign_keys = OFF")
        db.execSQL("INSERT INTO recipient (_id) VALUES (10)")
        db.execSQL("INSERT INTO thread (_id, recipient_id) VALUES (20, 10)")
        db.execSQL(
          """
          INSERT INTO message (
            _id, date_sent, date_received, thread_id, from_recipient_id, to_recipient_id, type, body,
            source_kind, source_device_id, local_event_expires_at
          ) VALUES (41, 200, 201, 20, 10, 10, 1, 'beta1-row', 1, 7, 987654321)
          """.trimIndent()
        )

        val helper = createSignalDatabaseHelper()
        simulateOpen(
          helper = helper,
          db = db,
          targetVersion = targetVersion,
          upstreamMigrations = listOf(334, 335, 336)
        )

        assertThat(db.version).isEqualTo(targetVersion)
        assertThat(CollieDatabaseMigrations.getAppliedVersion(db)).isEqualTo(CollieDatabaseMigrations.DATABASE_VERSION)
        assertThat(hasLocalEventExpiryIndex(db)).isTrue()

        for (upstreamVersion in 334..336) {
          assertThat(SqlUtil.tableExists(db, "upstream_v$upstreamVersion"))
            .isEqualTo(upstreamVersion <= targetVersion)
        }

        val restored = checkNotNull(
          db.select(MessageTable.BODY, MessageTable.SOURCE_KIND, MessageTable.SOURCE_DEVICE_ID, MessageTable.LOCAL_EVENT_EXPIRES_AT)
            .from(MessageTable.TABLE_NAME)
            .where("${MessageTable.ID} = ?", 41L)
            .run()
            .readToSingleObject {
              listOf(
                it.requireString(MessageTable.BODY),
                it.requireInt(MessageTable.SOURCE_KIND),
                it.requireIntOrNull(MessageTable.SOURCE_DEVICE_ID),
                it.requireLong(MessageTable.LOCAL_EVENT_EXPIRES_AT)
              )
            }
        )

        assertThat(restored[0]).isEqualTo("beta1-row")
        assertThat(restored[1]).isEqualTo(1)
        assertThat(restored[2]).isEqualTo(7)
        assertThat(restored[3]).isEqualTo(987654321L)
      }
    }
  }

  @Test
  fun futureAlignedDatabaseAt335WithCollieSchemaMeta_isNeverResetByOnConfigure() {
    val db = signal333MigrationRule.database
    applyBeta1Schema(db, version = 335, includeProvenance = true, includeLocalEventExpiry = true)
    CollieDatabaseMigrations.onCreate(db)

    val helper = createSignalDatabaseHelper()
    helper.configureCollieDatabase(db)

    assertThat(db.version).isEqualTo(335)
    assertThrows(SQLiteException::class.java) {
      simulateOpen(helper = helper, db = db, targetVersion = 333, upstreamMigrations = listOf(334, 335, 336))
    }

    // Upgrading a genuine future 335+meta database to 336 must not reset to 333 or re-run 334/335.
    simulateOpen(helper = helper, db = db, targetVersion = 336, upstreamMigrations = listOf(334, 335, 336))
    assertThat(db.version).isEqualTo(336)
    assertThat(SqlUtil.tableExists(db, "upstream_v334")).isFalse()
    assertThat(SqlUtil.tableExists(db, "upstream_v335")).isFalse()
    assertThat(SqlUtil.tableExists(db, "upstream_v336")).isTrue()
  }

  @Test
  fun upgradeFromIntermediate334_completesCollieSchemaViaOnConfigureAndRunsSignalUpgrades() {
    for (provenanceOnly in listOf(true, false)) {
      for (targetVersion in listOf(333, 335)) {
        JdbcSqliteDatabase.createInMemory().use { jdbcDb ->
          val db = createBase333Database(jdbcDb)
          applyBeta1Schema(
            db = db,
            version = 334,
            includeProvenance = provenanceOnly,
            includeLocalEventExpiry = !provenanceOnly
          )

          val helper = createSignalDatabaseHelper()
          simulateOpen(
            helper = helper,
            db = db,
            targetVersion = targetVersion,
            upstreamMigrations = listOf(334, 335)
          )

          assertThat(db.version).isEqualTo(targetVersion)
          assertThat(CollieDatabaseMigrations.getAppliedVersion(db)).isEqualTo(CollieDatabaseMigrations.DATABASE_VERSION)
          assertThat(SqlUtil.getAllColumns(db, MessageTable.TABLE_NAME)).containsAll(
            MessageTable.SOURCE_KIND,
            MessageTable.SOURCE_DEVICE_ID,
            MessageTable.LOCAL_EVENT_EXPIRES_AT
          )
          assertThat(hasLocalEventExpiryIndex(db)).isTrue()
          for (upstreamVersion in listOf(334, 335)) {
            assertThat(SqlUtil.tableExists(db, "upstream_v$upstreamVersion"))
              .isEqualTo(upstreamVersion <= targetVersion)
          }
        }
      }
    }
  }

  @Test
  fun onConfigureAndDowngrade_rejectUpstreamOrOutOfWindowOrReadOnlyDatabases() {
    val helper = createSignalDatabaseHelper()

    // Pure Signal 335 database without Collie columns must not be reset and must fail downgrade.
    val upstreamSignalDb = signal333MigrationRule.database.also { it.version = 335 }
    helper.configureCollieDatabase(upstreamSignalDb)
    assertThat(upstreamSignalDb.version).isEqualTo(335)
    assertThrows(SQLiteException::class.java) {
      simulateOpen(helper = helper, db = upstreamSignalDb, targetVersion = 333)
    }

    // Pure Signal 334 database without Collie columns must fail.
    upstreamSignalDb.version = 334
    helper.configureCollieDatabase(upstreamSignalDb)
    assertThat(upstreamSignalDb.version).isEqualTo(334)
    assertThrows(SQLiteException::class.java) {
      simulateOpen(helper = helper, db = upstreamSignalDb, targetVersion = 333)
    }

    // Apply Beta 1 schema, then verify out-of-window versions and read-only opens do not mutate.
    applyBeta1Schema(upstreamSignalDb, version = 336, includeProvenance = true, includeLocalEventExpiry = true)
    helper.configureCollieDatabase(upstreamSignalDb)
    assertThat(upstreamSignalDb.version).isEqualTo(336)
    assertThrows(SQLiteException::class.java) {
      simulateOpen(helper = helper, db = upstreamSignalDb, targetVersion = 333)
    }

    upstreamSignalDb.version = 335
    val readOnlyBeta1 = spyk(upstreamSignalDb)
    every { readOnlyBeta1.isReadOnly } returns true
    helper.configureCollieDatabase(readOnlyBeta1)
    assertThat(upstreamSignalDb.version).isEqualTo(335)
    assertThat(SqlUtil.tableExists(upstreamSignalDb, CollieDatabaseMigrations.META_TABLE_NAME)).isFalse()
    assertThrows(SQLiteException::class.java) {
      simulateOpen(helper = helper, db = readOnlyBeta1, targetVersion = 333)
    }
  }

  private fun createBase333Database(jdbcDb: JdbcSqliteDatabase): SQLiteDatabase {
    jdbcDb.execSQL("CREATE TABLE recipient (_id INTEGER PRIMARY KEY)")
    jdbcDb.execSQL("CREATE TABLE thread (_id INTEGER PRIMARY KEY, recipient_id INTEGER NOT NULL)")
    jdbcDb.execSQL("CREATE TABLE message (_id INTEGER PRIMARY KEY, date_sent INTEGER NOT NULL, date_received INTEGER NOT NULL, thread_id INTEGER NOT NULL, from_recipient_id INTEGER NOT NULL, to_recipient_id INTEGER NOT NULL, type INTEGER NOT NULL, body TEXT, link_previews TEXT)")
    return TestSignalSQLiteDatabase(jdbcDb).apply { version = 333 }
  }

  private fun simulateOpen(
    helper: SignalDatabase,
    db: SQLiteDatabase,
    targetVersion: Int,
    upstreamMigrations: List<Int> = emptyList()
  ) {
    helper.configureCollieDatabase(db)
    val currentVersion = db.version
    if (currentVersion != targetVersion) {
      if (db.isReadOnly) {
        if (currentVersion > targetVersion) {
          helper.handleDowngrade(currentVersion, targetVersion)
        }
        throw SQLiteException("Cannot upgrade read-only database from $currentVersion to $targetVersion")
      }
      db.withinTransaction {
        if (currentVersion > targetVersion) {
          helper.handleDowngrade(currentVersion, targetVersion)
        } else {
          for (version in upstreamMigrations.filter { it in (currentVersion + 1)..targetVersion }.sorted()) {
            db.execSQL("CREATE TABLE IF NOT EXISTS upstream_v$version (id INTEGER PRIMARY KEY)")
            db.version = version
          }
          CollieDatabaseMigrations.migrate(context, db)
        }
        db.version = targetVersion
      }
    }
    helper.ensureCollieSchemaOnOpen(db, isReadOnly = db.isReadOnly)
  }

  private fun applyBeta1Schema(
    db: SQLiteDatabase,
    version: Int,
    includeProvenance: Boolean,
    includeLocalEventExpiry: Boolean
  ) {
    if (includeProvenance) {
      db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.SOURCE_KIND} INTEGER NOT NULL DEFAULT 0")
      db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.SOURCE_DEVICE_ID} INTEGER DEFAULT NULL")
    }
    if (includeLocalEventExpiry) {
      db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.LOCAL_EVENT_EXPIRES_AT} INTEGER NOT NULL DEFAULT 0")
      db.execSQL(
        "CREATE INDEX IF NOT EXISTS ${MessageTable.INDEX_LOCAL_EVENT_EXPIRY} ON ${MessageTable.TABLE_NAME} (${MessageTable.LOCAL_EVENT_EXPIRES_AT}) WHERE ${MessageTable.LOCAL_EVENT_EXPIRES_AT} > 0"
      )
    }
    db.version = version
  }
}
