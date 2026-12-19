package org.thoughtcrime.securesms.account

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.signal.core.util.crypto.AttachmentSecret
import org.signal.core.util.crypto.AttachmentSecretProvider
import org.signal.storage.database.DatabaseSecret
import org.signal.storage.database.DatabaseSecretSealer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.database.SignalDatabase
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class AccountStorageTest {
  @get:Rule
  val temporaryFolder = TemporaryFolder()

  @Test
  fun ownersBindSecretsToTheirOwnPreferencesAndRetry() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val a = context.getSharedPreferences("owner-a", Context.MODE_PRIVATE)
    val b = context.getSharedPreferences("owner-b", Context.MODE_PRIVATE)
    a.edit().clear().commit()
    b.edit().clear().commit()
    class Sealer(val prefix: String) : DatabaseSecretSealer {
      var fail = false
      override fun seal(secret: ByteArray): String {
        check(!fail)
        return prefix + DatabaseSecret.fromBytes(secret).asHex()
      }
      override fun unseal(sealed: String): ByteArray {
        require(sealed.startsWith(prefix))
        return DatabaseSecret.fromHex(sealed.removePrefix(prefix)).asBytes()
      }
    }
    val sealA = Sealer("a:").apply { fail = true }
    val sealB = Sealer("b:")
    val ownerA = OwnedPreferences(a, sealA)
    val ownerB = OwnedPreferences(b, sealB)
    assertThrows(IllegalStateException::class.java) { ownerA.secretLifetime.getOrCreateDatabaseSecret { false } }
    val secretB = ownerB.secretLifetime.getOrCreateDatabaseSecret { false }
    assertFalse(a.contains("pref_database_encrypted_secret"))
    sealA.fail = false
    val secretA = ownerA.secretLifetime.getOrCreateDatabaseSecret { false }
    assertSame(secretA, ownerA.secretLifetime.getOrCreateDatabaseSecret { true })
    assertNotEquals(secretA.asHex(), secretB.asHex())
    assertEquals(secretA.asHex(), OwnedPreferences(a, sealA).secretLifetime.getOrCreateDatabaseSecret { true }.asHex())
    assertEquals(secretB.asHex(), OwnedPreferences(b, sealB).secretLifetime.getOrCreateDatabaseSecret { true }.asHex())
    assertThrows(IllegalArgumentException::class.java) { OwnedPreferences(a, sealB).secretLifetime.getOrCreateDatabaseSecret { true } }
  }

  @Test
  fun attachmentOwnersKeepPreferencesAndSealersSeparate() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val a = context.getSharedPreferences("attachment-owner-a", Context.MODE_PRIVATE)
    val b = context.getSharedPreferences("attachment-owner-b", Context.MODE_PRIVATE)
    a.edit().clear().commit()
    b.edit().clear().commit()
    class Sealer(private val prefix: String) : AttachmentSecretProvider.Sealer {
      override fun seal(secret: ByteArray): String = prefix + String(secret)
      override fun unseal(secret: String): ByteArray {
        require(secret.startsWith(prefix))
        return secret.removePrefix(prefix).toByteArray()
      }
    }
    val databaseSealer = object : DatabaseSecretSealer {
      override fun seal(secret: ByteArray): String = error("unused")
      override fun unseal(sealed: String): ByteArray = error("unused")
    }
    val sealA = Sealer("a:")
    val sealB = Sealer("b:")
    val legacy = AttachmentSecret(null, null, ByteArray(32) { 7 }).serialize()
    a.edit().putString("pref_attachment_unencrypted_secret", legacy).commit()
    val ownerA = OwnedPreferences(a, databaseSealer)
    val ownerB = OwnedPreferences(b, databaseSealer)
    val providerA = ownerA.attachmentProvider(context, { true }, sealA)
    val providerB = ownerB.attachmentProvider(context, { false }, sealB)
    assertEquals(legacy, providerA.orCreateAttachmentSecret.serialize())
    assertFalse(a.contains("pref_attachment_unencrypted_secret"))
    assertTrue(a.getString("pref_attachment_encrypted_secret", "")!!.startsWith("a:"))
    assertNotEquals(legacy, providerB.orCreateAttachmentSecret.serialize())
    assertEquals(legacy, OwnedPreferences(a, databaseSealer).attachmentProvider(context, { true }, sealA).orCreateAttachmentSecret.serialize())
    assertThrows(IllegalArgumentException::class.java) { OwnedPreferences(a, databaseSealer).attachmentProvider(context, { true }, sealB).orCreateAttachmentSecret }
    val empty = context.getSharedPreferences("attachment-owner-empty", Context.MODE_PRIVATE)
    empty.edit().clear().commit()
    assertThrows(IllegalStateException::class.java) { OwnedPreferences(empty, databaseSealer).attachmentProvider(context, { true }, sealA).orCreateAttachmentSecret }
    assertFalse(empty.contains("pref_attachment_encrypted_secret"))
  }

  @Test
  fun genericStoreKeepsOneProviderForConcurrentCallers() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = context.getSharedPreferences("generic-attachment-provider", Context.MODE_PRIVATE)
    val store = PreferenceAttachmentSecretStore(prefs) { false }
    val start = java.util.concurrent.CountDownLatch(1)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
    try {
      val calls = (1..2).map { pool.submit<AttachmentSecretProvider> {
        start.await()
        AttachmentSecretProvider.getInstance(context, store)
      } }
      start.countDown()
      assertSame(calls[0].get(), calls[1].get())
    } finally {
      pool.shutdownNow()
    }
  }

  @Test
  fun concurrentAttachmentCallersCheckPreferenceOwnerBeforeWritingAndCanRetry() {
    val app = ApplicationProvider.getApplicationContext<Context>()
    val prefs = app.getSharedPreferences("attachment-owner-concurrent", Context.MODE_PRIVATE)
    prefs.edit().clear().commit()
    val ownerRoot = temporaryFolder.newFolder()
    val ownerDb = File(ownerRoot, SignalDatabase.DATABASE_NAME)
    assertTrue(ownerDb.createNewFile())
    val databaseSealer = object : DatabaseSecretSealer {
      override fun seal(secret: ByteArray): String = error("unused")
      override fun unseal(sealed: String): ByteArray = error("unused")
    }
    val sealer = object : AttachmentSecretProvider.Sealer {
      override fun seal(secret: ByteArray) = String(secret)
      override fun unseal(secret: String) = secret.toByteArray()
    }
    val owner = OwnedPreferences(prefs, databaseSealer) { ownerDb.exists() }
    val store = object : org.signal.core.util.crypto.AttachmentSecretStore, AttachmentSecretProvider.ProviderOwner {
      override fun getAttachmentSecretProvider(context: Context) = owner.attachmentProvider(context, { SignalDatabase.databaseFileExists(context) }, sealer)
      override fun getAttachmentUnencryptedSecret(context: Context): String? = error("unused")
      override fun getAttachmentEncryptedSecret(context: Context): String? = error("unused")
      override fun setAttachmentEncryptedSecret(context: Context, secret: String) = error("unused")
      override fun setAttachmentUnencryptedSecret(context: Context, secret: String?) = error("unused")
    }
    val contexts = (1..2).map {
      val root = temporaryFolder.newFolder()
      object : ContextWrapper(app) {
        override fun getDatabasePath(name: String): File = File(root, name)
      }
    }
    val start = java.util.concurrent.CountDownLatch(1)
    val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
    try {
      val attempts = contexts.map { context -> pool.submit<Boolean> {
        start.await()
        try { AttachmentSecretProvider.getInstance(context, store).orCreateAttachmentSecret; false }
        catch (_: IllegalStateException) { true }
      } }
      start.countDown()
      assertTrue(attempts.all { it.get() })
      assertFalse(prefs.contains("pref_attachment_encrypted_secret"))
      assertTrue(ownerDb.delete())
      val first = AttachmentSecretProvider.getInstance(contexts[0], store).orCreateAttachmentSecret.serialize()
      assertEquals(first, AttachmentSecretProvider.getInstance(contexts[1], store).orCreateAttachmentSecret.serialize())
      assertTrue(prefs.contains("pref_attachment_encrypted_secret"))
    } finally {
      pool.shutdownNow()
    }
  }

  @Test
  fun attachmentProviderRetriesFailedMigrationWrite() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val prefs = context.getSharedPreferences("attachment-retry", Context.MODE_PRIVATE)
    val legacy = AttachmentSecret(null, null, ByteArray(32) { 8 }).serialize()
    prefs.edit().clear().putString("pref_attachment_unencrypted_secret", legacy).commit()
    var fail = true
    val failingPreferences = object : SharedPreferences by prefs {
      override fun edit(): SharedPreferences.Editor {
        val editor = prefs.edit()
        return object : SharedPreferences.Editor by editor {
          override fun putString(key: String?, value: String?): SharedPreferences.Editor {
            editor.putString(key, value)
            return this
          }
          override fun commit(): Boolean {
            val result = editor.commit()
            if (fail) { fail = false; return false }
            return result
          }
        }
      }
    }
    val store = PreferenceAttachmentSecretStore(failingPreferences) { true }
    val sealer = object : AttachmentSecretProvider.Sealer {
      override fun seal(secret: ByteArray) = String(secret)
      override fun unseal(secret: String) = secret.toByteArray()
    }
    val provider = AttachmentSecretProvider(context, store, sealer)
    assertThrows(IllegalStateException::class.java) { provider.orCreateAttachmentSecret }
    assertEquals(legacy, prefs.getString("pref_attachment_unencrypted_secret", null))
    assertEquals(legacy, provider.orCreateAttachmentSecret.serialize())
    assertFalse(prefs.contains("pref_attachment_unencrypted_secret"))
    assertEquals(legacy, AttachmentSecretProvider(context, PreferenceAttachmentSecretStore(prefs) { true }, sealer).orCreateAttachmentSecret.serialize())
  }

  @Test
  fun protectedDatabaseCheckIncludesOtherDatabaseSecretUsers() {
    val app = ApplicationProvider.getApplicationContext<Context>()
    val root = temporaryFolder.newFolder()
    val context = object : ContextWrapper(app) {
      override fun getDatabasePath(name: String): File = File(root, name)
    }
    assertFalse(AccountStorage.protectedDatabaseExists(context))
    for (name in listOf("signal-jobmanager.db", "signal-local-metrics.db", "signal-logs.db", "signal-megaphone.db")) {
      val database = File(root, name)
      assertTrue(database.createNewFile())
      assertTrue(AccountStorage.protectedDatabaseExists(context))
      assertFalse(AccountStorage.attachmentDatabaseExists(context))
      assertTrue(database.delete())
    }
  }

  @Test
  fun legacyLocationsMatchExistingStorage() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val storage = AccountStorage.legacy(context)
    assertEquals("signal.db", storage.databaseName)
    assertEquals(context.getDatabasePath("signal.db"), storage.databaseFile())
    assertEquals(context.getDir("parts", Context.MODE_PRIVATE), storage.attachmentDirectory())
  }

  @Test
  fun legacyUsesSuppliedContextEvenWhenApplicationContextIsNullOrDifferent() {
    val application = ApplicationProvider.getApplicationContext<Context>()
    for (hasApplicationContext in listOf(false, true)) {
      val root = temporaryFolder.newFolder()
      val database = File(root, SignalDatabase.DATABASE_NAME)
      val parts = File(root, "parts")
      val wrapper = object : ContextWrapper(application) {
        override fun getApplicationContext(): Context? = if (hasApplicationContext) application else null
        override fun getDatabasePath(name: String): File = File(root, name)
        override fun getDir(name: String, mode: Int): File = File(root, name)
      }

      val storage = AccountStorage.legacy(wrapper)
      assertEquals(database, storage.databaseFile())
      assertEquals(parts, storage.attachmentDirectory())
      assertEquals(database, SignalDatabase.getDatabaseFile(wrapper))
      assertFalse(SignalDatabase.databaseFileExists(wrapper))
      assertTrue(database.createNewFile())
      assertTrue(SignalDatabase.databaseFileExists(wrapper))
    }
  }

  @Test
  fun `additional account storage is refused`() {
    assertThrows(IllegalStateException::class.java) { AccountStorage.requireAdditionalAccountStorageAllowed() }
  }
}
