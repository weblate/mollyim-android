/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.thoughtcrime.securesms.components.settings.app.help

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Environment
import android.provider.MediaStore
import android.view.WindowManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.signal.appsettings.help.HelpSettingsTestTags
import org.signal.appsettings.help.PermissionsHelpCatalog
import org.signal.appsettings.help.PermissionsHelpTestTags
import org.signal.appsettings.home.AppSettingsTestTags
import org.thoughtcrime.securesms.components.settings.app.AppSettingsActivity
import org.thoughtcrime.securesms.components.settings.app.AppSettingsNavigationActivity
import org.thoughtcrime.securesms.testing.SignalActivityRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35, maxSdkVersion = 35)
class PermissionsHelpScreenshotTest {
  @get:Rule val harness = SignalActivityRule(othersCount = 0, networkEnabled = false)
  @get:Rule val compose = createComposeRule()

  @Test
  fun helpPermissionsShowsCollapsedRowsAndTogglesDetails() {
    ActivityScenario.launch<AppSettingsNavigationActivity>(AppSettingsActivity.home(harness.context)).use { scenario ->
      awaitNode(AppSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(AppSettingsTestTags.SCROLLER)
        .performScrollToNode(hasTestTag(AppSettingsTestTags.ROW_HELP))
      compose.onNodeWithTag(AppSettingsTestTags.ROW_HELP).performClick()

      awaitNode(HelpSettingsTestTags.SCROLLER)
      compose.onNodeWithTag(HelpSettingsTestTags.SCROLLER)
        .performScrollToNode(hasTestTag(HelpSettingsTestTags.ROW_PERMISSIONS))
      compose.onNodeWithTag(HelpSettingsTestTags.ROW_PERMISSIONS).assertIsDisplayed()

      withScreenSecurityTemporarilyDisabled(scenario) {
        captureScreenshot(scenario, "help-settings-permissions-entry")

        compose.onNodeWithTag(HelpSettingsTestTags.ROW_PERMISSIONS).performClick()
        awaitNode(PermissionsHelpTestTags.SCROLLER)

        val sensorsRow = PermissionsHelpTestTags.row(PermissionsHelpCatalog.ID_SENSORS)
        val sensorsDetails = PermissionsHelpTestTags.details(PermissionsHelpCatalog.ID_SENSORS)
        val nearbyRow = PermissionsHelpTestTags.row(PermissionsHelpCatalog.ID_NEARBY_DEVICES)
        val nearbyDetails = PermissionsHelpTestTags.details(PermissionsHelpCatalog.ID_NEARBY_DEVICES)

        assertTrue(compose.onAllNodes(isToggleable()).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag(sensorsRow).assertIsDisplayed()
        assertEquals("Collapsed", stateDescriptionOf(sensorsRow))
        compose.onNodeWithTag(sensorsDetails).assertDoesNotExist()
        captureScreenshot(scenario, "permissions-help-collapsed")

        compose.onNodeWithTag(sensorsRow).performClick()
        awaitNode(sensorsDetails)
        assertEquals("Expanded", stateDescriptionOf(sensorsRow))
        compose.onNodeWithTag(sensorsDetails).assertIsDisplayed()
        captureScreenshot(scenario, "permissions-help-sensors-expanded")

        compose.onNodeWithTag(nearbyRow).performClick()
        awaitNode(nearbyDetails)
        assertEquals("Expanded", stateDescriptionOf(nearbyRow))
        compose.onNodeWithTag(sensorsRow).performClick()
        compose.waitUntil(10_000) {
          compose.onAllNodesWithTag(sensorsDetails).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty()
        }
        assertEquals("Collapsed", stateDescriptionOf(sensorsRow))
        assertEquals("Expanded", stateDescriptionOf(nearbyRow))
        compose.onNodeWithTag(nearbyDetails).assertIsDisplayed()
        captureScreenshot(scenario, "permissions-help-nearby-expanded")

        val cameraRow = PermissionsHelpTestTags.row(PermissionsHelpCatalog.ID_CAMERA)
        compose.onNodeWithTag(PermissionsHelpTestTags.SCROLLER)
          .performScrollToNode(hasTestTag(cameraRow))
        compose.onNodeWithTag(cameraRow).assertIsDisplayed()
        captureScreenshot(scenario, "permissions-help-everyday-bottom")

        captureExpandedPermission(scenario, PermissionsHelpCatalog.ID_MICROPHONE)
        captureExpandedPermission(scenario, PermissionsHelpCatalog.ID_CONTACTS)
      }
    }
  }

  private fun captureExpandedPermission(
    scenario: ActivityScenario<AppSettingsNavigationActivity>,
    permissionId: String
  ) {
    val row = PermissionsHelpTestTags.row(permissionId)
    val details = PermissionsHelpTestTags.details(permissionId)
    val scroller = compose.onNodeWithTag(PermissionsHelpTestTags.SCROLLER)
    scroller.performScrollToNode(hasTestTag(row))
    compose.onNodeWithTag(row).performClick()
    scroller.performScrollToNode(hasTestTag(details))
    compose.onNodeWithTag(details).assertIsDisplayed()
    captureScreenshot(scenario, "permissions-help-$permissionId-expanded")
  }

  private fun awaitNode(tag: String) {
    compose.waitUntil(15_000) {
      compose.onAllNodesWithTag(tag).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
    }
  }

  private fun stateDescriptionOf(tag: String): String? {
    return compose.onNodeWithTag(tag)
      .fetchSemanticsNode()
      .config
      .getOrNull(SemanticsProperties.StateDescription)
  }

  private fun <T : Activity> withScreenSecurityTemporarilyDisabled(
    scenario: ActivityScenario<T>,
    block: () -> Unit
  ) {
    val hadSecureFlag = AtomicBoolean()
    scenario.onActivity { activity ->
      hadSecureFlag.set(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
      activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    try {
      block()
    } finally {
      scenario.onActivity { activity ->
        if (hadSecureFlag.get()) {
          activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
          activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
      }
    }
  }

  private fun <T : Activity> captureScreenshot(
    scenario: ActivityScenario<T>,
    name: String
  ) {
    compose.waitForIdle()
    val frameCommitted = CountDownLatch(1)
    val callback = Runnable { frameCommitted.countDown() }
    scenario.onActivity { activity ->
      val decor = activity.window.decorView
      assertTrue("Permissions help must use hardware rendering for capture", decor.isHardwareAccelerated)
      decor.viewTreeObserver.registerFrameCommitCallback(callback)
      decor.postInvalidateOnAnimation()
    }
    try {
      assertTrue("Permissions help did not submit its rendered frame", frameCommitted.await(15, TimeUnit.SECONDS))
    } finally {
      scenario.onActivity { activity ->
        val observer = activity.window.decorView.viewTreeObserver
        if (observer.isAlive) observer.unregisterFrameCommitCallback(callback)
      }
    }
    InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(500, 5_000)
    val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) {
      "Could not capture $name"
    }
    val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/collie-permissions-help/"
    try {
      scenario.onActivity { activity ->
        val resolver = activity.contentResolver
        resolver.delete(
          MediaStore.Downloads.EXTERNAL_CONTENT_URI,
          "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
          arrayOf("$name.png", relativePath)
        )
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.png")
          put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
          put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        checkNotNull(resolver.openOutputStream(uri)).use {
          assertTrue("Could not encode $name screenshot", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
      }
    } finally {
      bitmap.recycle()
    }
  }
}
