package org.thoughtcrime.securesms.account

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.storage.keyvalue.KeyValueDataSet
import org.thoughtcrime.securesms.database.DraftTable
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.jobmanager.AccountJobFixture
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AccountCatalogDeviceTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val arguments = InstrumentationRegistry.getArguments()
  private val fixture = arguments.getString("catalogFixture")?.let(UUID::fromString) ?: UUID.randomUUID()
  private val directory = File(context.noBackupFilesDir, "catalog-test-$fixture")
  private val catalog = AccountCatalog.forTesting(context, fixture)

  @Test fun applicationFactoryStillRefusesSecondaryStorage() {
    assertThrows(IllegalStateException::class.java) { AccountCatalog.forApplication(context) }
  }

  @Test fun rejectsRedirectedDatabaseBeforeOpeningIt() {
    val record = catalog.create()
    val data = File(directory, "${record.id}/${record.incarnation}")
    check(data.mkdirs())
    val target = File(directory, "redirected.db")
    val link = File(data, org.signal.storage.keyvalue.KeyValueDatabase.DATABASE_NAME)
    Files.createSymbolicLink(link.toPath(), target.toPath())
    assertThrows(IllegalStateException::class.java) { catalog.open(record) }
    check(!target.exists())
    Files.delete(link.toPath())
    catalog.open(record).drain()
    directory.deleteRecursively()
  }

  @Test fun missingCatalogDoesNotStrandAnExistingOwner() {
    catalog.open(catalog.create()).drain()
    val file = File(directory, "catalog.db")
    check(file.delete())
    assertThrows(IllegalStateException::class.java) { catalog.records() }
    file.createNewFile()
    assertThrows(IllegalStateException::class.java) { catalog.create() }
    SQLiteDatabase.openOrCreateDatabase(file, null).use { it.execSQL("CREATE TABLE unrelated (id INTEGER)") }
    assertThrows(android.database.sqlite.SQLiteException::class.java) { catalog.records() }
    directory.deleteRecursively()
  }

  @Test fun mismatchedRecordCannotOpenAnotherAccountsDatabase() {
    val first = catalog.create()
    val second = catalog.create()
    assertThrows(IllegalStateException::class.java) { catalog.open(first.copy(incarnation = second.incarnation)) }
    SQLiteDatabase.openDatabase(File(directory, "catalog.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
      it.execSQL("UPDATE accounts SET sealed = (SELECT sealed FROM accounts WHERE id = ?) WHERE id = ?", arrayOf(second.id.toString(), first.id.toString()))
    }
    assertThrows(IllegalStateException::class.java) { catalog.open(first) }
    catalog.open(second).drain()
    directory.deleteRecursively()
  }

  @Test fun encryptedAttachmentSurvivesReopenInItsIncarnation() {
    val record = catalog.create()
    val parts = File(directory, "${record.id}/${record.incarnation}/parts")
    val bytes = "account attachment".toByteArray()
    val owner = catalog.open(record)
    try {
      owner.withMessagesForTest { messages ->
        val table = messages.attachmentTable
        val id = table.insertWallpaper(bytes.inputStream())
        val file = File(checkNotNull(table.getDataFilePath(id)))
        assertEquals(parts.canonicalFile, file.canonicalFile.parentFile)
        assertFalse(bytes.contentEquals(file.readBytes()))
      }
    } finally {
      owner.drain()
    }

    val reopened = catalog.open(record)
    try {
      reopened.withMessagesForTest { messages ->
        val table = messages.attachmentTable
        val id = table.getAllWallpapers().single()
        assertArrayEquals(bytes, table.getAttachmentStream(id, 0).use { it.readBytes() })
      }
    } finally {
      reopened.drain()
    }
    directory.deleteRecursively()
  }

  @Test fun attachmentKeyLossCannotCreateAReplacement() {
    val record = catalog.create()
    catalog.open(record).drain()
    SQLiteDatabase.openDatabase(File(directory, "catalog.db").path, null, SQLiteDatabase.OPEN_READWRITE).use {
      it.execSQL("DELETE FROM attachment_keys")
    }
    assertThrows(IllegalStateException::class.java) { catalog.open(record) }
    directory.deleteRecursively()
  }

  @Test fun isolatedValuesSurviveReopen() {
    val legacy = SignalDatabase.instance
    val application = context.applicationContext as Application
    var staleCompletion: (() -> Unit)? = null
    val phase = arguments.getString("catalogPhase")
    if (phase != null) {
      require(arguments.containsKey("catalogFixture") && phase in setOf("interrupt", "interruptMessages", "recover"))
    }
    if (phase == "recover") {
      assertNotEquals(Process.myPid(), File(directory, "interrupted").readText().toInt())
    } else {
      check(catalog.records().isEmpty())
      val first = catalog.create()
      val second = catalog.create()
      val b = catalog.open(second)
      try {
        val a = catalog.open(first)
        try {
          a.writeDataSet(value("first"), emptyList())
          b.writeDataSet(value("second"), emptyList())
          seedMessages(a, first, "first")
          seedMessages(b, second, "second")
          a.withMessagesForTest { it.searchTable.fullyResetTables() }
          assertEquals(listOf(42L), a.search(77, "first"))
          assertEquals(emptyList<Long>(), a.search(77, "second"))
          assertSame(a, catalog.open(first))
          val jobsA = AccountJobFixture(application, a)
          val jobsB = AccountJobFixture(application, b)
          jobsA.enqueue()
          jobsB.enqueue()
          val firstAttempt = jobsA.dispatch("first", 0)
          jobsA.retry(firstAttempt)
          val running = jobsB.dispatch("second", 0)
          staleCompletion = {
            assertThrows(IllegalStateException::class.java) { running.run() }
            assertThrows(IllegalStateException::class.java) { jobsB.finish(running) }
          }
          if (phase == "interrupt") a.withKeyValueForTest { interruptWrite(it.writableDatabase, "key_value") }
          if (phase == "interruptMessages") a.withMessagesForTest { interruptWrite(it.rawWritableDatabase, "message") }
        } finally {
          a.drain()
        }
        assertThrows(IllegalStateException::class.java) { a.getDataSet() }
        assertThrows(IllegalStateException::class.java) { a.messageCount(77) }
        assertThrows(IllegalStateException::class.java) { a.jobs.getJobSpec("same-job") }
        assertEquals(1, b.messageCount(77))
        assertEquals("second", b.getDataSet().getString("shared", null))
      } finally {
        b.drain()
      }
    }
    val reopened = AccountCatalog.forTesting(context, fixture)
    val records = reopened.records()
    assertEquals(2, records.size)
    records.zip(listOf("first", "second")).forEach { (record, expected) ->
      val owner = reopened.open(record)
      try {
        val controller = AccountJobFixture(application, owner)
        if (expected == "second") {
          staleCompletion?.invoke()
        }
        val job = controller.dispatch(expected, if (expected == "first") 1 else 0)
        controller.finish(job)
        controller.assertEmpty()
        assertEquals(1, owner.messageCount(77))
        assertEquals(listOf(42L), owner.search(77, expected))
        assertEquals(expected, owner.drafts(77).single().value)
        assertEquals(expected, owner.getDataSet().getString("shared", null))
      } finally {
        owner.drain()
      }
    }
    assertSame(legacy, SignalDatabase.instance)
    directory.deleteRecursively()
  }

  private fun seedMessages(owner: AccountStorageBroker.Runtime, record: AccountCatalog.Record, body: String) {
    owner.withMessagesForTest { helper ->
      val expected = File(directory, "${record.id}/${record.incarnation}/${SignalDatabase.DATABASE_NAME}")
      assertEquals(expected.canonicalFile, File(checkNotNull(helper.rawWritableDatabase.path)).canonicalFile)
      helper.withTransaction { db ->
        db.execSQL("INSERT INTO recipient (_id) VALUES (99)")
        db.execSQL("INSERT INTO thread (_id, recipient_id) VALUES (77, 99)")
        db.execSQL(
          "INSERT INTO message (_id, date_sent, date_received, thread_id, from_recipient_id, to_recipient_id, type, body) VALUES (42, 1, 1, 77, 99, 99, 1, ?)",
          arrayOf(body)
        )
      }
    }
    owner.replaceDrafts(77, listOf(DraftTable.Draft(DraftTable.Draft.TEXT, body)))
  }

  private fun interruptWrite(database: net.zetetic.database.sqlcipher.SQLiteDatabase, table: String) {
    database.beginTransaction()
    try {
      database.execSQL("DELETE FROM $table")
      File(directory, "interrupted").writeText(Process.myPid().toString())
      Process.killProcess(Process.myPid())
      error("Process survived kill")
    } finally {
      database.endTransaction()
    }
  }

  private fun value(text: String) = KeyValueDataSet().apply { putString("shared", text) }
}
