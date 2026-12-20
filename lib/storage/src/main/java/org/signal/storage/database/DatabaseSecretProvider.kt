/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.storage.database

import android.content.Context
import org.signal.core.util.crypto.KeyStoreHelper
import org.signal.storage.keyvalue.KeyValueDatabase
import android.content.SharedPreferences
import java.io.IOException
import java.security.SecureRandom

/** Persistence for one database secret. Setters must synchronously confirm durable writes or throw.
 * Implementations must keep legacy and sealed values separate. A failed write may change in-memory state.
 */
interface DatabaseSecretStore {
  var legacyUnencryptedSecret: String?
  var encryptedSecret: String?
}

/** Seals and unseals the serialized representation used by a secret store. */
interface DatabaseSecretSealer {
  fun seal(secret: ByteArray): String
  fun unseal(sealed: String): ByteArray
}

/** One secret's persistence, protection and cache lifetime. */
class DatabaseSecretLifetime(
  private val store: DatabaseSecretStore,
  private val existingDatabaseCheck: () -> Boolean,
  private val sealer: DatabaseSecretSealer
) {
  private var pendingLegacyClear = false
  private var pendingEncryptedCommit = false

  @Volatile
  private var instance: DatabaseSecret? = null

  fun getOrCreateDatabaseSecret(): DatabaseSecret = getOrCreateDatabaseSecret(existingDatabaseCheck)

  fun getOrCreateDatabaseSecret(check: () -> Boolean): DatabaseSecret {
    if (instance == null) {
      synchronized(this) {
        if (instance == null) {
          instance = getOrCreate(check)
        }
      }
    }
    return instance!!
  }

  private fun writeEncryptedSecret(value: String) {
    pendingEncryptedCommit = true
    store.encryptedSecret = value
    pendingEncryptedCommit = false
  }

  private fun getOrCreate(check: () -> Boolean): DatabaseSecret {
    val unencryptedSecret = store.legacyUnencryptedSecret
    val encryptedSecret = store.encryptedSecret

    return when {
      unencryptedSecret != null -> {
        try {
          require(unencryptedSecret.isNotEmpty() && unencryptedSecret.length % 2 == 0 && unencryptedSecret.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "Malformed legacy database secret" }
          val secret = DatabaseSecret.fromHex(unencryptedSecret)
          writeEncryptedSecret(sealer.seal(secret.asBytes()))
          pendingLegacyClear = true
          store.legacyUnencryptedSecret = null
          pendingLegacyClear = false
          secret
        } catch (e: IOException) {
          throw AssertionError(e)
        }
      }
      encryptedSecret != null -> {
        val secret = DatabaseSecret.fromBytes(sealer.unseal(encryptedSecret))
        // A failed commit may have published the value in memory without persisting it.
        if (pendingEncryptedCommit) {
          writeEncryptedSecret(encryptedSecret)
        }
        if (pendingLegacyClear) {
          store.legacyUnencryptedSecret = null
          pendingLegacyClear = false
        }
        secret
      }
      check() -> throw IllegalStateException("Database secret is missing for an existing protected database")
      else -> {
        val secret = ByteArray(32)
        SecureRandom().nextBytes(secret)
        val databaseSecret = DatabaseSecret.fromBytes(secret)
        writeEncryptedSecret(sealer.seal(databaseSecret.asBytes()))
        databaseSecret
      }
    }
  }
}

/** The secret records in one owner's preferences. */
class PreferenceDatabaseSecretStore(private val preferences: SharedPreferences) : DatabaseSecretStore {
  override var legacyUnencryptedSecret: String?
    get() = preferences.getString("pref_database_unencrypted_secret", null)
    set(value) { check(preferences.edit().putString("pref_database_unencrypted_secret", value).commit()) { "Failed to persist legacy database secret" } }
  override var encryptedSecret: String?
    get() = preferences.getString("pref_database_encrypted_secret", null)
    set(value) { check(preferences.edit().putString("pref_database_encrypted_secret", value).commit()) { "Failed to persist database secret" } }
}

object KeystoreDatabaseSecretSealer : DatabaseSecretSealer {
  override fun seal(secret: ByteArray): String = KeyStoreHelper.seal(secret).serialize()
  override fun unseal(sealed: String): ByteArray = KeyStoreHelper.unseal(KeyStoreHelper.SealedData.fromString(sealed))
}

/** Compatibility entry point bound by the application before database access. */
object DatabaseSecretProvider {
  /** Optional additional protection retained for callers of the legacy API. */
  @JvmStatic
  @Volatile
  var existingDatabaseCheck: (Context) -> Boolean = { KeyValueDatabase.exists(it) }

  @Volatile
  private var legacyBinding: ((Context) -> DatabaseSecret)? = null

  @JvmStatic
  @Synchronized
  fun bindLegacyOwner(binding: (Context) -> DatabaseSecret) {
    check(legacyBinding == null) { "Legacy database secret owner already bound" }
    legacyBinding = binding
  }

  @JvmStatic
  fun getOrCreateDatabaseSecret(context: Context): DatabaseSecret {
    return checkNotNull(legacyBinding) { "Legacy database secret owner not initialized" }(context)
  }
}
