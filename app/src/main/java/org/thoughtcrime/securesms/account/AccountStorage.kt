package org.thoughtcrime.securesms.account

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.components.KeyboardAwareLinearLayout
import org.thoughtcrime.securesms.crypto.EncryptedPreferences
import org.signal.storage.keyvalue.KeyValueStore
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.signal.storage.keyvalue.KeyValueDatabase
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.signal.storage.database.DatabaseSecretSealer
import org.signal.storage.database.DatabaseSecretLifetime
import org.signal.storage.database.DatabaseSecretProvider
import org.signal.storage.database.KeystoreDatabaseSecretSealer
import org.signal.storage.database.PreferenceDatabaseSecretStore
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.database.JobDatabase
import org.thoughtcrime.securesms.database.LocalMetricsDatabase
import org.thoughtcrime.securesms.database.LogDatabase
import org.thoughtcrime.securesms.database.MegaphoneDatabase
import org.signal.core.util.crypto.AttachmentSecretProvider
import org.signal.core.util.crypto.AttachmentSecretStore
import java.io.File

/** Storage locations for the currently supported, legacy account only.
 *
 * This does not isolate preferences, secrets, or process state. Do not use it to
 * select another account until those dependencies are account-bound as well.
 */
class AccountStorage private constructor(private val context: Context) {
  val databaseName: String = SignalDatabase.DATABASE_NAME

  fun databaseFile(): File = context.getDatabasePath(databaseName)

  fun attachmentDirectory(): File = context.getDir("parts", Context.MODE_PRIVATE)

  companion object {
    fun legacy(context: Context): AccountStorage = AccountStorage(context)

    /**
     * Guard for any future factory of storage owners other than the legacy account. It refuses unless
     * [CollieFlags.multipleAccounts] is on, and refuses even then until every storage dependency in
     * docs/agents/account-secret-lifetime.md uses the broker, so no code path can open a second account's storage early.
     */
    @JvmStatic
    fun requireAdditionalAccountStorageAllowed() {
      check(CollieFlags.multipleAccounts) { "Multiple accounts are not available in this edition" }
      error("Storage for additional accounts requires all storage dependencies to use the ownership broker")
    }

    private var legacyOwner: OwnedPreferences? = null

    @JvmStatic
    @Synchronized
    fun getLegacySecurePreferences(context: Context): SharedPreferences {
      return (legacyOwner ?: createLegacyOwner(context).also { legacyOwner = it }).preferences
    }

    @JvmStatic
    fun getLegacyKeyValueDatabase(context: Application): KeyValueDatabase = getLegacyOwner(context).keyValueDatabase(context)

    @JvmStatic
    fun getLegacyAttachmentSecretProvider(context: Context): AttachmentSecretProvider {
      val owner = getLegacyOwner(context)
      val appContext = context.applicationContext ?: context
      val files = listOf(context, appContext).flatMap { root ->
        listOf(root.getDatabasePath(SignalDatabase.DATABASE_NAME), root.getDatabasePath(KeyValueDatabase.DATABASE_NAME))
      }
      return owner.attachmentProvider(context, { files.any(File::exists) })
    }

    @Synchronized
    internal fun getLegacyOwner(context: Context): OwnedPreferences =
      legacyOwner ?: createLegacyOwner(context).also { legacyOwner = it }

    private fun createLegacyOwner(context: Context): OwnedPreferences {
      val preferences = EncryptedPreferences.create(context, BuildConfig.APPLICATION_ID).apply {
        setEncryptionFilter { key ->
          when (key) {
            PlainTextKeyValueStore.THEME,
            PlainTextKeyValueStore.DYNAMIC_COLORS_ENABLED,
            PlainTextKeyValueStore.LANGUAGE,
            PlainTextKeyValueStore.PASSPHRASE_LOCK_ENABLED,
            PlainTextKeyValueStore.PASSPHRASE_LOCK_NOTIFICATIONS_ENABLED,
            PlainTextKeyValueStore.BIOMETRIC_SCREEN_LOCK_ENABLED,
            PlainTextKeyValueStore.SYSTEM_EMOJI_PREFERRED,
            PlainTextKeyValueStore.DIRECTORY_REFRESH_TIME,
            PlainTextKeyValueStore.REFRESH_FCM_TOKEN_REQUIRED,
            PlainTextKeyValueStore.FIRST_INSTALL_VERSION,
            KeyboardAwareLinearLayout.KEYBOARD_HEIGHT_LANDSCAPE,
            KeyboardAwareLinearLayout.KEYBOARD_HEIGHT_PORTRAIT -> false
            else -> true
          }
        }
      }
      return OwnedPreferences(preferences, KeystoreDatabaseSecretSealer) {
        attachmentDatabaseExists(context) || attachmentDatabaseExists(context.applicationContext ?: context)
      }.also { owner ->
        DatabaseSecretProvider.bindLegacyOwner { caller ->
          owner.secretLifetime.getOrCreateDatabaseSecret {
            protectedDatabaseExists(context) || protectedDatabaseExists(context.applicationContext ?: context) ||
              protectedDatabaseExists(caller) || protectedDatabaseExists(caller.applicationContext ?: caller) ||
              DatabaseSecretProvider.existingDatabaseCheck(caller)
          }
        }
      }
    }
    internal fun attachmentDatabaseExists(context: Context): Boolean =
      SignalDatabase.databaseFileExists(context) || KeyValueDatabase.exists(context)

    internal fun protectedDatabaseExists(context: Context): Boolean =
      attachmentDatabaseExists(context) || listOf(
        JobDatabase.DATABASE_NAME,
        LocalMetricsDatabase.DATABASE_NAME,
        LogDatabase.DATABASE_NAME,
        MegaphoneDatabase.DATABASE_NAME
      ).any { context.getDatabasePath(it).exists() }
  }
}

