package org.thoughtcrime.securesms.database

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.storage.database.SqlCipherDatabaseHook
import org.signal.storage.database.SqlCipherLibraryLoader
import java.io.File
import net.zetetic.database.sqlcipher.SQLiteDatabase as CipherDatabase

/**
 * Runs against the SQLCipher native library shipped in the APK, never the live message database.
 */
@RunWith(AndroidJUnit4::class)
class DeletedMessageWalDeviceTest {

  @Test
  fun busyTruncateLeavesWalForRetryAndSuccessfulRetryPreservesLiveData() {
    SqlCipherLibraryLoader.load()
    val dbFile = File.createTempFile("wal-test-", ".db", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
    val walFile = File(dbFile.path + "-wal")

    try {
      open(dbFile).use { writer ->
        val db = SQLiteDatabase(writer)
        assertEquals("wal", text(db, "PRAGMA journal_mode"))
        assertEquals("1", text(db, "PRAGMA secure_delete"))
        db.execSQL("CREATE TABLE synthetic_message (id INTEGER PRIMARY KEY, body TEXT)")
        db.execSQL("INSERT INTO synthetic_message VALUES (1, 'discard fixture'), (2, 'keep fixture')")
        assertTrue(CollieDeleteSanitizer.truncateWal(db))

        // Keep both handles open across the deletion and checkpoint; closing the last handle
        // could perform SQLite's independent shutdown checkpoint and mask the result.
        open(dbFile).use { blocker ->
          db.execSQL("DELETE FROM synthetic_message WHERE id = 1")
          assertEquals("keep fixture", text(db, "SELECT body FROM synthetic_message"))
          assertTrue(walFile.length() > 0)

          blocker.beginTransactionNonExclusive()
          try {
            assertFalse(CollieDeleteSanitizer.truncateWal(db))
            assertTrue(walFile.length() > 0)
          } finally {
            blocker.endTransaction()
          }

          assertTrue(CollieDeleteSanitizer.truncateWal(db))
          assertEquals(0L, walFile.length())
        }
      }

      open(dbFile).use { reopened ->
        val db = SQLiteDatabase(reopened)
        assertEquals("1", text(db, "SELECT count(*) FROM synthetic_message"))
        assertEquals("keep fixture", text(db, "SELECT body FROM synthetic_message"))
        assertEquals("ok", text(db, "PRAGMA integrity_check"))
      }
    } finally {
      CipherDatabase.deleteDatabase(dbFile)
    }
  }

  private fun open(file: File): CipherDatabase = CipherDatabase.openDatabase(
    file.path,
    "synthetic-only",
    null,
    CipherDatabase.CREATE_IF_NECESSARY or CipherDatabase.ENABLE_WRITE_AHEAD_LOGGING,
    null,
    SqlCipherDatabaseHook()
  )

  private fun text(db: SQLiteDatabase, query: String): String = db.query(query).use {
    check(it.moveToFirst())
    it.getString(0)
  }
}
