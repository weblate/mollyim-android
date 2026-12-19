package org.thoughtcrime.securesms.database.helpers.migration

import android.app.Application
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import net.zetetic.database.sqlcipher.SQLiteDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.storage.database.KeystoreDatabaseSecretSealer
import org.signal.storage.keyvalue.KeyValueDatabase
import org.thoughtcrime.securesms.account.OwnedPreferences

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class OwnerMigrationDependenciesTest {
  @Test
  fun `migration retains supplied owner and caches its helper`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val other = mockk<Application>()
    val preferences = mockk<SharedPreferences>()
    val otherPreferences = mockk<SharedPreferences>()
    val helper = mockk<KeyValueDatabase>()
    val database = mockk<SQLiteDatabase>()
    every { helper.readableDatabase } returns database
    var factoryCalls = 0
    var selections = 0
    val owner = OwnedPreferences(preferences, KeystoreDatabaseSecretSealer, { suppliedContext ->
      assertSame(context, suppliedContext)
      factoryCalls++
      helper
    })
    val otherOwner = OwnedPreferences(otherPreferences, KeystoreDatabaseSecretSealer)
    val dependencies = OwnerMigrationDependencies { supplied -> selections++; if (supplied === other) owner else otherOwner }

    assertEquals(0, selections)
    dependencies.keyValueExists(context)
    assertEquals(0, selections)
    assertSame(preferences, dependencies.preferences(other))
    assertSame(preferences, dependencies.preferences(context))
    assertSame(database, dependencies.keyValueDatabase(context))
    assertSame(database, dependencies.keyValueDatabase(context))
    assertEquals(1, selections)
    assertEquals(1, factoryCalls)
  }

  @Test
  fun `failed helper creation can be retried without changing owner`() {
    val first = mockk<Application>()
    val second = mockk<Application>()
    val prefs = mockk<SharedPreferences>()
    val helper = mockk<KeyValueDatabase>()
    val database = mockk<SQLiteDatabase>()
    every { helper.readableDatabase } returns database
    var attempts = 0
    val owner = OwnedPreferences(prefs, KeystoreDatabaseSecretSealer, { context ->
      attempts++
      if (attempts == 1) {
        assertSame(first, context)
        throw IllegalStateException("failed to create helper")
      }
      assertSame(second, context)
      helper
    })
    var selections = 0
    val dependencies = OwnerMigrationDependencies { context ->
      assertSame(first, context)
      selections++
      owner
    }
    assertThrows(IllegalStateException::class.java) { dependencies.keyValueDatabase(first) }
    assertSame(database, dependencies.keyValueDatabase(second))
    assertSame(prefs, dependencies.preferences(second))
    assertEquals(1, selections)
    assertEquals(2, attempts)
  }
}
