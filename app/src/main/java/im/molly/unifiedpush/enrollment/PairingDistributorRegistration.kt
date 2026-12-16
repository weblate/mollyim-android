package im.molly.unifiedpush.enrollment

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Bundle
import im.molly.unifiedpush.UnifiedPushDistributor
import org.unifiedpush.android.connector.UnifiedPush

/** The connector stores one selected distributor but generates a separate token for each instance. */
internal object PairingDistributorRegistration {
  fun register(context: Context, binding: PairingRegistrationGate.Binding) {
    UnifiedPush.registerApp(
      BroadcastContext(context, binding.distributorId),
      binding.instance,
      "CollieSocket pairing ${binding.hostLabel}",
      binding.vapidPublicKey,
    )
  }

  fun discard(context: Context, binding: PairingRegistrationGate.Binding) {
    val selected = UnifiedPush.getSavedDistributor(context)
    if (selected == binding.previousDistributorId || selected == binding.distributorId) {
      val snapshot = UnifiedPushDistributor.savedDistributorSnapshotWithAck(context)
      unregister(context, binding.distributorId, binding.instance)
      if (snapshot?.packageName == binding.previousDistributorId &&
        UnifiedPushDistributor.savedDistributorSnapshot(context) == null) {
        if (snapshot.ack) {
          publishSelectedDistributor(context, binding.previousDistributorId)
        } else {
          UnifiedPush.saveDistributor(context, binding.previousDistributorId)
        }
      }
    }
  }

  /** Both the endpoint callback and an authenticated pairing confirmation have been accepted. */
  fun promote(context: Context, binding: PairingRegistrationGate.Binding): Boolean {
    if (binding.previousDistributorId == binding.distributorId) return true
    if (!publishSelectedDistributor(context, binding.distributorId)) return false
    unregister(context, binding.previousDistributorId, binding.previousInstance)
    return true
  }

  /** Repeats only the connector half of a committed, consented promotion after process death. */
  internal fun recoverPromotionSelection(
    context: Context,
    previousDistributorId: String,
    distributorId: String,
    previousInstance: String,
  ): Boolean {
    val saved = UnifiedPush.getSavedDistributor(context)
    val acknowledged = UnifiedPush.getAckDistributor(context)
    if (saved != distributorId || acknowledged != distributorId) {
      if (saved != previousDistributorId || acknowledged != previousDistributorId) return false
      if (!publishSelectedDistributor(context, distributorId)) return false
    }
    if (previousDistributorId != distributorId) unregister(context, previousDistributorId, previousInstance)
    return true
  }

  // Connector 3.3.6's saveDistributor clears acknowledgment and cascades-deletes tokens bound to
  // the previous distributor. Publish the promoted owner as acknowledged and rebind existing tokens
  // in one atomic SQLite transaction before unregistering the old route, falling back to legacy
  // preferences only if the connector database has not been created yet.
  private fun publishSelectedDistributor(context: Context, distributorId: String): Boolean {
    val dbFile = context.getDatabasePath(CONNECTOR_DB)
    if (dbFile.exists()) {
      val updated = try {
        SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
          db.setForeignKeyConstraintsEnabled(true)
          db.beginTransaction()
          try {
            val values = ContentValues().apply {
              putNull(FIELD_FALLBACK_FROM)
              put(FIELD_ACK, 1)
              put(FIELD_DATE_INSERTION, System.currentTimeMillis())
            }
            val updatedRows = db.update(TABLE_DISTRIBUTORS, values, "$FIELD_DISTRIBUTOR = ?", arrayOf(distributorId))
            if (updatedRows == 0) {
              values.put(FIELD_DISTRIBUTOR, distributorId)
              db.insertOrThrow(TABLE_DISTRIBUTORS, null, values)
            }
            db.update(
              TABLE_TOKENS,
              ContentValues().apply { put(FIELD_DISTRIBUTOR, distributorId) },
              "$FIELD_DISTRIBUTOR != ?",
              arrayOf(distributorId),
            )
            db.delete(TABLE_DISTRIBUTORS, "$FIELD_DISTRIBUTOR != ?", arrayOf(distributorId))
            db.setTransactionSuccessful()
            true
          } finally {
            db.endTransaction()
          }
        }
      } catch (_: SQLiteException) {
        false
      }
      if (!updated) return false
      context.getSharedPreferences(CONNECTOR_PREFERENCES, Context.MODE_PRIVATE).edit()
        .remove(CONNECTOR_DISTRIBUTOR)
        .remove(CONNECTOR_DISTRIBUTOR_ACK)
        .commit()
      return true
    }
    return context.getSharedPreferences(CONNECTOR_PREFERENCES, Context.MODE_PRIVATE).edit()
      .putString(CONNECTOR_DISTRIBUTOR, distributorId)
      .putBoolean(CONNECTOR_DISTRIBUTOR_ACK, true)
      .commit()
  }

  private fun unregister(context: Context, distributor: String, instance: String) {
    runCatching { UnifiedPush.unregisterApp(BroadcastContext(context, distributor), instance) }
  }

  /** Keep the connector's tokens, encryption keys, and broadcast options. Route only its distributor intents. */
  class BroadcastContext(context: Context, var distributor: String? = null) :
    ContextWrapper(if (context is BroadcastContext) context.baseContext else context) {
    private val routesRegistration = distributor != null
    var acknowledge = true
    var unregisteredDistributor: String? = null
    var unregisteredDistributorAck: Boolean = false

    override fun sendBroadcast(intent: Intent) {
      if (acknowledge || intent.action != ACK_ACTION) super.sendBroadcast(route(intent))
    }

    override fun sendBroadcast(intent: Intent, receiverPermission: String?, options: Bundle?) =
      super.sendBroadcast(route(intent), receiverPermission, options)

    private fun route(intent: Intent): Intent {
      val target = distributor ?: return intent
      return when (intent.action) {
        "org.unifiedpush.android.distributor.REGISTER", "org.unifiedpush.android.distributor.UNREGISTER" ->
          if (routesRegistration) Intent(intent).setPackage(target) else intent
        ACK_ACTION -> Intent(intent).setPackage(target)
        else -> intent
      }
    }
  }

  private const val ACK_ACTION = "org.unifiedpush.android.distributor.MESSAGE_ACK"
  private const val CONNECTOR_DB = "unifiedpush-connector"
  private const val TABLE_DISTRIBUTORS = "distributors"
  private const val TABLE_TOKENS = "tokens"
  private const val FIELD_DISTRIBUTOR = "distributor"
  private const val FIELD_FALLBACK_FROM = "fallback_from"
  private const val FIELD_ACK = "ack"
  private const val FIELD_DATE_INSERTION = "date_insertion"
  private const val CONNECTOR_PREFERENCES = "unifiedpush.connector"
  private const val CONNECTOR_DISTRIBUTOR = "unifiedpush.distributor"
  private const val CONNECTOR_DISTRIBUTOR_ACK = "unifiedpush.distributor_ack"
}
