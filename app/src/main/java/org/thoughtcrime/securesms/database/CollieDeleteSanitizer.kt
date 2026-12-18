/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.os.SystemClock
import androidx.sqlite.db.SupportSQLiteDatabase
import org.signal.core.database.withFtsSecureDelete
import org.signal.core.database.withinTransaction
import org.signal.core.util.logging.Log
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.service.KeyCachingService
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Shortens the residency of superseded database pages after a message is removed locally.
 *
 * Each [SignalDatabase] owns its own sanitizer so secondary or isolated account databases
 * checkpoint their own WAL and cancel scheduled work when closed.
 *
 * The generation is persisted right after the deletion commits. The asynchronous checkpoint cannot acknowledge
 * a newer commit made after its generation was read. The marker contains no message identifiers.
 * FTS5 secure deletion is applied at the point where a message leaves the live index. It only removes the newest index entry,
 * and every message update leaves an older one behind, so each cleanup pass also merges the search index to drop those.
 * Thread previews are rewritten after the delete commits, so each pass also redoes any rewrite that the process did not live to finish.
 */
class CollieDeleteSanitizer(
  private val writableDatabaseProvider: () -> SQLiteDatabase,
  /** Merges the search index. Returns false if it ran out of time and needs another pass. */
  private val purgeSearchIndex: () -> Boolean,
  /** Rewrites thread previews that still show a deleted message. */
  private val rewriteStalePreviews: () -> Unit,
  private val isEnabledProvider: () -> Boolean = {
    CollieFlags.deletedMessageCleanup && SignalStore.settings.deletedMessageCleanupEnabled
  },
  private val isLockedProvider: () -> Boolean = { KeyCachingService.isLocked() },
  private val executor: ScheduledExecutorService = sharedExecutor,
  private val elapsedMillis: () -> Long = { SystemClock.elapsedRealtime() }
) : Closeable {

  @Volatile
  private var closed = false
  private val lock = Any()
  private var scheduled: ScheduledFuture<*>? = null
  private var scheduleToken: Long = 0

  /** When the last search index merge started. Only used on the cleanup thread. */
  private var lastPurgeMillis: Long? = null

  internal fun isEnabled(): Boolean {
    return !closed && isEnabledProvider()
  }

  /**
   * Protect a mutation whose default path does not already request FTS5 secure deletion.
   * For delete paths that already do, call [markPending] from inside that existing transaction instead.
   */
  internal fun deleteWithIndexProtection(db: SQLiteDatabase, enabled: Boolean, delete: () -> Int): Int {
    if (!enabled) return delete()
    return db.withFtsSecureDelete(SearchTable.FTS_TABLE_NAME) {
      delete().also { count ->
        if (count > 0) markPending(db)
      }
    }
  }

  /**
   * Records that a delete needs cleanup. Never fails that delete: attachment files may already be unlinked, so rolling back
   * would restore messages without their files. A full disk or an I/O error rolls back the whole transaction, not only the
   * failed statement, so inside a transaction the write waits for the commit and then runs on its own.
   * A process that dies between the two leaves this delete without a marker.
   */
  internal fun markPending(db: SQLiteDatabase) {
    if (closed) return
    // Once per database and commit. Pending tasks are shared by every database on this thread, and every access to a
    // database returns a new wrapper, so the key is this sanitizer. A task can outlive its connection, as after a restore.
    db.runPostSuccessfulTransaction("$TABLE_NAME:${System.identityHashCode(this)}") {
      try {
        recordPending(writableDatabaseProvider())
        resume()
      } catch (e: android.database.SQLException) {
        Log.w(TAG, "Could not record post-delete database cleanup", e)
      }
    }
  }

  /**
   * Runs [rewrite] of rows derived from deleted messages, such as thread snippets, and records cleanup once that commits.
   * The message delete must not share this commit unless it already did: attachment files are unlinked as rows are removed,
   * so a failed rewrite must not be able to bring those rows back.
   */
  internal fun <T> rewriteWithCleanup(db: SQLiteDatabase, enabled: Boolean, rewrite: () -> T): T {
    if (!enabled) return rewrite()
    return db.withinTransaction {
      val result = rewrite()
      markPending(it)
      result
    }
  }

  internal fun markPendingIfEnabled(db: SQLiteDatabase) {
    if (isEnabled()) markPending(db)
  }

  fun setPreferenceEnabled(enabled: Boolean) {
    if (enabled) {
      resume()
    } else {
      cancelScheduled()
    }
  }

  /** Called after unlock and after a successful delete transaction. Never opens a locked database. */
  fun resume() {
    if (canRun()) schedule(BATCH_DELAY_SECONDS)
  }

  /** Stops future scheduling and cancels any queued retry before the owning database closes. */
  override fun close() {
    closed = true
    cancelScheduled()
  }

  private fun cancelScheduled() {
    synchronized(lock) {
      scheduleToken++
      scheduled?.cancel(false)
      scheduled = null
    }
  }

  private fun canRun(): Boolean {
    return !closed && !isLockedProvider() && isEnabledProvider()
  }

  private fun schedule(delaySeconds: Long) {
    synchronized(lock) {
      if (closed || scheduled != null) return

      val token = ++scheduleToken
      scheduled = executor.schedule({
        synchronized(lock) {
          if (closed || token != scheduleToken) return@schedule
          scheduled = null
        }
        cleanPending()
      }, delaySeconds, TimeUnit.SECONDS)
    }
  }

  internal fun cleanPending() {
    if (!canRun()) return

    val retry = try {
      val db = writableDatabaseProvider()
      val generation = pendingGeneration(db) ?: return
      if (!canRun()) return

      // Merging rewrites the whole search index, so limit how often a steady stream of deletes can cause it.
      val wait = lastPurgeMillis?.let { it + MIN_PURGE_INTERVAL_MILLIS - elapsedMillis() } ?: 0
      if (wait > 0) {
        schedule(TimeUnit.MILLISECONDS.toSeconds(wait) + 1)
        return
      }
      lastPurgeMillis = elapsedMillis()
      // After reading the generation and before acknowledging it, so no acknowledged delete can still show in a preview.
      rewriteStalePreviews()
      val purged = purgeSearchIndex()

      if (!canRun()) return
      if (truncateWal(db) && purged) {
        acknowledge(db, generation)
        pendingGeneration(db) != null
      } else {
        true
      }
    } catch (e: android.database.SQLException) {
      // Busy and temporarily inaccessible databases must not lose the durable cleanup marker.
      Log.w(TAG, "Post-delete database cleanup did not complete")
      !closed
    } catch (e: IllegalStateException) {
      // SQLCipher may close the connection pool while the app locks, evicts a lifetime, or restores a backup.
      Log.w(TAG, "Post-delete database became unavailable")
      !closed
    }

    if (retry && canRun()) schedule(RETRY_DELAY_SECONDS)
  }

  companion object {
    internal const val TABLE_NAME = "collie_schema_meta_deleted_cleanup"
    private const val BATCH_DELAY_SECONDS = 1L
    private const val RETRY_DELAY_SECONDS = 30L
    private const val MIN_PURGE_INTERVAL_MILLIS = 20_000L
    private val TAG = Log.tag(CollieDeleteSanitizer::class.java)

    private val sharedExecutor: ScheduledExecutorService by lazy {
      Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "CollieDeletedMessageCleanup").apply { isDaemon = true }
      }
    }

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

    internal fun recordPending(db: SupportSQLiteDatabase) {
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
      SignalDatabase.instance?.deleteSanitizer?.setPreferenceEnabled(enabled)
    }

    /** Called after unlock and after a successful delete transaction. Never opens a locked database. */
    @JvmStatic
    fun resumeIfEnabled() {
      SignalDatabase.instance?.deleteSanitizer?.resume()
    }
  }
}
