/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package org.signal.appsettings.appearance

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import assertk.assertThat
import assertk.assertions.isEqualTo
import org.signal.core.ui.compose.LocalSplitPaneSettingsEnabled
import org.signal.core.ui.compose.WindowOverlayHost
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppearanceViewportTest {

  @get:Rule
  val compose = createComposeRule()

  @Test
  fun `restoring before system bars arrive keeps the bottom row in place`() {
    val restoration = StateRestorationTester(compose)
    var restoring = false
    restoration.setContent {
      var pendingInsets by remember { mutableStateOf(restoring) }
      AppearanceSettingsScreen(
        state = AppearanceSettingsState(userThemingEnabled = true, availablePalettes = listOf("collie", "system", "blue_tonal_spot")),
        onEvent = {},
        modifier = Modifier
          .height(if (pendingInsets) 348.dp else 300.dp)
          .onGloballyPositioned { pendingInsets = false }
      )
    }
    val lastRow = compose.onNodeWithTag(AppearanceSettingsTestTags.ROW_NAVIGATION_BAR_SIZE)
    compose.onNodeWithTag(AppearanceSettingsTestTags.SCROLLER).performScrollToNode(hasTestTag(AppearanceSettingsTestTags.ROW_NAVIGATION_BAR_SIZE))
    val before = lastRow.assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    restoring = true
    restoration.emulateSavedInstanceStateRestore()

    assertThat(lastRow.assertIsDisplayed().fetchSemanticsNode().boundsInRoot).isEqualTo(before)
  }

  @Test
  fun `restoring in a genuinely taller window lets the list grow`() {
    val restoration = StateRestorationTester(compose)
    var height = 300.dp
    restoration.setContent {
      AppearanceSettingsScreen(state = AppearanceSettingsState(), onEvent = {}, modifier = Modifier.height(height))
    }
    val list = compose.onNodeWithTag(AppearanceSettingsTestTags.SCROLLER)
    val before = list.fetchSemanticsNode().size.height

    height = 348.dp
    restoration.emulateSavedInstanceStateRestore()

    assertThat(list.fetchSemanticsNode().size.height).isEqualTo(before + with(compose.density) { 48.dp.roundToPx() })
  }

  @Test
  fun `status bar inset arriving after first layout does not desync list from top bar on the next frame`() {
    var hostView: View? = null
    compose.mainClock.autoAdvance = false
    compose.setContent {
      hostView = LocalView.current
      CompositionLocalProvider(LocalSplitPaneSettingsEnabled provides true) {
        WindowOverlayHost {
          AppearanceSettingsScreen(
            state = AppearanceSettingsState(userThemingEnabled = true, availablePalettes = listOf("collie", "system", "blue_tonal_spot")),
            onEvent = {}
          )
        }
      }
    }

    fun snapshot(): Triple<Float, Float, Float> {
      val root = (hostView as RootForTest).semanticsOwner.unmergedRootSemanticsNode
      var appTop = -1f
      var langTop = -1f
      var scrollerTop = -1f
      fun walk(n: SemanticsNode) {
        val tag = n.config.getOrNull(SemanticsProperties.TestTag)
        val texts = n.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
        if (tag == AppearanceSettingsTestTags.ROW_LANGUAGE) langTop = n.boundsInRoot.top
        if (tag == AppearanceSettingsTestTags.SCROLLER) scrollerTop = n.boundsInRoot.top
        if ("Appearance" in texts) appTop = n.boundsInRoot.top
        n.children.forEach(::walk)
      }
      walk(root)
      return Triple(appTop, scrollerTop, langTop)
    }

    fun dispatchSb(px: Int) {
      compose.runOnUiThread {
        val insets = WindowInsetsCompat.Builder()
          .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, px, 0, 0))
          .build()
        ViewCompat.dispatchApplyWindowInsets(checkNotNull(hostView), insets)
      }
    }

    fun runOneFrame(): Triple<Float, Float, Float> {
      // Flush writes made before this frame (such as incoming WindowInsets or the previous frame's
      // measure pass); writes made during this frame's measure pass stay unflushed until the next frame.
      compose.runOnUiThread {
        Snapshot.sendApplyNotifications()
      }
      compose.mainClock.advanceTimeByFrame()
      compose.runOnUiThread {
        (hostView as RootForTest).measureAndLayoutForTest()
      }
      return snapshot()
    }

    val statusBarPx = 84
    val (f0App, f0Scroller, f0Lang) = runOneFrame()
    dispatchSb(statusBarPx)
    val (f1App, f1Scroller, f1Lang) = runOneFrame()
    val (f2App, f2Scroller, f2Lang) = runOneFrame()

    assertThat(f1App).isEqualTo(f0App + statusBarPx)
    assertThat(f1Scroller).isEqualTo(f0Scroller + statusBarPx)
    assertThat(f1Lang).isEqualTo(f0Lang + statusBarPx)
    assertThat(f1App).isEqualTo(f2App)
    assertThat(f1Scroller).isEqualTo(f2Scroller)
    assertThat(f1Lang).isEqualTo(f2Lang)
  }
}
