/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.profiles.edit

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.view.View
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.ui.util.ThemeUtil
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.keyvalue.SettingsValues
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import org.thoughtcrime.securesms.util.DynamicTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@RunWith(AndroidJUnit4::class)
class CreateProfileDarkModeTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 0)

  @get:Rule
  val animations = DisableAnimationsRule()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context get() = harness.context

  private lateinit var previousTheme: SettingsValues.Theme
  private var previousDynamicColors = false
  private var previousLegacyDynamicColors = false
  private var previousScreenSecurity = true
  private var previousBiometricLock = false
  private var previousAutoLock = false
  private var previousLockAtStart = false
  private var previousNightMode = AppCompatDelegate.MODE_NIGHT_UNSPECIFIED

  @Before
  fun setUp() {
    previousTheme = SignalStore.settings.theme
    previousDynamicColors = SignalStore.settings.isDynamicColorsEnabled
    previousLegacyDynamicColors = PlainTextKeyValueStore.isDynamicColorsEnabled
    previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    previousBiometricLock = PlainTextKeyValueStore.biometricScreenLockEnabled
    previousAutoLock = ScreenLockController.autoLock
    previousLockAtStart = ScreenLockController.lockScreenAtStart
    previousNightMode = AppCompatDelegate.getDefaultNightMode()

    // Screenshots are part of the regression evidence; restore security in tearDown.
    SignalStore.settings.isScreenSecurityEnabled = false
    PlainTextKeyValueStore.biometricScreenLockEnabled = false
    ScreenLockController.enableAutoLock(false)
    ScreenLockController.lockScreenAtStart = false

    instrumentation.runOnMainSync {
      SignalStore.settings.setTheme(SettingsValues.Theme.DARK, false)
      PlainTextKeyValueStore.isDynamicColorsEnabled = false
      DynamicTheme.setDefaultDayNightMode(context)
    }
  }

  @After
  fun tearDown() {
    instrumentation.runOnMainSync {
      ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).toList().forEach(Activity::finish)
      SignalStore.settings.setTheme(previousTheme, previousDynamicColors)
      PlainTextKeyValueStore.isDynamicColorsEnabled = previousLegacyDynamicColors
      SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity
      PlainTextKeyValueStore.biometricScreenLockEnabled = previousBiometricLock
      ScreenLockController.enableAutoLock(previousAutoLock)
      ScreenLockController.lockScreenAtStart = previousLockAtStart
      AppCompatDelegate.setDefaultNightMode(previousNightMode)
    }
  }

  @Test
  fun whoCanFindMeByPhoneNumberUsesDarkSurfaceInDarkMode() {
    ActivityScenario.launch<CreateProfileActivity>(CreateProfileActivity.getIntentForUserProfile(context)).use { scenario ->
      var expectedSurface = 0
      var expectedOnSurface = 0

      scenario.onActivity { activity ->
        expectedSurface = ThemeUtil.getThemedColor(activity, com.google.android.material.R.attr.colorSurface)
        expectedOnSurface = ThemeUtil.getThemedColor(activity, com.google.android.material.R.attr.colorOnSurface)
        val container = activity.findViewById<View>(R.id.who_can_find_me_container)
        assertTrue("Expected who_can_find_me_container to be visible", container.visibility == View.VISIBLE)
        container.performClick()
      }

      waitUntil(10_000) {
        var ready = false
        scenario.onActivity { activity ->
          val recycler = activity.findViewById<RecyclerView?>(R.id.recycler)
          val save = activity.findViewById<View?>(R.id.save)
          ready = recycler != null && save != null && recycler.childCount > 0
        }
        ready
      }

      var sampleX = 0
      var sampleY = 0
      val frameCommitted = CountDownLatch(1)
      val callback = Runnable { frameCommitted.countDown() }
      scenario.onActivity { activity ->
        val decor = activity.window.decorView
        if (Build.VERSION.SDK_INT >= 29) {
          decor.viewTreeObserver.registerFrameCommitCallback(callback)
        } else {
          frameCommitted.countDown()
        }
        decor.postInvalidateOnAnimation()
        val recycler = activity.findViewById<RecyclerView>(R.id.recycler)
        val location = IntArray(2)
        recycler.getLocationOnScreen(location)
        val lastChild = recycler.getChildAt(recycler.childCount - 1)
        val lastChildBottom = if (lastChild != null) lastChild.bottom else 0
        val emptyTop = location[1] + lastChildBottom
        val recyclerBottom = location[1] + recycler.height
        sampleX = location[0] + recycler.width / 2
        sampleY = if (recyclerBottom - emptyTop > 16) {
          (emptyTop + recyclerBottom) / 2
        } else {
          location[1] + recycler.height - (recycler.height / 4)
        }
      }
      try {
        frameCommitted.await(5, TimeUnit.SECONDS)
      } finally {
        if (Build.VERSION.SDK_INT >= 29) {
          scenario.onActivity { activity ->
            val observer = activity.window.decorView.viewTreeObserver
            if (observer.isAlive) {
              observer.unregisterFrameCommitCallback(callback)
            }
          }
        }
      }

      try {
        instrumentation.uiAutomation.waitForIdle(300, 5_000)
      } catch (_: TimeoutException) {
        // Proceed with capture if IME or accessibility events keep the window busy.
      }
      val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot()) { "Could not capture screenshot" }
      try {
        saveScreenshot(bitmap, "who_can_find_me_dark")

        val renderedBg = bitmap.getPixel(sampleX.coerceIn(0, bitmap.width - 1), sampleY.coerceIn(0, bitmap.height - 1))
        val bgLuminance = ColorUtils.calculateLuminance(renderedBg)
        val contrast = ColorUtils.calculateContrast(expectedOnSurface, renderedBg)

        assertTrue(
          "Expected dark background matching colorSurface (#${Integer.toHexString(expectedSurface)}), " +
            "but rendered pixel at ($sampleX,$sampleY) was #${Integer.toHexString(renderedBg)} " +
            "(luminance=$bgLuminance, contrast against onSurface #${Integer.toHexString(expectedOnSurface)}=$contrast)",
          bgLuminance < 0.2 && contrast >= 4.5
        )
      } finally {
        bitmap.recycle()
      }
    }
  }

  private fun saveScreenshot(bitmap: Bitmap, name: String) {
    val output = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
      ?.let(::File) ?: File(context.getExternalFilesDir(null), "create-profile-dark-mode")
    assertTrue(output.isDirectory || output.mkdirs())
    File(output, "$name.png").outputStream().use { stream ->
      assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
    }
  }

  private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
      if (condition()) return
      Thread.sleep(100)
    }
    assertTrue("Timed out waiting for condition", condition())
  }
}