/** The lifetime always reads the preferences held by this same owner. */
internal class OwnedPreferences(
  val preferences: SharedPreferences,
  sealer: DatabaseSecretSealer,
  private val keyValueFactory: (Application) -> KeyValueDatabase = KeyValueDatabase::getInstance,
  private val ownerDatabaseExists: () -> Boolean = { false }
) {
  val secretLifetime = DatabaseSecretLifetime(PreferenceDatabaseSecretStore(preferences), { error("Context required") }, sealer)

  private var attachment: AttachmentSecretProvider? = null
  private var keyValue: KeyValueDatabase? = null
  private var signalStore: SignalStore? = null

  @Synchronized
  fun signalStore(context: Application): SignalStore =
    signalStore ?: SignalStore(context, KeyValueStore(keyValueDatabase(context))).also { signalStore = it }

  @Synchronized
  fun keyValueDatabase(context: Application): KeyValueDatabase =
    keyValue ?: keyValueFactory(context).also { keyValue = it }
  private val attachmentDatabaseChecks = mutableMapOf<String, () -> Boolean>()
  private val attachmentStore = PreferenceAttachmentSecretStore(preferences) {
    ownerDatabaseExists() || attachmentDatabaseChecks.values.any { it() }
  }

  @Synchronized
  fun attachmentProvider(context: Context, existingDatabase: () -> Boolean, sealer: AttachmentSecretProvider.Sealer = AttachmentSecretProvider.KEYSTORE_SEALER): AttachmentSecretProvider {
    synchronized(attachmentStore) {
      val appContext = context.applicationContext ?: context
      val roots = listOf(context, appContext).flatMap { root ->
        listOf(root.getDatabasePath(SignalDatabase.DATABASE_NAME).absolutePath, root.getDatabasePath(KeyValueDatabase.DATABASE_NAME).absolutePath)
      }.joinToString("|")
      attachmentDatabaseChecks[roots] = existingDatabase
      attachmentStore.getAttachmentEncryptedSecret(context)
      return attachment ?: AttachmentSecretProvider(context, attachmentStore, sealer).also { attachment = it }
    }
  }
}

/** Attachment keys and their database existence check belong to the same preferences owner. */
internal class PreferenceAttachmentSecretStore(private val preferences: SharedPreferences, private val existingDatabase: () -> Boolean) : AttachmentSecretStore {
  private val legacy = "pref_attachment_unencrypted_secret"
  private val encrypted = "pref_attachment_encrypted_secret"

  private fun read(key: String): String? {
    val value = preferences.getString(key, null)
    if (value == null && preferences.getString(legacy, null) == null && preferences.getString(encrypted, null) == null && existingDatabase()) {
      throw IllegalStateException("Attachment secret is missing for an existing protected database")
    }
    return value
  }

  override fun getAttachmentUnencryptedSecret(context: Context): String? = read(legacy)
  override fun getAttachmentEncryptedSecret(context: Context): String? = read(encrypted)
  override fun setAttachmentEncryptedSecret(context: Context, secret: String) {
    check(preferences.edit().putString(encrypted, secret).commit()) { "Failed to persist attachment secret" }
  }
  override fun setAttachmentUnencryptedSecret(context: Context, secret: String?) {
    check(preferences.edit().putString(legacy, secret).commit()) { "Failed to persist legacy attachment secret" }
  }
}
