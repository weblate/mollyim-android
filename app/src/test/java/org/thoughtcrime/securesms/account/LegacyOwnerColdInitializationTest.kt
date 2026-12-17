package org.thoughtcrime.securesms.account

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.signal.storage.database.KeystoreDatabaseSecretSealer
import java.io.File
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.signal.storage.database.DatabaseSecretProvider
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.crypto.EncryptedPreferences
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class LegacyOwnerColdInitializationTest {
  @get:Rule
  val temporaryFolder = TemporaryFolder()

  @Test
  fun `attachment preference read does not hold owner registry monitor`() {
    val field = AccountStorage::class.java.getDeclaredField("legacyOwner").apply { isAccessible = true }
    val previous = field.get(null)
    val context = ApplicationProvider.getApplicationContext<Application>()
    val backing = context.getSharedPreferences("owner-monitor-test", Context.MODE_PRIVATE)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val preferences = object : SharedPreferences by backing {
      override fun getString(key: String?, default: String?): String? {
        entered.countDown()
        check(release.await(10, TimeUnit.SECONDS))
        return backing.getString(key, default)
      }
    }
    val executor = Executors.newFixedThreadPool(2)
    try {
      field.set(null, OwnedPreferences(preferences, KeystoreDatabaseSecretSealer))
      val attachment = executor.submit { AccountStorage.getLegacyAttachmentSecretProvider(context) }
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      val lookup = executor.submit<SharedPreferences> { AccountStorage.getLegacySecurePreferences(context) }
      assertSame(preferences, lookup.get(2, TimeUnit.SECONDS))
      release.countDown()
      attachment.get(10, TimeUnit.SECONDS)
    } finally {
      release.countDown()
      executor.shutdownNow()
      check(executor.awaitTermination(10, TimeUnit.SECONDS))
      field.set(null, previous)
    }
  }

  @Test
  fun `production binding rejects missing secret and retries with the same owner`() {
    val owner = AccountStorage::class.java.getDeclaredField("legacyOwner").apply { isAccessible = true }
    val binding = DatabaseSecretProvider::class.java.getDeclaredField("legacyBinding").apply { isAccessible = true }
    val previousOwner = owner.get(null)
    val previousBinding = binding.get(null)
    val previousCheck = DatabaseSecretProvider.existingDatabaseCheck
    val application = ApplicationProvider.getApplicationContext<Application>()
    val root = temporaryFolder.newFolder()
    val backing = application.getSharedPreferences("binding-retry-test", Context.MODE_PRIVATE)
    backing.edit().clear().commit()
    val context = object : ContextWrapper(application) {
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = backing
      override fun getDatabasePath(name: String): File = File(root, name)
    }
    val callerRoot = temporaryFolder.newFolder()
    val caller = object : ContextWrapper(application) {
      override fun getDatabasePath(name: String): File = File(callerRoot, name)
    }
    val database = context.getDatabasePath("signal.db")
    check(database.createNewFile())
    mockkObject(KeystoreDatabaseSecretSealer)
    try {
      owner.set(null, null)
      binding.set(null, null)
      DatabaseSecretProvider.existingDatabaseCheck = { false }
      val preferences = AccountStorage.getLegacySecurePreferences(context) as EncryptedPreferences
      // Avoid Android Keystore in Robolectric while exercising the actual binding and preference store.
      preferences.setEncryptionFilter { false }
      repeat(2) {
        assertThrows(IllegalStateException::class.java) { DatabaseSecretProvider.getOrCreateDatabaseSecret(caller) }
        assertFalse(backing.contains("pref_database_encrypted_secret"))
      }
      assertTrue(database.delete())
      val callerDatabase = caller.getDatabasePath("signal.db")
      assertTrue(callerDatabase.createNewFile())
      assertThrows(IllegalStateException::class.java) { DatabaseSecretProvider.getOrCreateDatabaseSecret(caller) }
      assertFalse(backing.contains("pref_database_encrypted_secret"))
      assertTrue(callerDatabase.delete())
      every { KeystoreDatabaseSecretSealer.seal(any()) } returns "sealed-test-secret"
      val secret = DatabaseSecretProvider.getOrCreateDatabaseSecret(context)
      assertSame(secret, DatabaseSecretProvider.getOrCreateDatabaseSecret(context))
      assertSame(preferences, AccountStorage.getLegacySecurePreferences(context))
      assertEquals("sealed-test-secret", backing.getString("pref_database_encrypted_secret", null))
      preferences.edit().remove("pref_database_encrypted_secret").remove("pref_database_unencrypted_secret").commit()
    } finally {
      unmockkObject(KeystoreDatabaseSecretSealer)
      owner.set(null, previousOwner)
      binding.set(null, previousBinding)
      DatabaseSecretProvider.existingDatabaseCheck = previousCheck
      backing.edit().clear().commit()
    }
  }

  @Test
  fun `cold concurrent callers publish one configured wrapper`() {
    val owner = AccountStorage::class.java.getDeclaredField("legacyOwner").apply { isAccessible = true }
    val previous = owner.get(null)
    val binding = DatabaseSecretProvider::class.java.getDeclaredField("legacyBinding").apply { isAccessible = true }
    val previousBinding = binding.get(null)
    val application = ApplicationProvider.getApplicationContext<Application>()
    val backing = application.getSharedPreferences("cold-owner-test", Context.MODE_PRIVATE)
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val ready = CountDownLatch(8)
    val start = CountDownLatch(1)
    val calls = AtomicInteger()
    val context = object : ContextWrapper(application) {
      override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        assertEquals(BuildConfig.APPLICATION_ID, name)
        assertEquals(Context.MODE_PRIVATE, mode)
        calls.incrementAndGet()
        entered.countDown()
        check(release.await(10, TimeUnit.SECONDS))
        return backing
      }
    }
    val executor = Executors.newFixedThreadPool(8)
    try {
      owner.set(null, null)
      binding.set(null, null)
      val results = (1..8).map {
        executor.submit<SharedPreferences> {
          ready.countDown()
          check(start.await(10, TimeUnit.SECONDS))
          AccountStorage.getLegacySecurePreferences(context)
        }
      }
      assertTrue(ready.await(10, TimeUnit.SECONDS))
      start.countDown()
      assertTrue(entered.await(10, TimeUnit.SECONDS))
      release.countDown()
      val first = results.first().get(10, TimeUnit.SECONDS)
      results.forEach { assertSame(first, it.get(10, TimeUnit.SECONDS)) }
      assertEquals(1, calls.get())
      val filter = EncryptedPreferences::class.java.getDeclaredField("encryptionFilter").apply { isAccessible = true }
        .get(first) as EncryptedPreferences.EncryptPredicate
      assertFalse(filter.test(PlainTextKeyValueStore.THEME))
      assertFalse(filter.test(PlainTextKeyValueStore.DYNAMIC_COLORS_ENABLED))
      assertFalse(filter.test(PlainTextKeyValueStore.DIRECTORY_REFRESH_TIME))
      assertFalse(filter.test(PlainTextKeyValueStore.FIRST_INSTALL_VERSION))
      assertTrue(filter.test("cold-owner-sensitive-key"))
      first.edit().putString(PlainTextKeyValueStore.THEME, "dark")
        .putBoolean(PlainTextKeyValueStore.DYNAMIC_COLORS_ENABLED, true)
        .putLong(PlainTextKeyValueStore.DIRECTORY_REFRESH_TIME, 42L)
        .putInt(PlainTextKeyValueStore.FIRST_INSTALL_VERSION, 1)
      // Do not commit: EncryptedPreferences has a process-wide cache shared with other tests.
    } finally {
      release.countDown()
      executor.shutdownNow()
      check(executor.awaitTermination(10, TimeUnit.SECONDS))
      owner.set(null, previous)
      binding.set(null, previousBinding)
    }
  }
}
