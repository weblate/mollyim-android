/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.backup

import android.app.Application
import android.content.ContentValues
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import net.zetetic.database.sqlcipher.SQLiteTransactionListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.database.SqlUtil
import org.signal.core.models.ServiceId
import org.signal.core.util.crypto.AttachmentSecret
import org.signal.libsignal.protocol.kdf.HKDF
import org.signal.storage.database.DatabaseSecret
import org.signal.storage.keyvalue.KeyValueDatabase
import org.thoughtcrime.securesms.backup.proto.SqlStatement
import org.thoughtcrime.securesms.calls.permissions.CallPermissions
import org.thoughtcrime.securesms.database.SQLiteDatabase
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.helpers.CollieDatabaseMigrations
import org.thoughtcrime.securesms.database.helpers.SignalDatabaseMigrations
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import org.thoughtcrime.securesms.testutil.MockSignalStoreRule
import org.thoughtcrime.securesms.testutil.SignalDatabaseMigrationRule
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import net.zetetic.database.sqlcipher.SQLiteDatabase as SqlCipherDatabase

/**
 * Opens the database through the real [SignalDatabase] callbacks and kills the process before every
 * single write, then opens whatever was left on disk and does it again, until no new on-disk state
 * appears. Every reachable state must still open, with every expected column and every message.
 *
 * Real: the Signal and Collie migrations, the Beta repair, the V1 backup importer, SQLite's own
 * commit and rollback on a file. Copied here: SQLCipher's open sequence, in [Attempt.open].
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class DatabaseOpenCrashSafetyTest {

  @get:Rule
  val store = MockSignalStoreRule()

  @get:Rule
  val temp = TemporaryFolder()

  /** The first Collie release used version 330. Every Stable version since then is a state on this path. */
  @get:Rule
  val version330 = SignalDatabaseMigrationRule(330)

  @get:Rule
  val version333 = SignalDatabaseMigrationRule(333)

  private val helper = SignalDatabase(
    context = ApplicationProvider.getApplicationContext(),
    databaseSecret = DatabaseSecret.fromBytes(ByteArray(32)),
    attachmentSecret = AttachmentSecret(null, null, ByteArray(32)),
    name = "crash-safety-test.db"
  )

  @Test
  fun `stable upgrade survives being killed at any write`() {
    assertEveryReachableStateOpens(saveWithMessages(version330.database, "stable.db", version = 330))
  }

  @Test
  fun `beta 335 upgrade survives being killed at any write`() {
    assertEveryReachableStateOpens(beta335())
  }

  @Test
  fun `interrupted beta 334 upgrade survives being killed at any write`() {
    val file = saveWithMessages(version333.database, "beta334.db", version = 333)
    JdbcSqliteDatabase.openFile(file).use {
      BETA_334.forEach(it::execSQL)
      it.version = 334
    }
    assertEveryReachableStateOpens(file)
  }

  @Test
  fun `restored beta 335 backup survives being killed at any write`() {
    val file = temp.newFile("restored.db")
    JdbcSqliteDatabase.openFile(file).use { it.version = SignalDatabaseMigrations.DATABASE_VERSION }

    // The key only encrypts the backup stream. A fixed one avoids needing libsignal's native library here.
    mockkStatic(HKDF::class)
    every { HKDF.deriveSecrets(any(), any(), any()) } returns ByteArray(64)
    try {
      importV1Backup(backup = exportV1Backup(beta335()), into = file)
    } finally {
      unmockkStatic(HKDF::class)
    }

    assertEveryReachableStateOpens(file)
  }

  private fun assertEveryReachableStateOpens(start: File) {
    val seen = mutableSetOf<String>()
    val queue = ArrayDeque<Pair<File, String>>()
    val failures = mutableListOf<String>()
    val expectedColumns = columnsAfterPlainUpgrade()

    fun visit(file: File, history: String) {
      val (description, fingerprint) = JdbcSqliteDatabase.openFile(file).use { describe(it) to fingerprint(it) }
      if (seen.add(fingerprint)) {
        queue += file to "$history -> [$description]"
      } else {
        file.delete()
      }
    }

    visit(start, "start")
    while (queue.isNotEmpty()) {
      val (state, history) = queue.removeFirst()

      val complete = copyOf(state)
      val writes = try {
        Attempt(complete, killBeforeWrite = null).use { it.open() }
      } catch (e: Exception) {
        failures += "$history -> open fails: ${e.message}"
        null
      }
      if (writes != null) {
        JdbcSqliteDatabase.openFile(complete).use {
          assertEquals(history, SignalDatabaseMigrations.DATABASE_VERSION, it.version)
          assertEquals(history, CollieDatabaseMigrations.DATABASE_VERSION, CollieDatabaseMigrations.getAppliedVersion(it))
          assertEquals(history, MESSAGES, messagesIn(it))
          assertEquals(history, expectedColumns, columnsIn(it))
        }
      }
      complete.delete()

      // When the open fails there is no write count, so keep going until the failure comes before the kill.
      for (kill in 0 until (writes ?: Int.MAX_VALUE)) {
        val killed = copyOf(state)
        try {
          Attempt(killed, killBeforeWrite = kill).use { it.open() }
        } catch (_: ProcessKilled) {
          visit(killed, "$history -> killed")
          continue
        } catch (_: Exception) {
          visit(killed, "$history -> crashed")
        }
        break
      }
    }

    println("Explored ${seen.size} distinct on-disk states from ${start.name}; ${failures.size} cannot be opened")
    assertTrue("States that can no longer be opened:\n" + failures.joinToString("\n"), failures.isEmpty())
  }

  /** An upgrade with no repair and no interruption, which DatabaseConsistencyTest compares with a fresh install. */
  private fun columnsAfterPlainUpgrade(): Set<String> {
    val context = ApplicationProvider.getApplicationContext<Application>()
    SignalDatabaseMigrations.migrate(context, version333.database, 333, SignalDatabaseMigrations.DATABASE_VERSION)
    CollieDatabaseMigrations.migrate(context, version333.database)
    return columnsIn(version333.database)
  }

  /** One process lifetime. It dies just before write number [killBeforeWrite], and SQLite recovers the file. */
  private inner class Attempt(file: File, private val killBeforeWrite: Int?) : AutoCloseable {
    private val database = JdbcSqliteDatabase.openFile(file)
    private var writes = 0
    private var dead = false

    init {
      process = this
    }

    /** Same order as SQLiteOpenHelper.getDatabaseLocked in sqlcipher-android 4.21.0. Returns the number of writes. */
    fun open(): Int {
      val newVersion = SignalDatabaseMigrations.DATABASE_VERSION
      helper.onConfigure(sqlCipher)
      val version = sqlCipher.version
      if (version != newVersion) {
        sqlCipher.beginTransaction()
        try {
          if (version > newVersion) helper.onDowngrade(sqlCipher, version, newVersion) else helper.onUpgrade(sqlCipher, version, newVersion)
          sqlCipher.version = newVersion
          sqlCipher.setTransactionSuccessful()
        } finally {
          sqlCipher.endTransaction()
        }
      }
      helper.onOpen(sqlCipher)
      return writes
    }

    fun <T> run(block: JdbcSqliteDatabase.() -> T): T {
      if (dead) throw ProcessKilled()
      return database.block()
    }

    fun <T> write(block: JdbcSqliteDatabase.() -> T): T = run {
      if (writes == killBeforeWrite) {
        dead = true
        throw ProcessKilled()
      }
      writes++
      block()
    }

    override fun close() {
      database.close()
      clearMocks(sqlCipher, answers = false)
    }
  }

  private lateinit var process: Attempt

  /** SQLCipher needs Android's native library, so its Java class is a shell around the same SQL engine on the JVM. */
  private val sqlCipher: SqlCipherDatabase = mockk {
    every { isReadOnly } returns false
    every { inTransaction() } answers { process.run { inTransaction() } }
    every { version } answers { process.run { version } }
    every { version = any() } answers { process.write { version = firstArg() } }
    every { setForeignKeyConstraintsEnabled(any()) } answers { process.run { setForeignKeyConstraintsEnabled(firstArg()) } }
    every { beginTransaction() } answers { process.run { beginTransaction() } }
    every { beginTransactionWithListener(any<SQLiteTransactionListener>()) } answers { process.run { beginTransaction() } }
    every { setTransactionSuccessful() } answers { process.write { setTransactionSuccessful() } }
    every { endTransaction() } answers { process.run { endTransaction() } }
    every { execSQL(any<String>()) } answers { process.write { execSQL(firstArg<String>()) } }
    every { execSQL(any<String>(), any<Array<Any?>>()) } answers { process.write { execSQL(firstArg<String>(), secondArg<Array<Any?>>()) } }
    every { insertWithOnConflict(any(), any(), any(), any()) } answers { process.write { insert(firstArg(), arg(3), thirdArg<ContentValues>()) } }
    every { update(any(), any(), any(), any(), any()) } answers { process.write { update(firstArg(), secondArg(), thirdArg(), arg(3), arg(4)) } }
    every { delete(any(), any(), any()) } answers { process.write { delete(firstArg(), secondArg(), thirdArg()) } }
    every { query(any<String>()) } answers { process.run { query(firstArg<String>()) } }
    every { query(any<String>(), any<Array<out Any?>>()) } answers { process.run { query(firstArg<String>(), secondArg<Array<out Any?>>()) } }
    every { rawQuery(any<String>(), isNull<Array<String>>()) } answers { process.run { query(firstArg<String>()) } }
    every { rawQuery(any<String>(), any<Array<String>>()) } answers { process.run { query(firstArg<String>(), secondArg<Array<out Any?>>()) } }
    every { rawQuery(any<String>(), *anyVararg()) } answers { process.run { query(firstArg<String>(), secondArg<Array<out Any?>>()) } }
  }

  /** An [Error], so that no production `catch` can mistake it for a recoverable failure. */
  private class ProcessKilled : Error()

  private fun copyOf(state: File): File = temp.newFile().also { state.copyTo(it, overwrite = true) }

  private fun beta335(): File {
    val file = saveWithMessages(version333.database, "beta335.db", version = 333)
    JdbcSqliteDatabase.openFile(file).use {
      (BETA_334 + BETA_335).forEach(it::execSQL)
      it.version = 335
    }
    return file
  }

  private fun saveWithMessages(source: SQLiteDatabase, name: String, version: Int): File {
    val file = File(temp.root, name)
    source.execSQL("VACUUM INTO '${file.absolutePath}'")
    JdbcSqliteDatabase.openFile(file).use { db ->
      db.version = version
      db.execSQL("INSERT INTO recipient (_id) VALUES (10)")
      db.execSQL("INSERT INTO thread (_id, recipient_id) VALUES (20, 10)")
      for ((id, body) in MESSAGES) {
        db.execSQL(
          "INSERT INTO message (_id, date_sent, date_received, thread_id, from_recipient_id, to_recipient_id, type, body) VALUES (?, ?, 101, 20, 10, 10, 1, ?)",
          arrayOf(id, id, body)
        )
      }
    }
    return file
  }

  private fun exportV1Backup(source: File): ByteArray {
    val output = ByteArrayOutputStream()
    val writer = BackupFrameOutputStream(output, PASSPHRASE)
    JdbcSqliteDatabase.openFile(source).use { db ->
      writer.writeDatabaseVersion(db.version)
      val schema = rows(db, "SELECT sql FROM sqlite_master WHERE sql NOT NULL AND name NOT LIKE 'sqlite_%' ORDER BY type = 'table' DESC")
      val inserts = listOf("recipient", "thread", "message").flatMap { table ->
        val columns = SqlUtil.getAllColumns(db, table).toList()
        val literals = columns.joinToString(" || ', ' || ") { "quote($it)" }
        rows(db, "SELECT 'INSERT INTO $table (${columns.joinToString()}) VALUES (' || $literals || ')' FROM $table")
      }
      (schema + inserts).forEach { writer.write(SqlStatement(statement = it)) }
    }
    writer.writeEnd()
    writer.close()
    return output.toByteArray()
  }

  private fun importV1Backup(backup: ByteArray, into: File) {
    val keyValueDatabase = mockk<KeyValueDatabase>(relaxed = true)
    every { keyValueDatabase.sqlCipherDatabase } returns mockk(relaxed = true)
    every { SignalStore.account.aci } returns ServiceId.ACI.from(UUID.fromString("10000000-0000-0000-0000-000000000002"))
    justRun { SignalStore.blockUntilAllWritesFinished() }
    CallPermissions.setRevocationListener {}
    mockkObject(KeyValueDatabase.Companion)
    mockkStatic(KeyValueDatabase::class, AppDependencies::class)
    every { AppDependencies.application } returns ApplicationProvider.getApplicationContext()
    every { KeyValueDatabase.getInstance(any()) } returns keyValueDatabase
    try {
      Attempt(into, killBeforeWrite = null).use {
        FullBackupImporter.importFile(ApplicationProvider.getApplicationContext(), mockk(), sqlCipher, backup.inputStream(), PASSPHRASE, false)
      }
    } finally {
      CallPermissions.endAllSessions()
      unmockkStatic(KeyValueDatabase::class, AppDependencies::class)
      unmockkObject(KeyValueDatabase.Companion)
    }
  }

  private fun rows(db: SupportSQLiteDatabase, sql: String): List<String> {
    return db.query(sql).use { cursor -> generateSequence { if (cursor.moveToNext()) cursor.getString(0) else null }.toList() }
  }

  private fun messagesIn(db: SupportSQLiteDatabase): Map<Long, String> {
    return rows(db, "SELECT _id || ':' || body FROM message").associate { it.substringBefore(':').toLong() to it.substringAfter(':') }
  }

  private fun columnsIn(db: SupportSQLiteDatabase): Set<String> {
    return SqlUtil.getAllTables(db).flatMap { table -> SqlUtil.getAllColumns(db, table).map { "$table.$it" } }.toSet()
  }

  private fun describe(db: SupportSQLiteDatabase): String {
    val collieColumns = columnsIn(db).intersect(COLLIE_COLUMNS).size
    return "Signal ${db.version}, Collie ${CollieDatabaseMigrations.getAppliedVersion(db)}, $collieColumns of ${COLLIE_COLUMNS.size} Collie columns"
  }

  private fun fingerprint(db: SupportSQLiteDatabase): String {
    return "${describe(db)} ${messagesIn(db)} ${rows(db, "SELECT sql FROM sqlite_master WHERE sql NOT NULL ORDER BY sql")}"
  }

  companion object {
    private const val PASSPHRASE = "123456789012345678901234567890"
    private val MESSAGES = mapOf(30L to "first", 31L to "second")
    private val COLLIE_COLUMNS = setOf("message.source_kind", "message.source_device_id", "message.local_event_expires_at")

    /** V334 and V335 exactly as Beta 8.37.3-2-beta1 shipped them. Never change these. */
    private val BETA_334 = listOf(
      "ALTER TABLE message ADD COLUMN source_kind INTEGER NOT NULL DEFAULT 0",
      "ALTER TABLE message ADD COLUMN source_device_id INTEGER DEFAULT NULL"
    )
    private val BETA_335 = listOf(
      "ALTER TABLE message ADD COLUMN local_event_expires_at INTEGER NOT NULL DEFAULT 0",
      "CREATE INDEX IF NOT EXISTS message_local_event_expiry_index ON message (local_event_expires_at) WHERE local_event_expires_at > 0"
    )
  }
}
