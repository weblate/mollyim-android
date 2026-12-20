package org.signal.storage.database

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import net.zetetic.database.sqlcipher.SQLiteDatabase
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class SqlCipherErrorHandlerTest {
  @Test
  fun `fallback uses helper context and original key and attempts recovery without changing provider`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val bindingField = DatabaseSecretProvider::class.java.getDeclaredField("legacyBinding").apply { isAccessible = true }
    val previousBinding = bindingField.get(null)
    val providerSecret = DatabaseSecret.fromBytes(byteArrayOf(9, 9))
    val key = byteArrayOf(1, 2)
    val secret = DatabaseSecret.fromBytes(key)
    val password = secret.asHex()
    val db = mockk<SQLiteDatabase>()
    var recovered: SQLiteDatabase? = null
    val handler = SqlCipherErrorHandler(context, "account-specific.db", secret) { recovered = it }
    var openedPath: String? = null
    var openedPassword: String? = null
    mockkStatic(SQLiteDatabase::class)
    try {
      bindingField.set(null, { _: android.content.Context -> providerSecret })
      key[0] = 3
      every { db.rawQuery(any(), any<Array<String>>()) } throws SQLiteException("forced diagnostic failure")
      every { db.reopenReadWrite() } returns Unit
      every { SQLiteDatabase.openDatabase(any<String>(), any<String>(), any(), any(), any<SQLiteDatabaseHook>()) } answers {
        openedPath = firstArg()
        openedPassword = secondArg()
        throw SQLiteException("forced fallback failure")
      }
      assertThrows(Error::class.java) { handler.onCorruption(db, null) }
      assertEquals(context.getDatabasePath("account-specific.db").absolutePath, openedPath)
      assertEquals(password, openedPassword)
      assertSame(db, recovered)
      assertSame(providerSecret, DatabaseSecretProvider.getOrCreateDatabaseSecret(context))
      assertEquals("0909", providerSecret.asHex())
    } finally {
      unmockkStatic(SQLiteDatabase::class)
      bindingField.set(null, previousBinding)
    }
  }
}
