/*
 * Copyright 2026 Collie
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms

import android.graphics.Bitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.storage.keyvalue.PlainTextKeyValueStore
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File

/** Looks at the picture Android shows of the app on the recent apps screen. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 33)
class RecentAppsScreenTest {

  @get:Rule
  val harness = SignalActivityRule(othersCount = 4)

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val device = UiDevice.getInstance(instrumentation)
  private var passphraseLock = false
  private var screenSecurity = false

  @Before
  fun setUp() {
    passphraseLock = PlainTextKeyValueStore.passphraseLockEnabled
    screenSecurity = SignalStore.settings.isScreenSecurityEnabled
    SignalStore.settings.isScreenSecurityEnabled = false
  }

  @After
  fun tearDown() {
    PlainTextKeyValueStore.passphraseLockEnabled = passphraseLock
    SignalStore.settings.isScreenSecurityEnabled = screenSecurity
    device.pressHome()
  }

  @Test
  fun recentAppsShowTheAppOnlyWithoutALock() {
    PlainTextKeyValueStore.passphraseLockEnabled = false
    val open = shareOfMostCommonColor("recents-without-lock")
    assertTrue("The picture of the app should be visible without a lock, $open of it is one color", open < BLANK)

    PlainTextKeyValueStore.passphraseLockEnabled = true
    val locked = shareOfMostCommonColor("recents-with-passphrase-lock")
    assertTrue("The app is visible in recent apps although the passphrase lock is on, only $locked of it is one color", locked > BLANK)
  }

  private fun shareOfMostCommonColor(name: String): Float {
    ActivityScenario.launch<MainActivity>(MainActivity.clearTop(harness.context)).use {
      instrumentation.waitForIdleSync()
      Thread.sleep(2_000)
      device.pressHome()
      device.waitForIdle()
      Thread.sleep(1_000)
      device.pressRecentApps()
      Thread.sleep(2_000)
      val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot()).copy(Bitmap.Config.ARGB_8888, false)
      val file = File(checkNotNull(harness.context.getExternalFilesDir(null)), "$name.png")
      file.outputStream().use { screen.compress(Bitmap.CompressFormat.PNG, 100, it) }
      device.pressHome()

      // The middle of the card, away from the launcher's own icon and rounded corners.
      val width = screen.width / 2
      val height = screen.height / 3
      val pixels = IntArray(width * height)
      screen.getPixels(pixels, 0, width, screen.width / 4, screen.height / 4, width, height)
      return pixels.toList().groupingBy { it }.eachCount().values.max().toFloat() / pixels.size
    }
  }

  private companion object {
    const val BLANK = 0.995f
  }
}
