package org.thoughtcrime.securesms.backup

import android.app.Application
import android.database.Cursor
import io.mockk.every
import io.mockk.mockk
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.util.eventbus.EventBus
import org.thoughtcrime.securesms.database.MessageTable
import org.thoughtcrime.securesms.database.helpers.CollieDatabaseMigrations
import org.thoughtcrime.securesms.testing.JdbcSqliteDatabase
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class FullBackupExporterTest {

  @Test
  fun `table export progress crosses integer boundary`() {
    val cursor = mockk<Cursor>(relaxUnitFun = true) {
      every { moveToNext() } returnsMany listOf(true, true, false)
      every { columnCount } returns 0
    }
    val db = mockk<SQLiteDatabase> {
      every { rawQuery("SELECT * FROM synthetic", null) } returns cursor
    }
    val output = mockk<BackupFrameOutputStream>(relaxUnitFun = true)
    val progress = mutableListOf<Long>()
    val subscription = EventBus.default.subscribe(BackupEvent::class.java) { progress.add(it.count) }
    try {
      val result = FullBackupExporter.exportTable("synthetic", db, output, null, null, Int.MAX_VALUE.toLong() - 1, Long.MAX_VALUE) { false }
      assertEquals(Int.MAX_VALUE.toLong() + 1, result)
      assertEquals(listOf(Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong() + 1), progress)
    } finally {
      subscription.unsubscribe()
    }
  }

  @Test
  fun `started disappearing messages are excluded even with substantial time remaining`() {
    val row = messageCursor(id = 1, expiresIn = 7 * 86_400_000L, expireStarted = System.currentTimeMillis())

    assertFalse(FullBackupExporter.isNonExpiringMessage(mockk(), row))
  }

  @Test
  fun `an old revision is excluded when the latest revision has started expiring`() {
    val old = messageCursor(id = 1, latestRevisionId = 2)
    val latest = messageCursor(id = 2, expiresIn = 86_400_000L, expireStarted = System.currentTimeMillis())
    val db = mockk<SQLiteDatabase>()
    every { db.query(MessageTable.TABLE_NAME, any<Array<String>>(), any<String>(), any<Array<String>>(), null, null, null) } returns latest

    assertFalse(FullBackupExporter.isNonExpiringMessage(db, old))
  }

  @Test
  fun `a revision cycle stops at the repeated message`() {
    val first = messageCursor(id = 1, latestRevisionId = 2)
    val second = messageCursor(id = 2, latestRevisionId = 1)
    val db = mockk<SQLiteDatabase>()
    every { db.query(MessageTable.TABLE_NAME, any<Array<String>>(), any<String>(), any<Array<String>>(), null, null, null) } returnsMany listOf(second, first)

    assertTrue(FullBackupExporter.isNonExpiringMessage(db, first))
  }

  @Test
  fun `messages whose disappearing timer has not started remain exportable`() {
    assertTrue(FullBackupExporter.isNonExpiringMessage(mockk(), messageCursor(id = 1, expiresIn = 60_000L)))
  }

  @Test
  fun `an older started timer does not override the latest revision`() {
    val old = messageCursor(id = 1, expiresIn = 60_000L, expireStarted = 1, latestRevisionId = 2)
    val latest = messageCursor(id = 2)
    val db = mockk<SQLiteDatabase>()
    every { db.query(MessageTable.TABLE_NAME, any<Array<String>>(), any<String>(), any<Array<String>>(), null, null, null) } returns latest

    assertTrue(FullBackupExporter.isNonExpiringMessage(db, old))
  }

  @Test
  fun `a missing revision is excluded`() {
    val missing = messageCursor(id = 2)
    every { missing.moveToFirst() } returns false
    val db = mockk<SQLiteDatabase>()
    every { db.query(MessageTable.TABLE_NAME, any<Array<String>>(), any<String>(), any<Array<String>>(), null, null, null) } returns missing

    assertFalse(FullBackupExporter.isNonExpiringMessage(db, messageCursor(id = 1, latestRevisionId = 2)))
  }

  @Test
  fun `a self reference uses the current message timer`() {
    assertTrue(FullBackupExporter.isNonExpiringMessage(mockk(), messageCursor(id = 1, latestRevisionId = 1)))
    assertFalse(FullBackupExporter.isNonExpiringMessage(mockk(), messageCursor(id = 1, expiresIn = 60_000L, expireStarted = 1, latestRevisionId = 1)))
  }

  @Test
  fun `started device-only disappearing messages are excluded from backup and transfer`() {
    val row = messageCursor(id = 1, localExpiresIn = 300_000L, localExpireStarted = System.currentTimeMillis())

    assertFalse(FullBackupExporter.isNonExpiringMessage(mockk(), row))
  }

  @Test
  fun `unstarted device-only disappearing messages remain exportable`() {
    val row = messageCursor(id = 1, localExpiresIn = 300_000L, localExpireStarted = 0L)

    assertTrue(FullBackupExporter.isNonExpiringMessage(mockk(), row))
  }

  @Test
  fun `an old revision is excluded when the latest revision has started local expiry`() {
    val old = messageCursor(id = 1, latestRevisionId = 2)
    val latest = messageCursor(id = 2, localExpiresIn = 300_000L, localExpireStarted = System.currentTimeMillis())
    val db = mockk<SQLiteDatabase>()
    every { db.query(MessageTable.TABLE_NAME, any<Array<String>>(), any<String>(), any<Array<String>>(), null, null, null) } returns latest

    assertFalse(FullBackupExporter.isNonExpiringMessage(db, old))
  }

  private fun messageCursor(
    id: Long,
    expiresIn: Long = 0,
    expireStarted: Long = 0,
    localExpiresIn: Long = 0,
    localExpireStarted: Long = 0,
    latestRevisionId: Long = 0
  ): Cursor {
    val values = linkedMapOf(
      MessageTable.ID to id,
      MessageTable.EXPIRES_IN to expiresIn,
      MessageTable.EXPIRE_STARTED to expireStarted,
      MessageTable.LOCAL_EXPIRES_IN to localExpiresIn,
      MessageTable.LOCAL_EXPIRE_STARTED to localExpireStarted,
      MessageTable.LATEST_REVISION_ID to latestRevisionId
    )
    return mockk<Cursor>(relaxUnitFun = true) {
      values.entries.forEachIndexed { index, entry ->
        every { getColumnIndex(entry.key) } returns index
        every { getColumnIndexOrThrow(entry.key) } returns index
        every { getLong(index) } returns entry.value
      }
      every { moveToFirst() } returns true
    }
  }

  @Test
  fun `computeTableOrder - empty`() {
    val order = FullBackupExporter.computeTableOrder(mapOf())

    assertEquals(listOf<String>(), order)
  }

  /**
   * A B C
   */
  @Test
  fun `computeTableOrder - no dependencies`() {
    val order = FullBackupExporter.computeTableOrder(
      mapOf(
        "A" to setOf(),
        "B" to setOf(),
        "C" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C"), order)
  }

  /**
   * C
   * |
   * B
   * |
   * A
   */
  @Test
  fun `computeTableOrder - single chain`() {
    val order = FullBackupExporter.computeTableOrder(
      mapOf(
        "C" to setOf("B"),
        "B" to setOf("A")
      )
    )

    assertEquals(listOf("A", "B", "C"), order)
  }

  /**
   *   ┌──F──┐    G   H
   * ┌─B   ┌─E─┐
   * A     C   D
   */
  @Test
  fun `computeTableOrder - complex 1`() {
    val order = FullBackupExporter.computeTableOrder(
      mapOf(
        "F" to setOf("B", "E"),
        "B" to setOf("A"),
        "E" to setOf("C", "D"),
        "G" to setOf(),
        "H" to setOf(),
        "A" to setOf(),
        "C" to setOf(),
        "D" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D", "E", "F", "G", "H"), order)
  }

  /**
   *   ┌────I────┐
   *   │    |    │
   * ┌─C─┐  E  ┌─H─┐
   * │   │  |  │   │
   * A   B  D  F   G
   */
  @Test
  fun `computeTableOrder - complex 2`() {
    val order = FullBackupExporter.computeTableOrder(
      mapOf(
        "I" to setOf("C", "E", "H"),
        "C" to setOf("A", "B"),
        "E" to setOf("D"),
        "H" to setOf("F", "G"),
        "A" to setOf(),
        "B" to setOf(),
        "D" to setOf(),
        "F" to setOf(),
        "G" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D", "E", "F", "G", "H", "I"), order)
  }

  /**
   * ┌─C─┐  E  ┌─H─┐
   * │   │  |  │   │
   * A   B  D  F   G
   */
  @Test
  fun `computeTableOrder - multiple roots`() {
    val order = FullBackupExporter.computeTableOrder(
      mapOf(
        "C" to setOf("A", "B"),
        "E" to setOf("D"),
        "H" to setOf("F", "G"),
        "A" to setOf(),
        "B" to setOf(),
        "D" to setOf(),
        "F" to setOf(),
        "G" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D", "E", "F", "G", "H"), order)
  }

  /**
   * ┌─C─┐  D  ┌─E─┐
   * │   │  |  │   │
   * A   B  A  A   B
   */
  @Test
  fun `computeTableOrder - multiple roots, dupes across graphs`() {
    val order = FullBackupExporter.computeTableOrder(
      mapOf(
        "C" to setOf("A", "B"),
        "D" to setOf("A"),
        "E" to setOf("A", "B"),
        "A" to setOf(),
        "B" to setOf()
      )
    )

    assertEquals(listOf("A", "B", "C", "D", "E"), order)
  }

  @Test
  fun `collie schema metadata table is exported in legacy schema as post-alignment marker`() {
    assertTrue(FullBackupExporter.isTableAllowed(CollieDatabaseMigrations.META_TABLE_NAME))
    assertTrue(FullBackupExporter.isTableAllowed(MessageTable.TABLE_NAME))
    assertFalse(FullBackupExporter.isTableAllowed("sqlite_sequence"))

    JdbcSqliteDatabase.createInMemory().use { source ->
      source.execSQL("CREATE TABLE ${CollieDatabaseMigrations.META_TABLE_NAME} (id INTEGER PRIMARY KEY CHECK (id = 1), schema_version INTEGER NOT NULL)")
      source.execSQL("INSERT INTO ${CollieDatabaseMigrations.META_TABLE_NAME} (id, schema_version) VALUES (1, 2)")
      source.execSQL("CREATE TABLE message (_id INTEGER PRIMARY KEY, body TEXT)")

      val cipher = mockk<SQLiteDatabase>()
      every { cipher.rawQuery(any<String>(), isNull()) } answers {
        source.query(firstArg<String>())
      }
      every { cipher.query(any<String>()) } answers {
        source.query(firstArg<String>())
      }
      every { cipher.query(any<String>(), any<Array<String>>()) } answers {
        source.query(firstArg<String>(), secondArg<Array<String>>())
      }

      val exported = ByteArrayOutputStream()
      val writer = BackupFrameOutputStream(exported, "123456789012345678901234567890")
      val exportedTables = FullBackupExporter.exportSchema(cipher, writer)
      FullBackupExporter.exportTable(CollieDatabaseMigrations.META_TABLE_NAME, cipher, writer, null, null, 0, 1) { false }
      writer.writeEnd()

      assertEquals(listOf(CollieDatabaseMigrations.META_TABLE_NAME, "message"), exportedTables)

      val reader = BackupRecordInputStream(exported.toByteArray().inputStream(), "123456789012345678901234567890")
      val statements = mutableListOf<String>()
      while (true) {
        val frame = reader.readFrame()
        if (frame.end == true) break
        frame.statement?.statement?.let { statements += it }
      }

      assertTrue(statements.any { it.contains("CREATE TABLE message") })
      assertTrue(statements.any { it.contains("CREATE TABLE ${CollieDatabaseMigrations.META_TABLE_NAME}") })
      assertTrue(statements.any { it.contains("INSERT INTO ${CollieDatabaseMigrations.META_TABLE_NAME}") })
    }
  }
}
