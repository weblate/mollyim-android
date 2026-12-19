package org.thoughtcrime.securesms.database

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.Test

class SqlCipherDeletingErrorHandlerTest {
  @Test
  fun corruptionDeletesFromTheContextThatOpenedTheDatabase() {
    val context = mockk<Context>()
    val database = mockk<SQLiteDatabase>()
    every { context.deleteDatabase("jobs.db") } returns true
    every { database.rawQuery(any<String>(), isNull<Array<String>>()) } throws IllegalStateException("diagnostics unavailable")

    SqlCipherDeletingErrorHandler(context, "jobs.db").onCorruption(database, null)

    verify(exactly = 1) { context.deleteDatabase("jobs.db") }
  }
}
