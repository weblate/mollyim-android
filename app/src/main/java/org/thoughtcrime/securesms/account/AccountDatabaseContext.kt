package org.thoughtcrime.securesms.account

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import org.signal.storage.keyvalue.KeyValueDatabase
import org.thoughtcrime.securesms.database.JobDatabase
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.StickerTables
import org.thoughtcrime.securesms.database.helpers.migration.MigrationDependencies
import java.io.File
import java.nio.file.Files

/** Storage view for SignalDatabase and its tables, never registered as the process application. */
internal class AccountDatabaseContext(base: Context, private val data: File) : Application() {
  init {
    attachBaseContext(base)
  }

  override fun getApplicationContext(): Context = this

  override fun getDatabasePath(name: String): File {
    require(name == SignalDatabase.DATABASE_NAME || name == KeyValueDatabase.DATABASE_NAME || name == JobDatabase.DATABASE_NAME)
    return child(name)
  }

  // The legacy job corruption handler deletes by name. Never delegate that to the base app.
  override fun deleteDatabase(name: String): Boolean = error("Catalog databases require explicit recovery")

  override fun getDir(name: String, mode: Int): File {
    require(mode == MODE_PRIVATE && (name == "parts" || name == StickerTables.DIRECTORY))
    return child(name).also { check(it.mkdir() || it.isDirectory) }
  }

  override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
    error("Catalog databases have no legacy preference store")

  private fun child(name: String): File = File(data, name).also {
    check(!Files.isSymbolicLink(it.toPath())) { "Unexpected link in account storage" }
  }
}

/** The key-value helper is already open when the messaging helper starts migrations. */
internal class CatalogMigrationDependencies(private val keyValue: KeyValueDatabase) : MigrationDependencies {
  override fun preferences(context: Application): SharedPreferences = error("No pre-key-value catalog accounts")
  override fun keyValueExists(context: Application) = true
  override fun keyValueDatabase(context: Application) = keyValue.readableDatabase
}
