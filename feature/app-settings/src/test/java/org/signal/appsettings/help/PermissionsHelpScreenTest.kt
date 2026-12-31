/*
 * Copyright 2026 Collie contributors
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.help

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PermissionsHelpScreenTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `catalog orders less obvious controls before familiar permissions`() {
    val ids = PermissionsHelpCatalog.sections.flatMap { section -> section.items.map { it.id } }

    assertThat(ids).containsExactly(
      PermissionsHelpCatalog.ID_SENSORS,
      PermissionsHelpCatalog.ID_NEARBY_DEVICES,
      PermissionsHelpCatalog.ID_LOCATION,
      PermissionsHelpCatalog.ID_PHONE,
      PermissionsHelpCatalog.ID_BATTERY,
      PermissionsHelpCatalog.ID_ALARMS,
      PermissionsHelpCatalog.ID_FULL_SCREEN,
      PermissionsHelpCatalog.ID_DND,
      PermissionsHelpCatalog.ID_CONTACTS,
      PermissionsHelpCatalog.ID_MEDIA,
      PermissionsHelpCatalog.ID_NOTIFICATIONS,
      PermissionsHelpCatalog.ID_MICROPHONE,
      PermissionsHelpCatalog.ID_CAMERA
    )
  }

  @Test
  fun `rows start collapsed with accessible state and no permission switches`() {
    composeTestRule.setContent {
      PermissionsHelpScreen(onNavigateBack = {})
    }

    assertThat(composeTestRule.onAllNodes(isToggleable()).fetchSemanticsNodes()).isEmpty()

    val sensorsTag = PermissionsHelpTestTags.row(PermissionsHelpCatalog.ID_SENSORS)
    composeTestRule.onNodeWithTag(sensorsTag).assertIsDisplayed()
    assertThat(stateDescriptionOf(sensorsTag)).isEqualTo("Collapsed")
    composeTestRule.onNodeWithTag(PermissionsHelpTestTags.details(PermissionsHelpCatalog.ID_SENSORS)).assertDoesNotExist()
  }

  @Test
  fun `tapping a permission expands and collapses its details`() {
    composeTestRule.setContent {
      PermissionsHelpScreen(onNavigateBack = {})
    }

    val sensorsRow = PermissionsHelpTestTags.row(PermissionsHelpCatalog.ID_SENSORS)
    val sensorsDetails = PermissionsHelpTestTags.details(PermissionsHelpCatalog.ID_SENSORS)

    composeTestRule.onNodeWithTag(sensorsRow).performClick()
    composeTestRule.waitForIdle()

    assertThat(stateDescriptionOf(sensorsRow)).isEqualTo("Expanded")
    composeTestRule.onNodeWithTag(sensorsDetails).assertIsDisplayed()
    composeTestRule.onNodeWithText("proximity sensor", substring = true).assertIsDisplayed()
    composeTestRule.onNodeWithText("switch audio to the earpiece", substring = true).assertIsDisplayed()
    composeTestRule.onNodeWithText("rotate photos and videos", substring = true).assertIsDisplayed()
    composeTestRule.onNodeWithText("GrapheneOS adds this toggle", substring = true).assertIsDisplayed()

    composeTestRule.onNodeWithTag(sensorsRow).performClick()
    composeTestRule.waitForIdle()

    assertThat(stateDescriptionOf(sensorsRow)).isEqualTo("Collapsed")
    composeTestRule.onNodeWithTag(sensorsDetails).assertDoesNotExist()
  }

  @Test
  fun `multiple permissions expand independently including familiar permissions at the end`() {
    composeTestRule.setContent {
      PermissionsHelpScreen(onNavigateBack = {})
    }

    val scroller = composeTestRule.onNodeWithTag(PermissionsHelpTestTags.SCROLLER)
    val nearbyRow = PermissionsHelpTestTags.row(PermissionsHelpCatalog.ID_NEARBY_DEVICES)
    val nearbyDetails = PermissionsHelpTestTags.details(PermissionsHelpCatalog.ID_NEARBY_DEVICES)
    composeTestRule.onNodeWithTag(nearbyRow).performClick()
    composeTestRule.onNodeWithTag(nearbyDetails).assertIsDisplayed()

    val cameraRow = PermissionsHelpTestTags.row(PermissionsHelpCatalog.ID_CAMERA)
    val cameraDetails = PermissionsHelpTestTags.details(PermissionsHelpCatalog.ID_CAMERA)
    scroller.performScrollToNode(hasTestTag(cameraRow))
    assertThat(stateDescriptionOf(cameraRow)).isEqualTo("Collapsed")

    composeTestRule.onNodeWithTag(cameraRow).performClick()
    assertThat(stateDescriptionOf(cameraRow)).isEqualTo("Expanded")
    composeTestRule.onNodeWithTag(cameraDetails).assertIsDisplayed()

    scroller.performScrollToNode(hasTestTag(nearbyRow))
    assertThat(stateDescriptionOf(nearbyRow)).isEqualTo("Expanded")
    composeTestRule.onNodeWithTag(nearbyDetails).assertIsDisplayed()
    composeTestRule.onNodeWithTag(nearbyRow).performClick()
    composeTestRule.onNodeWithTag(nearbyDetails).assertDoesNotExist()

    scroller.performScrollToNode(hasTestTag(cameraRow))
    assertThat(stateDescriptionOf(cameraRow)).isEqualTo("Expanded")
    composeTestRule.onNodeWithTag(cameraDetails).assertIsDisplayed()
  }

  @Test
  fun `tapping navigation back invokes callback`() {
    var navigatedBack = false
    composeTestRule.setContent {
      PermissionsHelpScreen(onNavigateBack = { navigatedBack = true })
    }

    composeTestRule.onNodeWithContentDescription("Close").performClick()

    assertThat(navigatedBack).isTrue()
  }

  private fun stateDescriptionOf(tag: String): String? {
    return composeTestRule.onNodeWithTag(tag)
      .fetchSemanticsNode()
      .config
      .getOrNull(SemanticsProperties.StateDescription)
  }
}
