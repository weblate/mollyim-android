package org.thoughtcrime.securesms.account

import android.database.sqlite.SQLiteDatabase
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.storage.keyvalue.KeyValueDataSet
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

  @Test fun isolatedValuesSurviveReopen() {
    val phase = arguments.getString("catalogPhase")
    if (phase != null) {
      require(arguments.containsKey("catalogFixture") && phase in setOf("interrupt", "recover"))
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
          if (phase == "interrupt") interruptWrite(a)
        } finally {
          a.drain()
        }
        assertThrows(IllegalStateException::class.java) { a.getDataSet() }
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
        assertEquals(expected, owner.getDataSet().getString("shared", null))
      } finally {
        owner.drain()
      }
    }
    directory.deleteRecursively()
  }

  private fun interruptWrite(owner: AccountCatalog.Owner) {
    owner.withKeyValueForTest {
      val database = it.writableDatabase
      database.beginTransaction()
      try {
        database.execSQL("DELETE FROM key_value")
        File(directory, "interrupted").writeText(Process.myPid().toString())
        Process.killProcess(Process.myPid())
        error("Process survived kill")
      } finally {
        database.endTransaction()
      }
    }
  }

  private fun value(text: String) = KeyValueDataSet().apply { putString("shared", text) }
}
