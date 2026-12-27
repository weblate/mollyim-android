/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.util

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.TypedValue
import androidx.annotation.StyleRes
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.signal.core.util.logging.Log
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.PassphraseRequiredActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.testutil.EmptyLogger
import org.signal.core.ui.R as CoreUiR

/** Every screen in the manifest must take the colors chosen in Appearance, or say here why it does not. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class ActivityThemeCoverageTest {

  private lateinit var context: Application

  @Before
  fun setUp() {
    Log.initialize(EmptyLogger())
    context = ApplicationProvider.getApplicationContext()
    PlainTextKeyValueStore.init(context.getSharedPreferences("activity-theme-coverage-test", Context.MODE_PRIVATE), 0)
  }

  @Test
  fun `every screen takes the chosen colors or is a listed exception`() {
    val unthemed = appActivities().filterNot(::takesChosenColors).map { it.name }.toSet()

    assertEquals(
      "These screens ignore the colors chosen in Appearance. Extend PassphraseRequiredActivity with Theme.Signal.DayNight.NoActionBar, " +
        "or call a DynamicTheme in onCreate and onResume",
      emptySet<String>(),
      unthemed - EXCEPTIONS.keys
    )
    assertEquals("Remove these exceptions, the screens are gone or take the chosen colors", emptySet<String>(), EXCEPTIONS.keys - unthemed)
  }

  @Test
  fun `no manifest activity uses hardcoded LightRegistrationTheme`() {
    val lightRegistration = appActivities()
      .filter { it.themeResource == R.style.TextSecure_LightRegistrationTheme }
      .map { it.name }

    assertEquals(
      "Use Signal.DayNight.Registration in AndroidManifest.xml so dark mode does not lock a light windowBackground into DecorView",
      emptyList<String>(),
      lightRegistration
    )
  }

  @Test
  fun `a screen that sets no theme gets the chosen palette`() {
    ThemePalettes.setStoredId(context, "teal_vibrant")

    val activity = createActivity(PlainActivity::class.java, R.style.Theme_Signal_DayNight_NoActionBar)

    assertNotNull(activity.defaultTheme)
    assertEquals("teal_vibrant", activity.palette())
  }

  @Test
  fun `a screen that sets its own theme keeps it`() {
    val activity = createActivity(SelfThemedActivity::class.java, R.style.Theme_Signal_DayNight_NoActionBar)

    assertNull(activity.defaultTheme)
  }

  @Test
  fun `a screen with a special window keeps its manifest style`() {
    val activity = createActivity(PlainActivity::class.java, R.style.TextSecure_DarkNoActionBar)

    assertNull(activity.defaultTheme)
  }

  private fun appActivities(): List<ActivityInfo> {
    val activities = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_ACTIVITIES).activities.orEmpty()
      .filter { info -> info.targetActivity == null && APP_PACKAGES.any { info.name.startsWith(it) } }
    assertTrue("Expected the app's manifest, found ${activities.size} activities", activities.size > 50)
    return activities
  }

  private fun takesChosenColors(info: ActivityInfo): Boolean {
    val type = Class.forName(info.name, false, javaClass.classLoader)
    val hierarchy = generateSequence<Class<*>>(type) { it.superclass }.takeWhile { it != PassphraseRequiredActivity::class.java && it != Activity::class.java }
    val ownTheme = hierarchy.any { level -> level.declaredFields.any { DynamicTheme::class.java.isAssignableFrom(it.type) } }
    val defaultTheme = PassphraseRequiredActivity::class.java.isAssignableFrom(type) && DefaultActivityTheme.covers(info.themeResource)
    return ownTheme || defaultTheme
  }

  private fun <T : Activity> createActivity(type: Class<T>, @StyleRes manifestTheme: Int): T {
    val info = ActivityInfo().apply {
      name = type.name
      packageName = context.packageName
      applicationInfo = context.applicationInfo
      theme = manifestTheme
    }
    shadowOf(context.packageManager).addOrUpdateActivity(info)
    assertEquals(manifestTheme, context.packageManager.getActivityInfo(ComponentName(context, type), 0).themeResource)
    return Robolectric.buildActivity(type).create().get()
  }

  private fun Activity.palette(): CharSequence? {
    val value = TypedValue()
    return if (theme.resolveAttribute(CoreUiR.attr.collie_palette, value, true)) value.string else null
  }

  open class PlainActivity : Activity() {
    var defaultTheme: DefaultActivityTheme? = null

    override fun onCreate(savedInstanceState: Bundle?) {
      defaultTheme = DefaultActivityTheme.applyIfUnset(this)
      super.onCreate(savedInstanceState)
    }
  }

  class SelfThemedActivity : PlainActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
      DynamicNoActionBarTheme().onCreate(this)
      super.onCreate(savedInstanceState)
    }
  }

  private companion object {
    val APP_PACKAGES = listOf("org.thoughtcrime.", "org.signal.", "im.molly.", "im.collie.")

    /** Screen to the reason it does not take the chosen colors. */
    val EXCEPTIONS = mapOf(
      "org.thoughtcrime.securesms.DummyActivity" to "Closes at once",
      "org.thoughtcrime.securesms.SystemContactsEntrypointActivity" to "Opens another screen and closes",
      "org.thoughtcrime.securesms.deeplinks.DeepLinkEntryActivity" to "Opens another screen and closes",
      "org.thoughtcrime.securesms.devicetransfer.olddevice.OldDeviceExitActivity" to "Closes at once",
      "org.thoughtcrime.securesms.webrtc.VoiceCallShare" to "Opens another screen and closes",
      "org.thoughtcrime.securesms.PassphraseCreateActivity" to "First start, before any colors can be chosen",
      "org.thoughtcrime.securesms.messagerequests.CalleeMustAcceptMessageRequestActivity" to "Always dark, like the call screen",
      "org.thoughtcrime.securesms.stickers.search.StickerSearchActivity" to "Always dark, like the media editor",
      "org.thoughtcrime.securesms.DeviceProvisioningActivity" to "Only a small dialog",
      "org.thoughtcrime.securesms.contacts.TurnOffContactJoinedNotificationsActivity" to "Only a small dialog",
      "im.molly.unifiedpush.UnifiedPushDefaultDistributorLinkActivity" to "Opens the system's app picker",
      "im.molly.unifiedpush.UnifiedPushRecoveryDistributorLinkActivity" to "Opens the system's app picker, or a small dialog"
    )
  }
}
