package org.thoughtcrime.securesms.database.helpers.migration

import android.app.Application
import org.thoughtcrime.securesms.database.SQLiteDatabase

/**
 * A migration that reads account storage (preferences or the key-value database). [SignalDatabaseMigrations.migrate]
 * passes the storage owner explicitly, so the upstream migration list keeps its shape and no migration reaches for
 * process-wide storage.
 */
interface StorageMigration : SignalDatabaseMigration {
  fun migrate(context: Application, db: SQLiteDatabase, oldVersion: Int, newVersion: Int, dependencies: MigrationDependencies)

  override fun migrate(context: Application, db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    throw IllegalStateException("${javaClass.simpleName} reads account storage and must be run with MigrationDependencies")
  }
}
