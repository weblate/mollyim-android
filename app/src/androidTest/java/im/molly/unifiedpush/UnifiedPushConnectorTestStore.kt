package im.molly.unifiedpush

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PublicKeySet
import org.unifiedpush.android.connector.keys.DefaultKeyManager

/** Seeds connector 3.3.6's SQLite store directly for instrumentation tests that inject broadcasts. */
internal object UnifiedPushConnectorTestStore {
  private const val DB_NAME = "unifiedpush-connector"

  data class SavedDistributor(val packageName: String, val ack: Boolean)

  fun registerSyntheticInstance(
    context: Context,
    instance: String,
    token: String,
    distributor: String = InstrumentationRegistry.getInstrumentation().context.packageName,
  ): PublicKeySet {
    check(distributor in UnifiedPush.getDistributors(context)) {
      "Synthetic distributor $distributor must be discoverable via UnifiedPush.getDistributors"
    }
    // Force SQLiteOpenHelper to create the connector 3.3.6 schema before inserting rows or generating keys.
    val keys = DefaultKeyManager(context)
    keys.exists(instance)
    SQLiteDatabase.openDatabase(context.getDatabasePath(DB_NAME).path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
      db.setForeignKeyConstraintsEnabled(true)
      db.beginTransaction()
      try {
        upsertDistributor(db, distributor, ack = true)
        val regValues = ContentValues().apply {
          put("instance", instance)
          putNull("message")
          putNull("vapid")
        }
        if (db.update("registrations", regValues, "instance = ?", arrayOf(instance)) == 0) {
          db.insertOrThrow("registrations", null, regValues)
        }
        db.delete("tokens", "instance = ? AND distributor = ?", arrayOf(instance, distributor))
        val tokenValues = ContentValues().apply {
          put("connectorToken", token)
          put("instance", instance)
          put("distributor", distributor)
        }
        db.insertWithOnConflict("tokens", null, tokenValues, SQLiteDatabase.CONFLICT_REPLACE)
        db.setTransactionSuccessful()
      } finally {
        db.endTransaction()
      }
    }
    keys.generate(instance)
    return checkNotNull(keys.getPublicKeySet(instance))
  }

  fun readPrimaryDistributor(context: Context): SavedDistributor? {
    val dbFile = context.getDatabasePath(DB_NAME)
    if (!dbFile.exists()) return null
    return SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
      db.query("distributors", arrayOf("distributor", "ack"), null, null, null, null, "date_insertion DESC", "1").use { c ->
        if (!c.moveToFirst()) null else SavedDistributor(c.getString(0), c.getInt(1) != 0)
      }
    }
  }

  fun setPrimaryDistributor(context: Context, saved: SavedDistributor?) {
    DefaultKeyManager(context).exists("probe")
    val dbFile = context.getDatabasePath(DB_NAME)
    SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
      db.setForeignKeyConstraintsEnabled(true)
      db.beginTransaction()
      try {
        if (saved == null) {
          db.delete("distributors", null, null)
        } else {
          upsertDistributor(db, saved.packageName, saved.ack)
          db.delete("distributors", "distributor != ?", arrayOf(saved.packageName))
        }
        db.setTransactionSuccessful()
      } finally {
        db.endTransaction()
      }
    }
  }

  private fun upsertDistributor(db: SQLiteDatabase, distributor: String, ack: Boolean) {
    val values = ContentValues().apply {
      putNull("fallback_from")
      put("ack", if (ack) 1 else 0)
      put("date_insertion", System.currentTimeMillis())
    }
    if (db.update("distributors", values, "distributor = ?", arrayOf(distributor)) == 0) {
      values.put("distributor", distributor)
      db.insertOrThrow("distributors", null, values)
    }
  }
}
