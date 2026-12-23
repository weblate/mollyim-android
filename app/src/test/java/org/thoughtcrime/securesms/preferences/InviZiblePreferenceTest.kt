/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.preferences

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceScreen
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.thoughtcrime.securesms.flags.CollieFlags

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class InviZiblePreferenceTest {
  private val application: Application = ApplicationProvider.getApplicationContext()

  @After
  fun tearDown() {
    unmockkObject(CollieFlags)
  }

  @Test
  fun `shortcut appears only when InviZible is installed and the feature is on`() {
    mockkObject(CollieFlags)
    every { CollieFlags.inviZibleProxy } returns true
    assertEquals(0, settings().preferenceCount)

    installInviZible()
    settings().getPreference(0).performClick()
    assertEquals(InviZiblePreference.PACKAGE, shadowOf(application).nextStartedActivity.component!!.packageName)

    every { CollieFlags.inviZibleProxy } returns false
    assertEquals(0, settings().preferenceCount)
  }

  @Test
  fun `tapping the shortcut after InviZible is uninstalled removes it`() {
    mockkObject(CollieFlags)
    every { CollieFlags.inviZibleProxy } returns true
    installInviZible()
    val settings = settings()

    shadowOf(application.packageManager).removePackage(InviZiblePreference.PACKAGE)
    shadowOf(application).checkActivities(true)
    settings.getPreference(0).performClick()

    assertEquals(0, settings.preferenceCount)
  }

  private fun settings(): PreferenceScreen {
    return PreferenceManager(application).createPreferenceScreen(application).also { InviZiblePreference.addTo(it) }
  }

  private fun installInviZible() {
    val launcher = ComponentName(InviZiblePreference.PACKAGE, "Main")
    val packages = shadowOf(application.packageManager)
    packages.addActivityIfNotPresent(launcher)
    packages.addIntentFilterForActivity(launcher, IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
  }
}
