package im.molly.unifiedpush

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.testutil.MockAppDependenciesRule
import org.unifiedpush.android.connector.UnifiedPush

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class UnifiedPushDistributorTest {
  @get:Rule val dependencies = MockAppDependenciesRule()
  private val context: Context get() = ApplicationProvider.getApplicationContext()
  private val connectorPreferences get() = context.getSharedPreferences("unifiedpush.connector", Context.MODE_PRIVATE)

  @Before fun setup() {
    mockkStatic(UnifiedPush::class)
  }

  @After fun cleanup() {
    unmockkStatic(UnifiedPush::class)
  }

  @Test fun `removed saved distributor is inactive without invoking side effecting ack getter`() {
    connectorPreferences.edit().putString("unifiedpush.distributor", "org.example.removed")
      .putBoolean("unifiedpush.distributor_ack", true).commit()
    every { UnifiedPush.getDistributors(AppDependencies.application) } returns emptyList()

    assertFalse(UnifiedPushDistributor.checkIfActiveWithoutChangingDistributor())
    verify(exactly = 0) { UnifiedPush.getAckDistributor(any()) }
  }

  @Test fun `installed acknowledged distributor is active from connector snapshot`() {
    connectorPreferences.edit().putString("unifiedpush.distributor", "org.example.installed")
      .putBoolean("unifiedpush.distributor_ack", true).commit()
    every { UnifiedPush.getDistributors(AppDependencies.application) } returns listOf("org.example.installed")

    assertTrue(UnifiedPushDistributor.checkIfActiveWithoutChangingDistributor())
    verify(exactly = 0) { UnifiedPush.getAckDistributor(any()) }
  }

  @Test fun `installed acknowledged distributor in connector 3 3 6 database is active without invoking ack getter`() {
    seedConnectorDb("org.example.installed", ack = true)
    every { UnifiedPush.getDistributors(AppDependencies.application) } returns listOf("org.example.installed")

    assertEquals("org.example.installed", UnifiedPushDistributor.savedDistributorSnapshot(context))
    assertTrue(UnifiedPushDistributor.checkIfActiveWithoutChangingDistributor())
    verify(exactly = 0) { UnifiedPush.getAckDistributor(any()) }
  }

  @Test fun `unacknowledged distributor in connector 3 3 6 database is inactive without invoking ack getter`() {
    seedConnectorDb("org.example.unacked", ack = false)
    every { UnifiedPush.getDistributors(AppDependencies.application) } returns listOf("org.example.unacked")

    assertEquals("org.example.unacked", UnifiedPushDistributor.savedDistributorSnapshot(context))
    assertFalse(UnifiedPushDistributor.checkIfActiveWithoutChangingDistributor())
    verify(exactly = 0) { UnifiedPush.getAckDistributor(any()) }
  }

  @Test fun `removed distributor in connector 3 3 6 database is inactive without mutating database or invoking ack getter`() {
    seedConnectorDb("org.example.removed", ack = true)
    every { UnifiedPush.getDistributors(AppDependencies.application) } returns emptyList()

    assertFalse(UnifiedPushDistributor.checkIfActiveWithoutChangingDistributor())
    assertEquals("org.example.removed", UnifiedPushDistributor.savedDistributorSnapshot(context))
    verify(exactly = 0) { UnifiedPush.getAckDistributor(any()) }
  }

  private fun seedConnectorDb(distributor: String, ack: Boolean) {
    val dbFile = context.getDatabasePath("unifiedpush-connector")
    dbFile.parentFile?.mkdirs()
    SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
      db.execSQL(
        "CREATE TABLE IF NOT EXISTS distributors (" +
          "distributor TEXT PRIMARY KEY, " +
          "fallback_from TEXT, " +
          "ack INTEGER, " +
          "date_insertion INTEGER" +
          ")",
      )
      db.insertWithOnConflict(
        "distributors",
        null,
        ContentValues().apply {
          put("distributor", distributor)
          putNull("fallback_from")
          put("ack", if (ack) 1 else 0)
          put("date_insertion", System.currentTimeMillis())
        },
        SQLiteDatabase.CONFLICT_REPLACE,
      )
    }
  }
}
