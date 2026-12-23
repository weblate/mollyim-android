/*
 * Copyright 2026 Molly Instant Messenger
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.keyvalue

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.storage.keyvalue.KeyValueDataSet
import org.signal.storage.keyvalue.KeyValueStore
import org.signal.storage.keyvalue.MockKeyValuePersistentStorage
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.BuildConfig
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.testutil.DirectExecutor
import org.thoughtcrime.securesms.testutil.MasterSecretRule
import org.thoughtcrime.securesms.util.DynamicTheme
import org.thoughtcrime.securesms.util.SecurePreferenceManager
import org.thoughtcrime.securesms.util.ThemePalettes

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class)
class SettingsValuesAppearanceTest {

  @get:Rule
  val masterSecret = MasterSecretRule()

  private val context: Application
    get() = ApplicationProvider.getApplicationContext()

  @Before
  fun setUp() {
    PlainTextKeyValueStore.init(SecurePreferenceManager.getSecurePreferences(context), BuildConfig.VERSION_CODE)
    clearLegacyBootstrapValues()
  }

  @After
  fun tearDown() {
    clearLegacyBootstrapValues()
  }

  @Test
  fun `pre-integration installation migrates theme and system emoji from secure preferences`() {
    legacyPreferences().edit()
      .putString(PlainTextKeyValueStore.THEME, "dark")
      .putBoolean(PlainTextKeyValueStore.SYSTEM_EMOJI_PREFERRED, true)
      .commit()

    // Pre-integration main has no SCREEN_SECURITY_ENABLED migration marker.
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())

    SettingsValues(store, context)

    assertTrue(store.containsKey(SettingsValues.SCREEN_SECURITY_ENABLED))
    assertEquals("dark", store.getString(SettingsValues.THEME, null))
    assertTrue(store.getBoolean(SettingsValues.PREFER_SYSTEM_EMOJI, false))
  }

  @Test
  fun `general migration preserves existing database appearance values`() {
    legacyPreferences().edit()
      .putString(PlainTextKeyValueStore.THEME, "dark")
      .putBoolean(PlainTextKeyValueStore.SYSTEM_EMOJI_PREFERRED, true)
      .commit()

    val dataSet = KeyValueDataSet()
    dataSet.putString(SettingsValues.THEME, "light")
    dataSet.putBoolean(SettingsValues.PREFER_SYSTEM_EMOJI, false)
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(dataSet), DirectExecutor())

    SettingsValues(store, context)

    assertEquals("light", store.getString(SettingsValues.THEME, null))
    assertFalse(store.getBoolean(SettingsValues.PREFER_SYSTEM_EMOJI, true))
  }

  @Test
  fun `fresh installation migrates defaults and synchronizes them on first launch`() {
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())
    val values = SettingsValues(store, context)
    val expectedTheme = if (DynamicTheme.systemThemeAvailable()) "system" else "light"

    assertEquals(expectedTheme, store.getString(SettingsValues.THEME, null))
    assertFalse(store.getBoolean(SettingsValues.PREFER_SYSTEM_EMOJI, true))

    values.onFirstEverAppLaunch()

    assertEquals(expectedTheme, PlainTextKeyValueStore.theme)
    assertFalse(PlainTextKeyValueStore.isSystemEmojiPreferred)
  }

  @Test
  fun `direct post-restore synchronization updates theme without changing dynamic colors`() {
    legacyPreferences().edit()
      .putString(PlainTextKeyValueStore.THEME, "light")
      .putBoolean(PlainTextKeyValueStore.DYNAMIC_COLORS_ENABLED, true)
      .commit()

    val dataSet = KeyValueDataSet()
    dataSet.putString(SettingsValues.THEME, "dark")
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(dataSet), DirectExecutor())
    val values = SettingsValues(store, context)

    values.onPostBackupRestore()

    assertEquals("dark", PlainTextKeyValueStore.theme)
    assertTrue(PlainTextKeyValueStore.isDynamicColorsEnabled)
    assertEquals("dark", store.getString(SettingsValues.THEME, null))
  }

  @Test
  fun `appearance update persists both values before notifying once`() {
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())
    val values = SettingsValues(store, context)
    val events = mutableListOf<String>()

    values.onConfigurationSettingChanged.observeForever { key ->
      events += key
      assertEquals("dark", PlainTextKeyValueStore.theme)
      assertTrue(values.isDynamicColorsEnabled)
    }

    values.setAppearance(SettingsValues.Theme.DARK, true)
    shadowOf(Looper.getMainLooper()).idle()

    assertEquals(listOf(SettingsValues.THEME), events)
    assertEquals("dark", store.getString(SettingsValues.THEME, null))
    assertTrue(values.isDynamicColorsEnabled)
  }

  @Test
  fun `palette choices leave V1 preferences unchanged and notify once each`() {
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())
    val values = SettingsValues(store, context)
    val events = mutableListOf<String>()
    values.onConfigurationSettingChanged.observeForever { events += it }

    val backupBefore = PlainTextKeyValueStore.getBooleanValuesToBackup()
    values.setColorPalette(PILOT)
    shadowOf(Looper.getMainLooper()).idle()
    assertEquals(PILOT, ThemePalettes.storedId(context))
    assertFalse(values.isDynamicColorsEnabled)
    assertEquals(PILOT, values.colorPalette)

    values.setColorPalette(ThemePalettes.SYSTEM)
    shadowOf(Looper.getMainLooper()).idle()
    assertEquals(ThemePalettes.SYSTEM, ThemePalettes.storedId(context))
    assertTrue(values.isDynamicColorsEnabled)
    assertEquals(ThemePalettes.SYSTEM, values.colorPalette)

    values.setColorPalette(PILOT)
    shadowOf(Looper.getMainLooper()).idle()
    values.setColorPalette(ThemePalettes.COLLIE)
    shadowOf(Looper.getMainLooper()).idle()
    assertEquals(ThemePalettes.COLLIE, ThemePalettes.storedId(context))
    assertFalse(values.isDynamicColorsEnabled)
    assertEquals(ThemePalettes.COLLIE, values.colorPalette)

    assertEquals(backupBefore, PlainTextKeyValueStore.getBooleanValuesToBackup())
    assertEquals(List(4) { SettingsValues.THEME }, events)
  }

  @Test
  fun `unknown palettes cannot be selected`() {
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())
    org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
      SettingsValues(store, context).setColorPalette("not_a_palette")
    }
  }

  @Test
  @Config(sdk = [27])
  fun `custom color falls back to Collie on unsupported Android without discarding the seed`() {
    ThemePalettes.setStoredId(context, "custom:6750a4")

    assertEquals(ThemePalettes.COLLIE, ThemePalettes.selectedId(context))
    assertEquals("custom:6750a4", ThemePalettes.storedId(context))
    assertFalse(ThemePalettes.isSelectable("custom:6750a4"))
  }

  @Test
  @Config(sdk = [35])
  fun `supported Android round trips a custom seed and rejects malformed selections`() {
    mockkObject(CollieFlags)
    every { CollieFlags.customAppearanceColor } returns true
    try {
      val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())
      val values = SettingsValues(store, context)

      values.setColorPalette("custom:6750a4")
      assertFalse(values.isDynamicColorsEnabled)
      assertEquals("custom:6750a4", values.colorPalette)
      org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
        values.setColorPalette("custom:6750a")
      }
      assertEquals("custom:6750a4", values.colorPalette)
    } finally {
      unmockkObject(CollieFlags)
    }
  }

  @Test
  @Config(sdk = [35])
  fun `custom seed falls back to Collie when customAppearanceColor is false`() {
    mockkObject(CollieFlags)
    every { CollieFlags.customAppearanceColor } returns false
    try {
      ThemePalettes.setStoredId(context, "custom:6750a4")

      assertFalse(CollieFlags.customAppearanceColor)
      assertFalse(ThemePalettes.isSelectable("custom:6750a4"))
      assertEquals(ThemePalettes.COLLIE, ThemePalettes.selectedId(context))
    } finally {
      unmockkObject(CollieFlags)
    }
  }

  @Test
  fun `brightness changes and legacy dynamic writers keep the stored palette`() {
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())
    val values = SettingsValues(store, context)
    values.setColorPalette(PILOT)

    values.theme = SettingsValues.Theme.DARK
    values.setAppearance(SettingsValues.Theme.LIGHT, false)
    values.isDynamicColorsEnabled = false
    assertEquals(PILOT, ThemePalettes.storedId(context))
    assertEquals("light", PlainTextKeyValueStore.theme)

    // Beta's Dynamic Colors control selects System without changing the legacy preference.
    values.isDynamicColorsEnabled = true
    assertEquals(ThemePalettes.SYSTEM, ThemePalettes.storedId(context))
    assertFalse(PlainTextKeyValueStore.isDynamicColorsEnabled)
    assertTrue(values.isDynamicColorsEnabled)
  }

  @Test
  fun `post-restore theme synchronization keeps an unknown device-local palette ID`() {
    legacyPreferences().edit()
      .putString(PlainTextKeyValueStore.THEME, "light")
      .putBoolean(PlainTextKeyValueStore.DYNAMIC_COLORS_ENABLED, false)
      .commit()
    ThemePalettes.setStoredId(context, "from_a_newer_version")

    val dataSet = KeyValueDataSet()
    dataSet.putString(SettingsValues.THEME, "dark")
    val values = SettingsValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(dataSet), DirectExecutor()), context)

    values.onPostBackupRestore()

    assertEquals("dark", PlainTextKeyValueStore.theme)
    assertEquals("from_a_newer_version", ThemePalettes.storedId(context))
    assertEquals(ThemePalettes.COLLIE, values.colorPalette)
  }

  @Test
  fun `palette choices are available in Stable and TrailBlazer Beta`() {
    val store = KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor())
    val values = SettingsValues(store, context)
    ThemePalettes.setStoredId(context, PILOT)

    assertEquals(PILOT, values.colorPalette)
    values.setColorPalette(ThemePalettes.SYSTEM)
    assertTrue(values.isDynamicColorsEnabled)
    assertEquals(ThemePalettes.SYSTEM, ThemePalettes.storedId(context))
  }

  @Test
  fun `upgraded Stable preserves Dynamic Colors on and off until a local choice is made`() {
    val values = SettingsValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor()), context)

    PlainTextKeyValueStore.isDynamicColorsEnabled = true
    assertEquals(ThemePalettes.SYSTEM, values.colorPalette)
    assertTrue(values.isDynamicColorsEnabled)

    values.setAppearance(SettingsValues.Theme.SYSTEM, false)
    assertEquals(ThemePalettes.COLLIE, values.colorPalette)
    assertFalse(values.isDynamicColorsEnabled)

    ThemePalettes.setStoredId(context, null)
    PlainTextKeyValueStore.isDynamicColorsEnabled = false
    assertEquals(ThemePalettes.COLLIE, values.colorPalette)
    assertFalse(values.isDynamicColorsEnabled)

    values.setAppearance(SettingsValues.Theme.SYSTEM, true)
    assertEquals(ThemePalettes.SYSTEM, values.colorPalette)
    assertTrue(values.isDynamicColorsEnabled)
  }

  @Test
  fun `switching straight from one built-in palette to another keeps System off`() {
    val values = SettingsValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor()), context)
    val events = mutableListOf<String>()
    values.onConfigurationSettingChanged.observeForever { events += it }

    for (palette in listOf("blue_tonal_spot", "teal_vibrant", "plum_expressive", "slate_neutral")) {
      values.setColorPalette(palette)
      shadowOf(Looper.getMainLooper()).idle()
      assertEquals(palette, ThemePalettes.storedId(context))
      assertEquals(palette, values.colorPalette)
      assertFalse(PlainTextKeyValueStore.isDynamicColorsEnabled)
    }
    assertEquals(List(4) { SettingsValues.THEME }, events)
  }

  @Test
  fun `pure black is independent of the theme mode and palette and notifies once per change`() {
    val values = SettingsValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(KeyValueDataSet()), DirectExecutor()), context)
    val events = mutableListOf<String>()
    values.onConfigurationSettingChanged.observeForever { events += it }
    assertFalse(values.isPureBlackEnabled)

    values.isPureBlackEnabled = true
    values.isPureBlackEnabled = true
    shadowOf(Looper.getMainLooper()).idle()
    assertTrue(ThemePalettes.isPureBlackEnabled(context))
    assertEquals(listOf(SettingsValues.THEME), events)

    values.setColorPalette("plum_expressive")
    values.setColorPalette(ThemePalettes.SYSTEM)
    values.setColorPalette(ThemePalettes.COLLIE)
    values.setAppearance(SettingsValues.Theme.LIGHT, false)
    values.theme = SettingsValues.Theme.DARK
    assertTrue(values.isPureBlackEnabled)

    values.isPureBlackEnabled = false
    assertFalse(ThemePalettes.isPureBlackEnabled(context))
    assertEquals("dark", PlainTextKeyValueStore.theme)
  }

  @Test
  fun `post-restore theme synchronization keeps device-local Pure black`() {
    ThemePalettes.setPureBlack(context, true)
    legacyPreferences().edit()
      .putString(PlainTextKeyValueStore.THEME, "light")
      .commit()

    val dataSet = KeyValueDataSet()
    dataSet.putString(SettingsValues.THEME, "dark")
    val values = SettingsValues(KeyValueStore(MockKeyValuePersistentStorage.withDataSet(dataSet), DirectExecutor()), context)

    values.onPostBackupRestore()

    assertEquals("dark", PlainTextKeyValueStore.theme)
    assertTrue(values.isPureBlackEnabled)
  }

  private fun legacyPreferences() = SecurePreferenceManager.getSecurePreferences(context)

  private fun clearLegacyBootstrapValues() {
    ThemePalettes.setStoredId(context, null)
    ThemePalettes.setPureBlack(context, false)
    legacyPreferences().edit()
      .remove(PlainTextKeyValueStore.THEME)
      .remove(PlainTextKeyValueStore.DYNAMIC_COLORS_ENABLED)
      .remove(PlainTextKeyValueStore.SYSTEM_EMOJI_PREFERRED)
      .commit()
  }

  companion object {
    private const val PILOT = "teal_vibrant"
  }
}
