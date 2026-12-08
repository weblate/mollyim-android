/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import androidx.sqlite.db.SupportSQLiteDatabase
import org.signal.core.database.withFtsSecureDelete
import org.signal.core.database.withinTransaction
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Shortens the residency of superseded database pages after a message is removed locally.
 *
 * The generation is persisted with the deletion. The asynchronous checkpoint cannot acknowledge
 * a newer commit made after its generation was read. The marker contains no message identifiers.
 * FTS5 secure deletion is applied separately, at the point where a message leaves the live index.
 */
object CollieDeleteSanitizer {

  internal const val TABLE_NAME = "collie_schema_meta_deleted_cleanup"
  private const val BATCH_DELAY_SECONDS = 1L
  private const val RETRY_DELAY_SECONDS = 30L
  private val TAG = Log.tag(CollieDeleteSanitizer::class.java)

  private val lock = Any()
  private val executor by lazy {
    Executors.newSingleThreadScheduledExecutor { runnable ->
      Thread(runnable, "CollieDeletedMessageCleanup").apply { isDaemon = true }
    }
  }

  private var scheduled: ScheduledFuture<*>? = null
  private var scheduleToken: Long = 0

  internal fun createTable(db: SupportSQLiteDatabase) {
    db.execSQL(
      """
      CREATE TABLE IF NOT EXISTS $TABLE_NAME (
        id INTEGER PRIMARY KEY CHECK (id = 1),
        generation INTEGER NOT NULL,
        cleaned_generation INTEGER NOT NULL
      )
      """.trimIndent()
    )
  }

  internal fun isEnabled(isPrimaryDatabase: Boolean = true): Boolean {
    return isPrimaryDatabase && CollieFlags.deletedMessageCleanup && SignalStore.settings.deletedMessageCleanupEnabled
  }

  /**
   * Protect a mutation whose default path does not already request FTS5 secure deletion.
   * For delete paths that already do, call [markPending] inside that existing transaction instead.
   */
  internal fun deleteWithIndexProtection(db: SQLiteDatabase, enabled: Boolean, delete: () -> Int): Int {
    if (!enabled) return delete()
    return db.withFtsSecureDelete(SearchTable.FTS_TABLE_NAME) {
      delete().also { count ->
        if (count > 0) markPending(db)
      }
    }
  }

  internal fun markPending(db: SQLiteDatabase) {
    recordPending(db)
    db.runPostSuccessfulTransaction(TABLE_NAME) { resumeIfEnabled() }
  }

  internal fun recordPending(db: SupportSQLiteDatabase) {
    check(db.inTransaction())
    db.execSQL(
      """
      INSERT INTO $TABLE_NAME (id, generation, cleaned_generation) VALUES (1, 1, 0)
      ON CONFLICT(id) DO UPDATE SET generation = generation + 1
      """.trimIndent()
    )
  }

  internal fun pendingGeneration(db: SupportSQLiteDatabase): Long? {
    return db.query("SELECT generation FROM $TABLE_NAME WHERE id = 1 AND generation > cleaned_generation").use {
      if (it.moveToFirst()) it.getLong(0) else null
    }
  }

  internal fun acknowledge(db: SupportSQLiteDatabase, generation: Long) {
    db.execSQL(
      "UPDATE $TABLE_NAME SET cleaned_generation = ? WHERE id = 1 AND generation = ?",
      arrayOf(generation, generation)
    )
  }

  internal fun truncateWal(db: SupportSQLiteDatabase): Boolean {
    return db.query("PRAGMA main.wal_checkpoint(TRUNCATE)").use {
      it.moveToFirst() && it.getInt(0) == 0 && it.getInt(1) == 0 && it.getInt(2) == 0
    }
  }

  @JvmStatic
  fun onPreferenceChanged(enabled: Boolean) {
    if (enabled) {
      resumeIfEnabled()
    } else {
      synchronized(lock) {
        scheduleToken++
        scheduled?.cancel(false)
        scheduled = null
      }
    }
  }

  /** Called after unlock and after a successful delete transaction. Never opens a locked database. */
  @JvmStatic
  fun resumeIfEnabled() {
    if (canRun()) schedule(BATCH_DELAY_SECONDS)
  }

  private fun canRun(): Boolean {
    return CollieFlags.deletedMessageCleanup && !KeyCachingService.isLocked() && isEnabled()
  }

  private fun schedule(delaySeconds: Long) {
    synchronized(lock) {
      if (scheduled != null) return

      val token = ++scheduleToken
      scheduled = executor.schedule({
        synchronized(lock) {
          if (token != scheduleToken) return@schedule
          scheduled = null
        }
        cleanPending()
      }, delaySeconds, TimeUnit.SECONDS)
    }
  }

  private fun cleanPending() {
    if (!canRun()) return

    val retry = try {
      val db = SignalDatabase.writableDatabase
      val generation = pendingGeneration(db) ?: return
      if (!canRun()) return
      if (truncateWal(db)) {
        acknowledge(db, generation)
        pendingGeneration(db) != null
      } else {
        true
      }
    } catch (e: android.database.SQLException) {
      // Busy and temporarily inaccessible databases must not lose the durable cleanup marker.
      Log.w(TAG, "Post-delete database cleanup did not complete")
      true
    } catch (e: IllegalStateException) {
      // SQLCipher may close the connection pool while the app locks or restores a backup.
      Log.w(TAG, "Post-delete database became unavailable")
      true
    }

    if (retry && canRun()) schedule(RETRY_DELAY_SECONDS)
  }
}
