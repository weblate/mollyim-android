/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database.helpers

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.core.content.contentValuesOf
import androidx.sqlite.db.SupportSQLiteDatabase
import org.signal.core.database.SqlUtil
import org.signal.core.database.withinTransaction
import org.signal.core.util.logging.Log
import org.signal.core.util.readToSingleIntOrNull
import org.thoughtcrime.securesms.database.CollieDeleteSanitizer
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.SQLiteDatabase as SignalSqliteDatabase

/**
 * Tracks and applies Collie-only schema additions independently of [SignalDatabaseMigrations.DATABASE_VERSION].
 *
 * Upstream Signal owns `PRAGMA user_version` in `signal.db`. Storing Collie's schema version in [META_TABLE_NAME]
 * ensures future upstream Signal migrations never collide with Collie-added columns or indexes.
 */
object CollieDatabaseMigrations {

  private val TAG: String = Log.tag(CollieDatabaseMigrations::class.java)

  const val META_TABLE_NAME = "collie_schema_meta"
  private const val META_ID_COLUMN = "id"
  private const val META_VERSION_COLUMN = "schema_version"
  private const val META_SINGLETON_ID = 1

  private const val LEGACY_DOWNGRADE_TARGET_VERSION = 333
  private const val LEGACY_DOWNGRADE_MIN_VERSION = 334
  private const val LEGACY_DOWNGRADE_MAX_VERSION = 335

  const val DATABASE_VERSION = 6

  private const val CREATE_META_TABLE = """
    CREATE TABLE IF NOT EXISTS $META_TABLE_NAME (
      $META_ID_COLUMN INTEGER PRIMARY KEY CHECK ($META_ID_COLUMN = $META_SINGLETON_ID),
      $META_VERSION_COLUMN INTEGER NOT NULL
    )
  """

  interface Migration {
    fun migrate(context: Application, db: SignalSqliteDatabase)
  }

  private val collieMigrations: List<Pair<Int, Migration>> = listOf(
    1 to C001_AddMessageSourceProvenance,
    2 to C002_AddLocalEventExpiry,
    3 to C003_AddDeletedMessageCleanupState,
    4 to C004_IndexSharedLinks,
    5 to C005_IndexSharedLinksByThread,
    6 to C006_AddLocalMessageExpiry
  )

  @JvmStatic
  fun onCreate(db: SignalSqliteDatabase) {
    db.execSQL(CREATE_META_TABLE)
    CollieDeleteSanitizer.createTable(db)
    writeVersion(db, DATABASE_VERSION)
  }

  @JvmStatic
  fun getAppliedVersion(db: SupportSQLiteDatabase): Int {
    if (!SqlUtil.tableExists(db, META_TABLE_NAME)) {
      return 0
    }

    return db.query(
      "SELECT $META_VERSION_COLUMN FROM $META_TABLE_NAME WHERE $META_ID_COLUMN = ?",
      arrayOf(META_SINGLETON_ID)
    ).use { cursor ->
      cursor.readToSingleIntOrNull() ?: 0
    }
  }

  @JvmStatic
  fun ensureUpToDate(context: Application, db: SignalSqliteDatabase, isReadOnly: Boolean = false) {
    val appliedVersion = getAppliedVersion(db)
    if (appliedVersion >= DATABASE_VERSION) {
      return
    }

    if (isReadOnly) {
      throw SQLiteException("Can't apply Collie schema migrations from version $appliedVersion to $DATABASE_VERSION on a read-only database")
    }

    migrate(context, db)
  }

  @JvmStatic
  fun migrate(context: Application, db: SignalSqliteDatabase) {
    val appliedVersion = getAppliedVersion(db)
    if (appliedVersion >= DATABASE_VERSION) {
      return
    }

    val pending = collieMigrations
      .sortedBy { (version, _) -> version }
      .filter { (version, _) -> version > appliedVersion && version <= DATABASE_VERSION }

    if (pending.isEmpty()) {
      return
    }

    for ((version, migration) in pending) {
      Log.i(TAG, "Running Collie schema migration for version $version: ${migration.javaClass.simpleName}")
      val startTime = System.currentTimeMillis()
      runInTransactionIfNeeded(db) {
        db.execSQL(CREATE_META_TABLE)
        migration.migrate(context, db)
        writeVersion(db, version)
      }
      Log.i(TAG, "Successfully completed Collie schema migration for version $version in ${System.currentTimeMillis() - startTime} ms")
    }
  }

  /**
   * Checks whether [version] belongs to a TrailBlazer Beta 1 or pre-alignment Collie build (`334..335`)
   * whose `PRAGMA user_version` collided with upstream Signal's numbering.
   */
  @JvmStatic
  fun isLegacyBetaDatabaseVersion(version: Int): Boolean {
    return version in LEGACY_DOWNGRADE_MIN_VERSION..LEGACY_DOWNGRADE_MAX_VERSION
  }

  /**
   * Checks whether [db] carries the Collie schema columns expected for pre-alignment build [version]
   * (`334..335`).
   */
  private fun hasLegacyBetaSchema(db: SupportSQLiteDatabase, version: Int): Boolean {
    if (!isLegacyBetaDatabaseVersion(version) || !SqlUtil.tableExists(db, MessageTable.TABLE_NAME)) {
      return false
    }

    val messageColumns = SqlUtil.getAllColumns(db, MessageTable.TABLE_NAME)
    val hasProvenanceColumns =
      MessageTable.SOURCE_KIND in messageColumns &&
        MessageTable.SOURCE_DEVICE_ID in messageColumns
    val hasLocalEventExpiryColumn = MessageTable.LOCAL_EVENT_EXPIRES_AT in messageColumns

    return when (version) {
      334 -> hasProvenanceColumns || hasLocalEventExpiryColumn
      335 -> hasProvenanceColumns && hasLocalEventExpiryColumn
      else -> false
    }
  }

