/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.mediaoverview

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.core.ui.compose.Dialogs
import org.signal.mediaoverview.MediaOverviewItem
import org.signal.mediaoverview.MediaOverviewTestTags
import org.thoughtcrime.securesms.ScreenLockController
import org.thoughtcrime.securesms.database.AttachmentTable
import org.thoughtcrime.securesms.database.MessageTestHelper
import org.thoughtcrime.securesms.database.SignalDatabase
import org.thoughtcrime.securesms.database.UriAttachmentBuilder
import org.thoughtcrime.securesms.dependencies.AppDependencies
import org.thoughtcrime.securesms.flags.CollieFlags
import org.thoughtcrime.securesms.keyvalue.SignalStore
import org.thoughtcrime.securesms.mediaoverview.v2.MediaOverviewActivity
import org.thoughtcrime.securesms.mms.OutgoingMessage
import org.thoughtcrime.securesms.profiles.ProfileName
import org.thoughtcrime.securesms.recipients.Recipient
import org.thoughtcrime.securesms.testing.DisableAnimationsRule
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.signal.mediaoverview.R as MediaOverviewR

/**
 * Exercises TrailBlazer Beta local attachment removal in MediaOverview v2 and captures API 35
 * evidence screenshots showing the file-slash action icon and non-destructive confirmation dialog.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class AttachmentRemovalScreenshotTest {
  @get:Rule(order = 0)
  val animations = DisableAnimationsRule()

  @get:Rule(order = 1)
  val harness = SignalActivityRule(othersCount = 1, networkEnabled = false)

  @get:Rule(order = 2)
  val compose = createEmptyComposeRule()

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val context get() = harness.context

  @Test
  fun mediaOverviewV2ShowsFileSlashActionAndNonDestructiveConfirmation() {
    assumeTrue("Requires TrailBlazer Beta attachmentRemoval", CollieFlags.attachmentRemoval)

    val contact = Recipient.resolved(harness.others.first())
    val previousScreenSecurity = SignalStore.settings.isScreenSecurityEnabled
    val previousAutoLock = ScreenLockController.autoLock
    val previousLockAtStart = ScreenLockController.lockScreenAtStart
    var seededMessageId: Long? = null

    try {
      SignalStore.settings.isScreenSecurityEnabled = false
      ScreenLockController.enableAutoLock(false)
      ScreenLockController.lockScreenAtStart = false
      SignalDatabase.recipients.setProfileName(contact.id, ProfileName.fromParts("Alex", ""))

      val imageBytes = instrumentation.context.assets.open("images/sample_image.png").use { it.readBytes() }
      val blobUri = AppDependencies.blobs
        .forData(imageBytes)
        .withMimeType("image/png")
        .createForSingleSessionInMemory()
      val attachment = UriAttachmentBuilder.build(
        id = 1L,
        uri = blobUri,
        contentType = "image/png",
        transferState = AttachmentTable.TRANSFER_PROGRESS_DONE,
        size = imageBytes.size.toLong(),
        fileName = "weekend-photo.png"
      )
      val threadId = SignalDatabase.threads.getOrCreateThreadIdFor(contact)
      val messageId = MessageTestHelper.insert(
        OutgoingMessage(
          threadRecipient = contact,
          sentTimeMillis = System.currentTimeMillis(),
          body = "Photo from the weekend",
          isSecure = true,
          attachments = listOf(attachment)
        ),
        threadId
      )
      seededMessageId = messageId
      SignalDatabase.messages.markAsSent(messageId, true)

      val storedAttachments = SignalDatabase.attachments.getAttachmentsForMessage(messageId)
      assertEquals(1, storedAttachments.size)
      val storedAttachment = storedAttachments.single()
      assertTrue("Seeded attachment must have local data", storedAttachment.hasData)
      assertEquals(AttachmentTable.TRANSFER_PROGRESS_DONE, storedAttachment.transferState)

      val itemTag = MediaOverviewTestTags.item(MediaOverviewItem.Key.Attachment(storedAttachment.attachmentId))

      ActivityScenario.launch<MediaOverviewActivity>(
        MediaOverviewActivity.forThread(context, threadId)
      ).use { scenario ->
        awaitTag(itemTag)
        awaitThumbnailLoaded(scenario)

        // Open the context menu via long press, verify the non-destructive action is offered,
        // then enter multi-select to display the floating bottom bar with the file-slash icon.
        compose.onNodeWithTag(itemTag).performTouchInput { longClick() }
        awaitTag(MediaOverviewTestTags.CONTEXT_MENU_REMOVE_ATTACHMENT)
        compose.onNodeWithTag(MediaOverviewTestTags.CONTEXT_MENU_REMOVE_ATTACHMENT).assertIsDisplayed()
        compose.onNodeWithTag(MediaOverviewTestTags.CONTEXT_MENU_SELECT).performClick()

        awaitTag(MediaOverviewTestTags.BOTTOM_BAR_REMOVE_ATTACHMENTS)
        compose.onNodeWithTag(MediaOverviewTestTags.BOTTOM_BAR_REMOVE_ATTACHMENTS).assertIsDisplayed()
        compose.onNodeWithTag(MediaOverviewTestTags.BOTTOM_BAR_DELETE).assertIsDisplayed()
        capture(scenario, "01-media-overview-remove-file-action.png")

        compose.onNodeWithTag(MediaOverviewTestTags.BOTTOM_BAR_REMOVE_ATTACHMENTS).performClick()
        awaitTag(Dialogs.TEST_TAG_ALERT_DIALOG_CONFIRM_BUTTON)
        compose.onNodeWithText(
          context.resources.getQuantityString(MediaOverviewR.plurals.MediaOverviewScreen__remove_attachments_confirm_title, 1, 1)
        ).assertIsDisplayed()
        compose.onNodeWithText(
          context.resources.getQuantityString(MediaOverviewR.plurals.MediaOverviewScreen__remove_attachments_confirm_button, 1, 1)
        ).assertIsDisplayed()
        capture(scenario, "02-media-overview-remove-confirm-dialog.png")

        // Confirm removal and verify the attachment data is removed while the parent message stays.
        compose.onNodeWithTag(Dialogs.TEST_TAG_ALERT_DIALOG_CONFIRM_BUTTON).performClick()
        awaitTag(Dialogs.TEST_TAG_MESSAGE_DIALOG_DISMISS_BUTTON)
        compose.onNodeWithText(
          context.resources.getQuantityString(MediaOverviewR.plurals.MediaOverviewScreen__remove_attachments_complete, 1)
        ).assertIsDisplayed()
        compose.onNodeWithTag(Dialogs.TEST_TAG_MESSAGE_DIALOG_DISMISS_BUTTON).performClick()
        compose.waitForIdle()

        assertNotNull("Parent message must be preserved", SignalDatabase.messages.getMessageRecordOrNull(messageId))
        val updatedAttachment = requireNotNull(SignalDatabase.attachments.getAttachment(storedAttachment.attachmentId))
        assertEquals(AttachmentTable.TRANSFER_REMOVED_LOCALLY, updatedAttachment.transferState)
        assertFalse("Attachment local data must be removed", updatedAttachment.hasData)
      }
    } finally {
      restoreEverySetting(
        { seededMessageId?.let { SignalDatabase.messages.deleteMessage(it) } },
        { SignalStore.settings.isScreenSecurityEnabled = previousScreenSecurity },
        { ScreenLockController.enableAutoLock(previousAutoLock) },
        { ScreenLockController.lockScreenAtStart = previousLockAtStart }
      )
    }
  }

  private fun awaitTag(tag: String) {
    compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    compose.waitForIdle()
  }

  private fun awaitThumbnailLoaded(scenario: ActivityScenario<MediaOverviewActivity>) {
    compose.waitUntil(15_000) {
      var loaded = false
      scenario.onActivity { activity ->
        loaded = hasLoadedImageView(activity.window.decorView)
      }
      loaded
    }
    compose.waitForIdle()
  }

  private fun hasLoadedImageView(view: View): Boolean {
    if (view is ImageView && view.drawable != null && view.width > 0 && view.height > 0) {
      return true
    }
    if (view is ViewGroup) {
      for (i in 0 until view.childCount) {
        if (hasLoadedImageView(view.getChildAt(i))) {
          return true
        }
      }
    }
    return false
  }

  private fun <T : Activity> capture(scenario: ActivityScenario<T>, name: String) {
    compose.waitForIdle()
    instrumentation.waitForIdleSync()
    compose.waitUntil(5_000) { instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName }

    val frameCommitted = CountDownLatch(1)
    scenario.onActivity { activity ->
      assertEquals("Screen security is disabled only for evidence capture", 0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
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
        val directory = File(parent, "attachment-removal-proof")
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
