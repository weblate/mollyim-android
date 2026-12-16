/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.profiles

import android.content.ContentUris
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import android.view.WindowManager
import androidx.appcompat.widget.Toolbar
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.thoughtcrime.securesms.AvatarPreviewActivity
import org.thoughtcrime.securesms.R
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Verifies saving expanded profile photos from [AvatarPreviewActivity] on API 35 and captures
 * evidence screenshots for TrailBlazer Beta.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class AvatarPhotoSaveScreenshotTest {

  @get:Rule(order = 0)
  val animations = DisableAnimationsRule()

  @get:Rule(order = 1)
  val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context get() = harness.context

  @Test
  fun avatarPreviewShowsSaveActionAndSavesPhotoToMediaStoreInBeta() {
    assumeTrue("Requires TrailBlazer Beta saveProfilePhotos", CollieFlags.saveProfilePhotos)

    val contact = Recipient.resolved(harness.others.first())
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousAutoLock = ScreenLockController.autoLock
    val previousLockAtStart = ScreenLockController.lockScreenAtStart
    val savedUrisBefore = queryCollieAvatarUris()

    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      ScreenLockController.enableAutoLock(false)
      ScreenLockController.lockScreenAtStart = false
      SignalDatabase.recipients.setProfileName(contact.id, ProfileName.fromParts("Alex", ""))

      val imageBytes = instrumentation.context.assets.open("images/sample_image.png").use { it.readBytes() }
      AvatarHelper.setAvatar(context, contact.id, ByteArrayInputStream(imageBytes))
      SignalDatabase.recipients.setProfileAvatar(contact.id, "test-avatar", forceNotify = true)
      Recipient.live(contact.id).refresh()

      val intent = AvatarPreviewActivity.intentFromRecipientId(context, contact.id)
      ActivityScenario.launch<AvatarPreviewActivity>(intent).use { scenario ->
        waitForSaveMenuItem(scenario, expectedPresent = true)
        captureScreenshot(scenario, "01-avatar-preview-with-save-icon.png")

        onView(withId(R.id.menu_save_avatar))
          .check(matches(isDisplayed()))
          .perform(click())

        if (!SignalStore.uiHints.hasDismissedSaveStorageWarning()) {
          onView(withText(R.string.AttachmentSaver__save_to_phone))
            .inRoot(isDialog())
            .check(matches(isDisplayed()))
          captureScreenshot(scenario, "02-avatar-save-dialog.png")

          onView(withText(R.string.save))
            .inRoot(isDialog())
            .perform(click())
        }

        val createdUri = waitForNewSavedAvatarUri(savedUrisBefore)
        assertNotNull("Expected saved avatar photo in MediaStore", createdUri)
        if (createdUri != null) {
          context.contentResolver.delete(createdUri, null, null)
        }
      }
    } finally {
      restoreEverySetting(
        { AvatarHelper.delete(context, contact.id) },
        { SignalDatabase.recipients.setProfileAvatar(contact.id, null, forceNotify = true) },
        { SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity },
        { ScreenLockController.enableAutoLock(previousAutoLock) },
        { ScreenLockController.lockScreenAtStart = previousLockAtStart }
      )
    }
  }

  @Test
  fun avatarPreviewHidesSaveActionInStable() {
    assumeTrue("Requires Stable build where saveProfilePhotos is off", !CollieFlags.saveProfilePhotos)

    val contact = Recipient.resolved(harness.others.first())
    try {
      SignalDatabase.recipients.setProfileName(contact.id, ProfileName.fromParts("Alex", ""))
      val imageBytes = instrumentation.context.assets.open("images/sample_image.png").use { it.readBytes() }
      AvatarHelper.setAvatar(context, contact.id, ByteArrayInputStream(imageBytes))
      SignalDatabase.recipients.setProfileAvatar(contact.id, "test-avatar", forceNotify = true)
      Recipient.live(contact.id).refresh()

      val intent = AvatarPreviewActivity.intentFromRecipientId(context, contact.id)
      ActivityScenario.launch<AvatarPreviewActivity>(intent).use { scenario ->
        waitForSaveMenuItem(scenario, expectedPresent = false)
        scenario.onActivity { activity ->
          val toolbar = activity.findViewById<Toolbar>(R.id.toolbar)
          assertNull(toolbar.menu.findItem(R.id.menu_save_avatar))
        }
      }
    } finally {
      restoreEverySetting(
        { AvatarHelper.delete(context, contact.id) },
        { SignalDatabase.recipients.setProfileAvatar(contact.id, null, forceNotify = true) }
      )
    }
  }

  private fun waitForSaveMenuItem(
    scenario: ActivityScenario<AvatarPreviewActivity>,
    expectedPresent: Boolean
  ) {
    val deadline = System.currentTimeMillis() + 10_000L
    while (System.currentTimeMillis() < deadline) {
      var found = false
      scenario.onActivity { activity ->
        val toolbar = activity.findViewById<Toolbar>(R.id.toolbar)
        found = toolbar.menu.findItem(R.id.menu_save_avatar)?.isVisible == true
      }
      if (found == expectedPresent && (expectedPresent || System.currentTimeMillis() > deadline - 8_000L)) {
        return
      }
      Thread.sleep(150)
    }
    if (expectedPresent) {
      throw AssertionError("Timed out waiting for menu_save_avatar to become visible")
    }
  }

  private fun queryCollieAvatarUris(): Set<Uri> {
    val uris = linkedSetOf<Uri>()
    val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME)
    val selection = "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?"
    val selectionArgs = arrayOf("collie-avatar-%")
    context.contentResolver.query(
      MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
      projection,
      selection,
      selectionArgs,
      null
    )?.use { cursor ->
      val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
      while (cursor.moveToNext()) {
        val id = cursor.getLong(idIndex)
        uris += ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
      }
    }
    return uris
  }

  private fun waitForNewSavedAvatarUri(before: Set<Uri>): Uri? {
    val deadline = System.currentTimeMillis() + 10_000L
    while (System.currentTimeMillis() < deadline) {
      val created = queryCollieAvatarUris().firstOrNull { it !in before }
      if (created != null) {
        return created
      }
      Thread.sleep(200)
    }
    return null
  }

  private fun captureScreenshot(scenario: ActivityScenario<AvatarPreviewActivity>, name: String) {
    instrumentation.waitForIdleSync()
    val frameCommitted = CountDownLatch(1)
    scenario.onActivity { activity ->
      assertEquals(
        "Screen security is disabled only for evidence capture",
        0,
        activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE
      )
      val view = activity.window.decorView
      assertTrue("Evidence capture requires an attached hardware-rendered window", view.isAttachedToWindow && view.isHardwareAccelerated)
      view.viewTreeObserver.registerFrameCommitCallback { frameCommitted.countDown() }
      view.invalidate()
    }
    assertTrue("Frame must commit before capture", frameCommitted.await(5, TimeUnit.SECONDS))

    val screenshot = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
    try {
      var visible = 0
      for (y in 0 until screenshot.height step 8) {
        for (x in 0 until screenshot.width step 8) {
          if (screenshot.getPixel(x, y) != Color.BLACK) visible++
        }
      }
      assertTrue("The screenshot must contain actual app content", visible > 100)
      val additionalOutput = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let(::File)
      for (parent in listOfNotNull(context.getExternalFilesDir(null), additionalOutput).distinct()) {
        val directory = File(parent, "save-profile-photos-proof")
        assertTrue(directory.isDirectory || directory.mkdirs())
        File(directory, name).outputStream().use { output ->
          assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
      }
    } finally {
      screenshot.recycle()
    }
  }

  private fun restoreEverySetting(vararg operations: () -> Unit) {
    var failure: Throwable? = null
    for (operation in operations) {
      try {
        operation()
      } catch (error: Throwable) {
        if (failure == null) failure = error else failure.addSuppressed(error)
      }
    }
    failure?.let { throw it }
  }
}
