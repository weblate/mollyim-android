package org.thoughtcrime.securesms.database.helpers.migration

import android.app.Application
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import io.mockk.every
import io.mockk.mockk
import java.lang.reflect.InvocationTargetException
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class MigrationPreferencesFallbackTest {
  @Test
  fun `pre-key-value migrations read injected preferences`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val preferences = mockk<SharedPreferences>()
    val preferenceRead = IllegalStateException("injected ACI preference read")
    every { preferences.getString("pref_local_uuid", null) } throws preferenceRead
    every { preferences.getString("pref_local_number", null) } returns "+15551234567"
    val dependencies = object : MigrationDependencies {
      override fun preferences(context: Application): SharedPreferences = preferences
      override fun keyValueExists(context: Application) = false
      override fun keyValueDatabase(context: Application): net.zetetic.database.sqlcipher.SQLiteDatabase = error("Unexpected key-value access")
    }
    val migrations = listOf(V149_LegacyMigrations, V185_MessageRecipientsAndEditMessageMigration, V188_FixMessageRecipientsAndEditMessageMigration, V190_UpdatePendingSelfDataMigration)
    migrations.forEach { migration ->
      val aci = migration.javaClass.getDeclaredMethod("getLocalAci", Application::class.java, MigrationDependencies::class.java).apply { isAccessible = true }
      val failure = assertThrows(InvocationTargetException::class.java) { aci.invoke(migration, context, dependencies) }
      assertSame(preferenceRead, failure.cause)
      if (migration !is V149_LegacyMigrations) {
        val number = migration.javaClass.getDeclaredMethod("getLocalE164", Application::class.java, MigrationDependencies::class.java).apply { isAccessible = true }
        assertEquals("+15551234567", number.invoke(migration, context, dependencies))
      }
    }
  }

  @Test
  fun `storage migrations refuse to run without explicit storage`() {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val db = mockk<org.thoughtcrime.securesms.database.SQLiteDatabase>(relaxed = true)
    listOf<StorageMigration>(V149_LegacyMigrations, V185_MessageRecipientsAndEditMessageMigration, V188_FixMessageRecipientsAndEditMessageMigration, V190_UpdatePendingSelfDataMigration, V210_FixPniPossibleColumns, V298_DoNotBackupReleaseNotes).forEach { migration ->
      assertThrows(IllegalStateException::class.java) { migration.migrate(context, db, 0, 1) }
    }
  }
}
