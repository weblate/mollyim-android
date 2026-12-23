/*
 * Copyright 2026 Signal Messenger, LLC
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms

import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.R as AppCompatR
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.material.textfield.TextInputLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.crypto.DeviceLockedException
import org.thoughtcrime.securesms.crypto.UnrecoverableKeyException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class PassphrasePromptActivityTest {

  @Test
  fun promptContentClearsActionBarWithoutAccumulatingMargin() {
    ActivityScenario.launch(PassphrasePromptActivity::class.java).use { scenario ->
      val originalClearance = assertPromptClearsActionBar(scenario)

      scenario.moveToState(Lifecycle.State.CREATED)
      scenario.moveToState(Lifecycle.State.RESUMED)
      assertEquals("Resuming must not move the form", originalClearance, assertPromptClearsActionBar(scenario))

      scenario.recreate()
      assertEquals("Recreating must not move the form", originalClearance, assertPromptClearsActionBar(scenario))
    }
  }

  @Test
  fun lockedDeviceDenialShowsRetryAfterUnlockMessage() {
    val keyguard = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(KeyguardManager::class.java)
    assumeFalse("With a screen lock, the activity asks for it instead of showing the message", keyguard.isDeviceSecure)

    ActivityScenario.launch(PassphrasePromptActivity::class.java).use { scenario ->
      scenario.onActivity { activity ->
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        activity.showPassphraseFailure(DeviceLockedException())
        val layout = activity.findViewById<TextInputLayout>(R.id.passphrase_layout)
        assertEquals(
          activity.getString(DeviceLockedException.getUserMessage(activity)),
          layout.error.toString()
        )
        assertTrue("The passphrase form should be enabled for retry", layout.isEnabled)
        val passphraseInput = activity.findViewById<View>(R.id.passphrase_input)
        assertTrue(passphraseInput.isEnabled)
        activity.getSystemService(InputMethodManager::class.java)
          .hideSoftInputFromWindow(passphraseInput.windowToken, 0)
        passphraseInput.clearFocus()
      }

      val holdSeconds = InstrumentationRegistry.getArguments()
        .getString("holdPassphraseRetryScreenSeconds")?.toLongOrNull() ?: 0L
      if (holdSeconds > 0) {
        android.util.Log.i("PassphrasePromptActivityTest", "RETRY_UI_SCREEN_READY")
        SystemClock.sleep(holdSeconds * 1_000L)
      }

      scenario.onActivity { activity ->
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
      }
    }
  }

  @Test
  fun unrecoverableKeyShowsInlineRecoveryPanelAndRetryClearsIt() {
    val arguments = InstrumentationRegistry.getArguments()
    val holdSeconds = arguments.getString("holdPassphraseRecoveryScreenSeconds")?.toLongOrNull() ?: 0L
    val captureScreenshots = arguments.getString("capturePassphraseRecoveryScreenshots")?.toBooleanStrictOrNull() ?: false
    val clearFlagSecure = holdSeconds > 0 || captureScreenshots

    ActivityScenario.launch(PassphrasePromptActivity::class.java).use { scenario ->
      try {
        scenario.onActivity { activity ->
          if (clearFlagSecure) {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
          }
          val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)
          passphraseInput.setText("secret-passphrase")

          activity.showPassphraseFailure(UnrecoverableKeyException())

          val recoveryContainer = activity.findViewById<View>(R.id.passphrase_recovery_container)
          val recoveryMessage = activity.findViewById<TextView>(R.id.passphrase_recovery_message)
          val retryButton = activity.findViewById<View>(R.id.passphrase_recovery_retry_button)
          val debugLogButton = activity.findViewById<View>(R.id.passphrase_recovery_debug_log_button)
          val contactSupportButton = activity.findViewById<View>(R.id.passphrase_recovery_contact_support_button)

          assertEquals(View.VISIBLE, recoveryContainer.visibility)
          assertEquals(
            activity.getString(R.string.PassphrasePromptActivity_key_unavailable),
            recoveryMessage.text.toString()
          )
          assertEquals(View.VISIBLE, retryButton.visibility)
          assertEquals(View.VISIBLE, debugLogButton.visibility)
          assertEquals(View.VISIBLE, contactSupportButton.visibility)
          assertTrue(retryButton.isEnabled)
          assertTrue(debugLogButton.isEnabled)
          assertTrue(contactSupportButton.isEnabled)
          assertFalse(passphraseInput.hasFocus())
        }

        if (captureScreenshots) {
          captureEvidenceScreenshot(scenario, "01-unrecoverable-key-recovery-panel.png")
        }

        if (holdSeconds > 0) {
          android.util.Log.i("PassphrasePromptActivityTest", "RECOVERY_UI_SCREEN_READY")
          SystemClock.sleep(holdSeconds * 1_000L)
        }

        scenario.onActivity { activity ->
          val recoveryContainer = activity.findViewById<View>(R.id.passphrase_recovery_container)
          val retryButton = activity.findViewById<View>(R.id.passphrase_recovery_retry_button)
          val passphraseInput = activity.findViewById<EditText>(R.id.passphrase_input)

          retryButton.performClick()

          assertEquals(View.GONE, recoveryContainer.visibility)
          assertEquals("", passphraseInput.text.toString())
          assertTrue(passphraseInput.isEnabled)
          assertTrue(passphraseInput.hasFocus())
        }

        if (captureScreenshots) {
          captureEvidenceScreenshot(scenario, "02-after-retry-cleared.png")
        }
      } finally {
        if (clearFlagSecure) {
          scenario.onActivity { activity ->
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
          }
        }
      }
    }
  }

  private fun captureEvidenceScreenshot(scenario: ActivityScenario<PassphrasePromptActivity>, name: String) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.waitForIdleSync()

    if (Build.VERSION.SDK_INT >= 29) {
      val frameCommitted = CountDownLatch(1)
      scenario.onActivity { activity ->
        assertEquals(
          "Screen security is disabled only for evidence capture",
          0,
          activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE
        )
        val decorView = activity.window.decorView
        assertTrue("Evidence capture requires an attached hardware-rendered window", decorView.isAttachedToWindow && decorView.isHardwareAccelerated)
        decorView.viewTreeObserver.registerFrameCommitCallback { frameCommitted.countDown() }
        decorView.invalidate()
      }
      assertTrue("Frame must commit before screenshot capture", frameCommitted.await(5, TimeUnit.SECONDS))
    }

    val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) {
      "UiAutomation.takeScreenshot() returned null for $name"
    }
    try {
      var visible = 0
      for (y in 0 until screenshot.height step 8) {
        for (x in 0 until screenshot.width step 8) {
          if (screenshot.getPixel(x, y) != Color.BLACK) visible++
        }
      }
      assertTrue("Captured screenshot $name must contain visible app content", visible > 100)

      val context = instrumentation.targetContext
      val additionalOutput = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
      for (parent in listOfNotNull(context.getExternalFilesDir(null), additionalOutput).distinct()) {
        val directory = File(parent, "passphrase-recovery-proof")
        assertTrue(directory.isDirectory || directory.mkdirs())
        File(directory, name).outputStream().use { output ->
          assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
      }
    } finally {
      screenshot.recycle()
    }
  }

  private fun assertPromptClearsActionBar(scenario: ActivityScenario<PassphrasePromptActivity>): Int {
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    var clearance = 0
    scenario.onActivity { activity ->
      val header = activity.findViewById<View>(R.id.header_text)
      val actionBar = activity.findViewById<View>(AppCompatR.id.action_bar_container)
      val root = activity.findViewById<View>(R.id.password_auth_container)

      val headerLocation = IntArray(2)
      val actionBarLocation = IntArray(2)
      val rootLocation = IntArray(2)
      header.getLocationOnScreen(headerLocation)
      actionBar.getLocationOnScreen(actionBarLocation)
      root.getLocationOnScreen(rootLocation)

      val actionBarBottom = actionBarLocation[1] + actionBar.height
      val parent = root.parent as View
      val parentLocation = IntArray(2)
      parent.getLocationOnScreen(parentLocation)
      clearance = rootLocation[1] - actionBarBottom
      assertTrue("Action bar must be laid out", actionBar.height > 0)
      assertTrue(
        "Unlock form starts behind the action bar: headerTop=${headerLocation[1]}, actionBarBottom=$actionBarBottom, rootTop=${rootLocation[1]}",
        clearance >= 0
      )
      val baseMargin = (8 * activity.resources.displayMetrics.density).roundToInt()
      val paddedParentTop = parentLocation[1] + parent.paddingTop
      val expectedClearance = maxOf(0, paddedParentTop - actionBarBottom) + baseMargin
      assertEquals("Unlock form should retain its 8dp margin after action bar and inset clearance", expectedClearance, clearance)
      assertTrue(
        "Unlock form header overlaps the action bar: headerTop=${headerLocation[1]}, actionBarBottom=$actionBarBottom",
        headerLocation[1] >= actionBarBottom
      )
    }
    return clearance
  }
}
