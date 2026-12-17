/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.database

import android.app.Application
import android.database.MatrixCursor
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.database.withinTransaction
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import org.thoughtcrime.securesms.testing.TestSignalSQLiteDatabase
import java.util.concurrent.Callable
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class CollieDeleteSanitizerTest {

  private fun openTestDb(): SQLiteDatabase {
    val db = TestSignalSQLiteDatabase(JdbcSqliteDatabase.createInMemory())
    CollieDeleteSanitizer.createTable(db)
    return db
  }

  @Test
  fun wrappersOfOneDatabaseShareOneMarkerPerCommit() {
    val db = TestSignalSQLiteDatabase(JdbcSqliteDatabase.createInMemory())
    CollieDeleteSanitizer.createTable(db)
    db.deferPostTransactionTasks = true
    // The app returns a new wrapper on every database access.
    val otherWrapper = spyk(db)
    val sanitizer = CollieDeleteSanitizer(
      writableDatabaseProvider = { db },
      purgeSearchIndex = { true },
      rewriteStalePreviews = {},
      isEnabledProvider = { true },
      isLockedProvider = { true },
      executor = RecordingScheduledExecutor()
    )

    db.withinTransaction {
      sanitizer.markPending(db)
      sanitizer.markPending(otherWrapper)
    }

    assertThat(CollieDeleteSanitizer.pendingGeneration(db)).isEqualTo(1L)
  }

  @Test
  fun eachSanitizerCleansOnlyItsOwningDatabase() {
    val primaryReal = openTestDb()
    val secondaryReal = openTestDb()
    val primaryDb = spyk(primaryReal)
    val secondaryDb = spyk(secondaryReal)
    val executor = RecordingScheduledExecutor()

    every { primaryDb.query("PRAGMA main.wal_checkpoint(TRUNCATE)") } answers {
      MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply { addRow(arrayOf(0, 0, 0)) }
    }
    every { secondaryDb.query("PRAGMA main.wal_checkpoint(TRUNCATE)") } answers {
      MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply { addRow(arrayOf(0, 0, 0)) }
    }

    val primary = CollieDeleteSanitizer(
      writableDatabaseProvider = { primaryDb },
      purgeSearchIndex = { true },
      rewriteStalePreviews = {},
      isEnabledProvider = { true },
      isLockedProvider = { false },
      executor = executor
    )
    val secondary = CollieDeleteSanitizer(
      writableDatabaseProvider = { secondaryDb },
      purgeSearchIndex = { true },
      rewriteStalePreviews = {},
      isEnabledProvider = { true },
      isLockedProvider = { false },
      executor = executor
    )

    secondaryReal.withinTransaction { secondary.markPending(it) }
    assertThat(CollieDeleteSanitizer.pendingGeneration(primaryReal)).isNull()
    assertThat(CollieDeleteSanitizer.pendingGeneration(secondaryReal)).isEqualTo(1L)

    primary.cleanPending()
    assertThat(CollieDeleteSanitizer.pendingGeneration(secondaryReal)).isEqualTo(1L)

    secondary.cleanPending()
    assertThat(CollieDeleteSanitizer.pendingGeneration(secondaryReal)).isNull()
  }

  @Test
  fun closeCancelsScheduledCleanupAndPreventsReopeningClosedDatabase() {
    val executor = RecordingScheduledExecutor()
    var dbAccessCount = 0
    val sanitizer = CollieDeleteSanitizer(
      writableDatabaseProvider = {
        dbAccessCount++
        throw IllegalStateException("database already closed")
      },
      purgeSearchIndex = { true },
      rewriteStalePreviews = {},
      isEnabledProvider = { true },
      isLockedProvider = { false },
      executor = executor
    )

    sanitizer.resume()
    assertThat(executor.tasks.size).isEqualTo(1)
    assertThat(executor.tasks.single().cancelled).isFalse()

    sanitizer.close()

    assertThat(executor.tasks.single().cancelled).isTrue()
    assertThat(sanitizer.isEnabled()).isFalse()

    // Even if a previously queued runnable executes or resume is called again,
    // the closed sanitizer never touches the database or schedules retries.
    executor.tasks.single().runnable.run()
    sanitizer.resume()
    sanitizer.cleanPending()

    assertThat(dbAccessCount).isEqualTo(0)
    assertThat(executor.tasks.size).isEqualTo(1)
  }

  @Test
  fun busyTruncateReschedulesRetryWithoutAcknowledging() {
    val realDb = openTestDb()
    val db = spyk(realDb)
    val executor = RecordingScheduledExecutor()

    every { db.query("PRAGMA main.wal_checkpoint(TRUNCATE)") } returns MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply {
      addRow(arrayOf(1, 4, 2))
    }

    val sanitizer = CollieDeleteSanitizer(
      writableDatabaseProvider = { db },
      purgeSearchIndex = { true },
      rewriteStalePreviews = {},
      isEnabledProvider = { true },
      isLockedProvider = { false },
      executor = executor
    )

    realDb.withinTransaction { CollieDeleteSanitizer.recordPending(it) }
    sanitizer.cleanPending()

    assertThat(CollieDeleteSanitizer.pendingGeneration(realDb)).isEqualTo(1L)
    assertThat(executor.tasks.size).isEqualTo(1)
    assertThat(executor.tasks.single().delaySeconds).isEqualTo(30L)
  }

  @Test
  fun closedDatabaseIllegalStateExceptionDoesNotReschedule() {
    val executor = RecordingScheduledExecutor()
    lateinit var sanitizer: CollieDeleteSanitizer
    sanitizer = CollieDeleteSanitizer(
      writableDatabaseProvider = {
        sanitizer.close()
        throw IllegalStateException("pool closed during eviction")
      },
      purgeSearchIndex = { true },
      rewriteStalePreviews = {},
      isEnabledProvider = { true },
      isLockedProvider = { false },
      executor = executor
    )

    sanitizer.cleanPending()

    assertThat(executor.tasks.size).isEqualTo(0)
  }

  @Test
  fun searchIndexMergesAreRateLimitedAndMustFinishBeforeAcknowledging() {
    val realDb = openTestDb()
    val db = spyk(realDb)
    val executor = RecordingScheduledExecutor()
    var now = 100_000L
    var merges = 0
    var mergeFinishes = false

    every { db.query("PRAGMA main.wal_checkpoint(TRUNCATE)") } answers {
      MatrixCursor(arrayOf("busy", "log", "checkpointed")).apply { addRow(arrayOf(0, 0, 0)) }
    }

    val sanitizer = CollieDeleteSanitizer(
      writableDatabaseProvider = { db },
      purgeSearchIndex = {
        merges++
        mergeFinishes
      },
      rewriteStalePreviews = {},
      isEnabledProvider = { true },
      isLockedProvider = { false },
      executor = executor,
      elapsedMillis = { now }
    )

    realDb.withinTransaction { CollieDeleteSanitizer.recordPending(it) }
    sanitizer.cleanPending()
    assertThat(CollieDeleteSanitizer.pendingGeneration(realDb)).isEqualTo(1L)

    mergeFinishes = true
    executor.tasks.single().runnable.run()
    assertThat(merges).isEqualTo(1)
    assertThat(executor.tasks.last().delaySeconds).isEqualTo(21L)

    now += 20_000
    executor.tasks.last().runnable.run()
    assertThat(merges).isEqualTo(2)
    assertThat(CollieDeleteSanitizer.pendingGeneration(realDb)).isNull()
  }

  private class RecordingScheduledExecutor : ScheduledExecutorService by mockk(relaxed = true) {
    data class RecordedTask(
      val runnable: Runnable,
      val delaySeconds: Long,
      var cancelled: Boolean = false
    )

    val tasks = mutableListOf<RecordedTask>()

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
      val recorded = RecordedTask(command, unit.toSeconds(delay))
      tasks += recorded
      return object : ScheduledFuture<Any?> {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
          recorded.cancelled = true
          return true
        }
        override fun isCancelled(): Boolean = recorded.cancelled
        override fun isDone(): Boolean = false
        override fun get(): Any? = null
        override fun get(timeout: Long, unit: TimeUnit): Any? = null
        override fun getDelay(unit: TimeUnit): Long = delay
        override fun compareTo(other: Delayed): Int = 0
      }
    }

    override fun <V : Any?> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> {
      throw UnsupportedOperationException()
    }
  }
}