  /**
   * Returns true only for TrailBlazer Beta 1 / pre-alignment Collie databases (`334..335`) that carry
   * Collie's schema markers without [META_TABLE_NAME] (proving they did not come from a future
   * post-alignment upstream Signal + Collie release).
   */
  @JvmStatic
  fun canRecoverLegacyBetaDatabase(db: SupportSQLiteDatabase, version: Int): Boolean {
    return !SqlUtil.tableExists(db, META_TABLE_NAME) && hasLegacyBetaSchema(db, version)
  }

  /**
   * Runs inside [SignalDatabase.onConfigure] before SQLCipher reads `PRAGMA user_version`, and at the end of a
   * V1 backup restore.
   *
   * Keep this Beta 1 recovery path until TrailBlazer Beta 1 is no longer supported so direct upgrades
   * from Beta 1 (`334..335`) to aligned `333` or any future upstream Signal release (`334+`) normalize
   * `user_version` to `333` in a single transaction before `SQLiteOpenHelper.onUpgrade` runs upstream
   * Signal migrations.
   */
  @JvmStatic
  fun recoverLegacyBetaDatabase(context: Application, db: SignalSqliteDatabase): Boolean {
    if (db.isReadOnly) {
      return false
    }

    val currentVersion = db.version
    if (!canRecoverLegacyBetaDatabase(db, currentVersion)) {
      return false
    }

    Log.w(TAG, "Recovering legacy Collie database version $currentVersion to aligned Signal version $LEGACY_DOWNGRADE_TARGET_VERSION")
    runInTransactionIfNeeded(db) {
      migrate(context, db)
      db.version = LEGACY_DOWNGRADE_TARGET_VERSION
    }
    return true
  }

  @JvmStatic
  fun isMetadataTable(tableName: String?): Boolean {
    return tableName != null && (tableName == META_TABLE_NAME || tableName.startsWith("${META_TABLE_NAME}_"))
  }

  private fun writeVersion(db: SupportSQLiteDatabase, version: Int) {
    db.insert(
      META_TABLE_NAME,
      SignalSqliteDatabase.CONFLICT_REPLACE,
      contentValuesOf(
        META_ID_COLUMN to META_SINGLETON_ID,
        META_VERSION_COLUMN to version
      )
    )
  }

  private inline fun runInTransactionIfNeeded(db: SignalSqliteDatabase, crossinline block: () -> Unit) {
    if (db.inTransaction()) {
      block()
    } else {
      db.withinTransaction {
        block()
      }
    }
  }

  private object C001_AddMessageSourceProvenance : Migration {
    override fun migrate(context: Application, db: SignalSqliteDatabase) {
      val columns = SqlUtil.getAllColumns(db, MessageTable.TABLE_NAME)
      if (MessageTable.SOURCE_KIND !in columns) {
        db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.SOURCE_KIND} INTEGER NOT NULL DEFAULT 0")
      }
      if (MessageTable.SOURCE_DEVICE_ID !in columns) {
        db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.SOURCE_DEVICE_ID} INTEGER DEFAULT NULL")
      }
    }
  }

  private object C002_AddLocalEventExpiry : Migration {
    override fun migrate(context: Application, db: SignalSqliteDatabase) {
      val columns = SqlUtil.getAllColumns(db, MessageTable.TABLE_NAME)
      if (MessageTable.LOCAL_EVENT_EXPIRES_AT !in columns) {
        db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.LOCAL_EVENT_EXPIRES_AT} INTEGER NOT NULL DEFAULT 0")
      }
      db.execSQL(
        "CREATE INDEX IF NOT EXISTS ${MessageTable.INDEX_LOCAL_EVENT_EXPIRY} ON ${MessageTable.TABLE_NAME} (${MessageTable.LOCAL_EVENT_EXPIRES_AT}) WHERE ${MessageTable.LOCAL_EVENT_EXPIRES_AT} > 0"
      )
    }
  }

  private object C003_AddDeletedMessageCleanupState : Migration {
    override fun migrate(context: Application, db: SignalSqliteDatabase) {
      CollieDeleteSanitizer.createTable(db)
    }
  }

  private object C004_IndexSharedLinks : Migration {
    override fun migrate(context: Application, db: SignalSqliteDatabase) {
      db.execSQL(MessageTable.CREATE_SHARED_LINK_INDEX)
    }
  }

  private object C005_IndexSharedLinksByThread : Migration {
    override fun migrate(context: Application, db: SignalSqliteDatabase) {
      db.execSQL(MessageTable.CREATE_THREAD_SHARED_LINK_INDEX)
    }
  }

  private object C006_AddLocalMessageExpiry : Migration {
    override fun migrate(context: Application, db: SignalSqliteDatabase) {
      val columns = SqlUtil.getAllColumns(db, MessageTable.TABLE_NAME)
      if (MessageTable.LOCAL_EXPIRES_IN !in columns) {
        db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.LOCAL_EXPIRES_IN} INTEGER NOT NULL DEFAULT 0")
      }
      if (MessageTable.LOCAL_EXPIRE_STARTED !in columns) {
        db.execSQL("ALTER TABLE ${MessageTable.TABLE_NAME} ADD COLUMN ${MessageTable.LOCAL_EXPIRE_STARTED} INTEGER NOT NULL DEFAULT 0")
      }
      db.execSQL(MessageTable.CREATE_LOCAL_MESSAGE_EXPIRY_INDEX)
    }
  }
}
