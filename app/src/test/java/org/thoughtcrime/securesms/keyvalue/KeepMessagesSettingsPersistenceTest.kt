/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.keyvalue

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.signal.core.models.storage.KeepMessagesDuration
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.thoughtcrime.securesms.testutil.DirectExecutor
import org.thoughtcrime.securesms.testutil.EmptyLogger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class KeepMessagesSettingsPersistenceTest {

  private val context: Application = ApplicationProvider.getApplicationContext()

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
  }

  @Test
  fun `custom days survive reopening and retain a safe legacy preset`() {
    val data = KeyValueDataSet().apply {
      putBoolean(SettingsValues.SCREEN_SECURITY_ENABLED, true)
      putInteger(SettingsValues.KEEP_MESSAGES_DURATION, KeepMessagesDuration.THIRTY_DAYS.id)
    }
    val storage = MockKeyValuePersistentStorage.withDataSet(data)
    val store = KeyValueStore(storage, DirectExecutor())
    val settings = SettingsValues(store, context)

    assertEquals(KeepMessagesDuration.THIRTY_DAYS, settings.keepMessagesDuration)
    settings.keepMessagesDuration = KeepMessagesDuration.Custom(14)

    val reopenedStore = KeyValueStore(storage, DirectExecutor())
    val reopened = SettingsValues(reopenedStore, context)
    assertEquals(KeepMessagesDuration.FOREVER.id, reopenedStore.getInteger(SettingsValues.KEEP_MESSAGES_DURATION, -1))
    assertEquals(KeepMessagesDuration.Custom(14), reopened.keepMessagesDuration)
    assertTrue(SettingsValues.KEEP_MESSAGES_DURATION in reopened.keysToIncludeInBackup)
    assertFalse(SettingsValues.KEEP_MESSAGES_CUSTOM_DAYS in reopened.keysToIncludeInBackup)

    reopened.keepMessagesDuration = KeepMessagesDuration.FOREVER
    assertEquals(KeepMessagesDuration.FOREVER, SettingsValues(KeyValueStore(storage, DirectExecutor()), context).keepMessagesDuration)
  }

  @Test
  fun `out of range persisted custom days fall back safely to FOREVER`() {
    for (invalidDays in listOf(0, -1, 106_751_992, Int.MAX_VALUE)) {
      val data = KeyValueDataSet().apply {
        putBoolean(SettingsValues.SCREEN_SECURITY_ENABLED, true)
        putInteger(SettingsValues.KEEP_MESSAGES_DURATION, KeepMessagesDuration.FOREVER.id)
        putInteger(SettingsValues.KEEP_MESSAGES_CUSTOM_DAYS, invalidDays)
      }
      val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(data), DirectExecutor())
      val settings = SettingsValues(store, context)

      assertEquals(KeepMessagesDuration.FOREVER, settings.keepMessagesDuration)
    }
  }
}
